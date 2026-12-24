import { readdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { createBackupFlow } from "../../../src/backup/backup.js";
import {
  createDatabaseReplacer,
  type DatabaseFiles,
  discardReplacedCopy,
  LIVE_DB,
  putBackReplacedCopy,
  REPLACED_DB,
  RESTORING_DB,
  type ReplaceDeps,
  recoverInterruptedReplace,
} from "../../../src/backup/replace.js";
import type { AttachedBackup } from "../../../src/db/driver.js";
import { checkedKeyHex } from "../../../src/db/keyHex.js";
import { type HistoryDatabase, openHistory } from "../../../src/db/openHistory.js";
import { migrate } from "../../../src/db/schema.js";
import { createActivityStore } from "../../../src/history/activityStore.js";
import { createHarness, type Harness } from "../../support/backupHarness.js";
import { createNodeSqliteDriver, openNodeBackup } from "../../support/nodeSqliteDriver.js";
import { activity } from "../history/fixtures.js";

let source: Harness;
let target: Harness;
beforeEach(async () => {
  source = await createHarness();
  await source.seed();
  target = await createHarness();
});
afterEach(() => {
  source.cleanup();
  target.cleanup();
});

async function openedBackup() {
  const path = join(source.dir, "b.db");
  await createBackupFlow({
    withDb: (fn) => fn(source.db),
    openBackup: openNodeBackup,
    fogStore: source.fogStore,
    fs: source.fs,
    scratch: source.scratch,
    settings: { request: async () => "{}" },
    askPassphrase: async () => ({ kind: "none" }),
    confirmUnencrypted: async () => true,
    saveAs: async (p, name) => {
      const { copyNodeBackup } = await import("../../support/nodeSqliteDriver.js");
      copyNodeBackup(p, path);
      return { name };
    },
    now: () => 0,
  }).run();
  return openNodeBackup(path, null);
}

describe("database replacer", () => {
  const lost = Object.assign(new Error("gone"), { name: "KeyLostError" });

  function lostKeyDeps(over: Partial<ReplaceDeps> = {}) {
    const kept: string[] = [];
    const deps = target.replacerDeps({
      databaseKeyHex: async () => {
        throw lost;
      },
      keyState: async () => "lost" as const,
      newDatabaseKeyHex: () => checkedKeyHex("cd".repeat(32)),
      replaceLostDatabaseKey: async (keyHex) => {
        kept.push(keyHex);
      },
      ...over,
    });
    return { deps, kept };
  }

  it("restores when the device key was lost, keeping the new key it built the file with", async () => {
    const seen: string[] = [];
    const { deps, kept } = lostKeyDeps();
    const backup = await openedBackup();
    const real = backup.exportTo;
    backup.exportTo = async (path, key) => {
      seen.push(String(key));
      return real(path, key);
    };
    await createDatabaseReplacer(deps)(backup);
    expect(seen).toEqual([`x'${"cd".repeat(32)}'`]);
    expect(kept).toEqual(["cd".repeat(32)]);
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([activity().id]);
  });

  it("restores over a key that is present but fails for good, keeping the new key after the swap", async () => {
    const at: Array<{ live: boolean; replaced: boolean; restoring: boolean }> = [];
    const { deps, kept } = lostKeyDeps({
      keyState: async () => "unreadable" as const,
      replaceLostDatabaseKey: async (keyHex) => {
        at.push({
          live: target.files.exists(LIVE_DB),
          replaced: target.files.exists(REPLACED_DB),
          restoring: target.files.exists(RESTORING_DB),
        });
        kept.push(keyHex);
      },
    });
    await createDatabaseReplacer(deps)(await openedBackup());
    expect(kept).toEqual(["cd".repeat(32)]);
    expect(at).toEqual([{ live: true, replaced: true, restoring: false }]);
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([activity().id]);
  });

  it("keeps the new key only once the new file is in place", async () => {
    const at: Array<{ live: boolean; replaced: boolean; restoring: boolean }> = [];
    const { deps } = lostKeyDeps({
      replaceLostDatabaseKey: async () => {
        at.push({
          live: target.files.exists(LIVE_DB),
          replaced: target.files.exists(REPLACED_DB),
          restoring: target.files.exists(RESTORING_DB),
        });
      },
    });
    await createDatabaseReplacer(deps)(await openedBackup());
    expect(at).toEqual([{ live: true, replaced: true, restoring: false }]);
  });

  for (const state of ["lost", "unreadable"] as const) {
    it(`leaves the old key and file untouched when a restore over a ${state} key cannot build the new file`, async () => {
      await createActivityStore(target.db).add(
        activity({ id: "33333333-3333-4333-8333-333333333333" }),
      );
      const { deps, kept } = lostKeyDeps({ keyState: async () => state });
      const backup = await openedBackup();
      backup.exportTo = async () => {
        throw new Error("no space");
      };
      await expect(createDatabaseReplacer(deps)(backup)).rejects.toThrow("no space");
      expect(kept).toEqual([]);
      expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
        "33333333-3333-4333-8333-333333333333",
      ]);
      expect(target.files.exists(RESTORING_DB)).toBe(false);
    });
  }

  for (const state of ["lost", "unreadable"] as const) {
    it(`puts the old file back when the new key cannot be kept over a ${state} key`, async () => {
      await createActivityStore(target.db).add(
        activity({ id: "33333333-3333-4333-8333-333333333333" }),
      );
      const { deps } = lostKeyDeps({
        keyState: async () => state,
        replaceLostDatabaseKey: async () => {
          throw new Error("keystore refused");
        },
      });
      await expect(createDatabaseReplacer(deps)(await openedBackup())).rejects.toThrow(
        "keystore refused",
      );
      expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
        "33333333-3333-4333-8333-333333333333",
      ]);
      expect(target.files.exists(REPLACED_DB)).toBe(false);
      expect(target.files.exists(RESTORING_DB)).toBe(false);
    });
  }

  it("leaves the old file untouched when the key cannot be read but is not one a restore may replace", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const { deps, kept } = lostKeyDeps({ keyState: async () => "existing" as const });
    const backup = await openedBackup();
    let exported = false;
    backup.exportTo = async () => {
      exported = true;
    };
    await expect(createDatabaseReplacer(deps)(backup)).rejects.toThrow(
      expect.objectContaining({ name: "KeyLostError" }),
    );
    expect(exported).toBe(false);
    expect(kept).toEqual([]);
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
      "33333333-3333-4333-8333-333333333333",
    ]);
  });

  it("keeps the failure of the state call as the cause of the key error it rethrows", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const broken = new Error("keystore busy");
    const { deps } = lostKeyDeps({
      keyState: async () => {
        throw broken;
      },
    });
    const error = await createDatabaseReplacer(deps)(await openedBackup()).then(
      () => undefined,
      (e: unknown) => e,
    );
    expect(error).toMatchObject({ name: "KeyLostError" });
    expect((error as Error).cause).toBe(broken);
  });

  it("keeps the key error's own cause when the state call fails too", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "44444444-4444-4444-8444-444444444444" }),
    );
    const original = new Error("unwrap failed");
    const keyError = Object.assign(new Error("the database key is lost"), {
      name: "KeyLostError",
      cause: original,
    });
    const broken = new Error("keystore busy");
    const { deps } = lostKeyDeps({
      databaseKeyHex: async () => {
        throw keyError;
      },
      isKeyLost: (e) => e === keyError,
      keyState: async () => {
        throw broken;
      },
    });
    const error = await createDatabaseReplacer(deps)(await openedBackup()).then(
      () => undefined,
      (e: unknown) => e,
    );
    expect(error).toBe(keyError);
    expect((error as Error).cause).toBe(original);
    expect(error).toMatchObject({ keyStateError: broken });
  });

  it("replaces no key that reads as fresh", async () => {
    const { deps, kept } = lostKeyDeps({ keyState: async () => "fresh" as const });
    const backup = await openedBackup();
    let exported = false;
    backup.exportTo = async () => {
      exported = true;
    };
    await expect(createDatabaseReplacer(deps)(backup)).rejects.toThrow(
      expect.objectContaining({ name: "KeyLostError" }),
    );
    expect(exported).toBe(false);
    expect(kept).toEqual([]);
  });

  it("rethrows a key the native side could not reach, without asking its state or minting one", async () => {
    const unavailable = Object.assign(new Error("cannot reach the database key"), {
      name: "KeyUnavailableError",
    });
    let askedState = false;
    let minted = false;
    const { deps, kept } = lostKeyDeps({
      databaseKeyHex: async () => {
        throw unavailable;
      },
      keyState: async () => {
        askedState = true;
        return "lost" as const;
      },
      newDatabaseKeyHex: () => {
        minted = true;
        return checkedKeyHex("cd".repeat(32));
      },
    });
    const backup = await openedBackup();
    let exported = false;
    backup.exportTo = async () => {
      exported = true;
    };
    await expect(createDatabaseReplacer(deps)(backup)).rejects.toBe(unavailable);
    expect(askedState).toBe(false);
    expect(minted).toBe(false);
    expect(exported).toBe(false);
    expect(kept).toEqual([]);
    expect(target.files.exists(LIVE_DB)).toBe(true);
  });

  it("keeps the new key before reopening, which reads it", async () => {
    const order: string[] = [];
    const { deps } = lostKeyDeps();
    const reopen = deps.reopen;
    await createDatabaseReplacer({
      ...deps,
      replaceLostDatabaseKey: async () => {
        order.push("keep");
      },
      reopen: async () => {
        order.push("reopen");
        await reopen();
      },
    })(await openedBackup());
    expect(order).toEqual(["keep", "reopen"]);
  });

  it("checks the new file in full before dropping the old one, and drops it when the check passes", async () => {
    const { deps } = lostKeyDeps();
    const order: string[] = [];
    const reopen = deps.reopen;
    await createDatabaseReplacer({
      ...deps,
      reopen: async () => {
        order.push("reopen");
        await reopen();
      },
      verifyLive: async () => {
        order.push(target.files.exists(REPLACED_DB) ? "verify, old file still there" : "verify");
        return "intact";
      },
    })(await openedBackup());
    expect(order).toEqual(["reopen", "verify, old file still there"]);
    expect(target.files.exists(REPLACED_DB)).toBe(false);
  });

  it("puts the old file back and fails when the new file does not pass the check", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const deps = target.replacerDeps();
    await expect(
      createDatabaseReplacer({ ...deps, verifyLive: async () => "damaged" })(await openedBackup()),
    ).rejects.toThrow("integrity");
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
      "33333333-3333-4333-8333-333333333333",
    ]);
    expect(target.files.exists(REPLACED_DB)).toBe(false);
    expect(target.files.exists(RESTORING_DB)).toBe(false);
  });

  it("calls markSwapped after the swap, and not when the build fails first", async () => {
    const deps = target.replacerDeps();
    const order: string[] = [];
    const run = createDatabaseReplacer({
      ...deps,
      files: {
        ...deps.files,
        move(from, to) {
          order.push(`move ${from}`);
          deps.files.move(from, to);
        },
      },
      markSwapped: () => order.push("swapped"),
    });
    await run(await openedBackup());
    expect(order.filter((o) => o === "swapped")).toHaveLength(1);
    expect(order.indexOf("swapped")).toBeGreaterThan(order.indexOf(`move ${RESTORING_DB}`));

    const failed: string[] = [];
    await expect(
      createDatabaseReplacer({
        ...target.replacerDeps(),
        databaseKeyHex: async () => {
          throw new Error("keystore busy");
        },
        markSwapped: () => failed.push("swapped"),
      })(await openedBackup()),
    ).rejects.toThrow("keystore busy");
    expect(failed).toEqual([]);
  });

  it.each(["does not open", "failed its integrity check"])(
    "closes the new file before the old one is put back, since the next open would return the cached answer (%s)",
    async (end) => {
      const deps = target.replacerDeps();
      const order: string[] = [];
      const { closeLive, reopen } = deps;
      await expect(
        createDatabaseReplacer({
          ...deps,
          files: {
            ...deps.files,
            move(from, to) {
              order.push(`move ${from}`);
              deps.files.move(from, to);
            },
          },
          closeLive: async () => {
            order.push("close");
            await closeLive();
          },
          reopen: async () => {
            order.push("reopen");
            if (end === "does not open" && order.at(-2) !== `move ${REPLACED_DB}`)
              throw new Error(end);
            await reopen();
          },
          verifyLive: async () => "damaged",
        })(await openedBackup()),
      ).rejects.toThrow(end);
      expect(order).toEqual([
        "close",
        `move ${LIVE_DB}`,
        `move ${RESTORING_DB}`,
        "reopen",
        "close",
        `move ${LIVE_DB}`,
        `move ${REPLACED_DB}`,
        "reopen",
      ]);
    },
  );

  it("drops the old file once the check passes, with the existing device key", async () => {
    const deps = target.replacerDeps();
    await createDatabaseReplacer({ ...deps, verifyLive: async () => "intact" })(
      await openedBackup(),
    );
    expect(target.files.exists(REPLACED_DB)).toBe(false);
    expect(target.files.exists(LIVE_DB)).toBe(true);
  });

  it("keeps the old file beside the new one when the check gives no verdict", async () => {
    const deps = target.replacerDeps();
    await createDatabaseReplacer({ ...deps, verifyLive: async () => "unknown" })(
      await openedBackup(),
    );
    expect(target.files.exists(REPLACED_DB)).toBe(true);
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([activity().id]);
  });

  it("keeps a damaged new file when its replacement key is kept, since nothing can open the old one", async () => {
    const { deps } = lostKeyDeps();
    await expect(
      createDatabaseReplacer({ ...deps, verifyLive: async () => "damaged" })(await openedBackup()),
    ).rejects.toThrow("integrity");
    expect(target.files.exists(REPLACED_DB)).toBe(false);
    expect(target.files.exists(LIVE_DB)).toBe(true);
    // The target's own old file is empty, so the restored activity shows which file is live.
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([activity().id]);
  });

  it("drops the old file when the check gives no verdict and the replacement key was kept", async () => {
    const { deps } = lostKeyDeps();
    await createDatabaseReplacer({ ...deps, verifyLive: async () => "unknown" })(
      await openedBackup(),
    );
    expect(target.files.exists(REPLACED_DB)).toBe(false);
    expect(target.files.exists(LIVE_DB)).toBe(true);
  });

  it("keeps the new file live when it does not reopen after its key was kept", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    let keptKey = false;
    let failed = false;
    const { deps } = lostKeyDeps();
    const reopen = deps.reopen;
    await expect(
      createDatabaseReplacer({
        ...deps,
        replaceLostDatabaseKey: async () => {
          keptKey = true;
        },
        reopen: async () => {
          if (keptKey && !failed) {
            failed = true;
            throw new Error("busy");
          }
          await reopen();
        },
      })(await openedBackup()),
    ).rejects.toThrow("busy");
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([activity().id]);
    expect(target.files.exists(REPLACED_DB)).toBe(false);
    expect(target.files.exists(RESTORING_DB)).toBe(false);
  });

  it("reports the lost key when the key state cannot be read", async () => {
    const { deps, kept } = lostKeyDeps({
      keyState: async () => {
        throw new Error("keystore busy");
      },
    });
    await expect(createDatabaseReplacer(deps)(await openedBackup())).rejects.toThrow(
      expect.objectContaining({ name: "KeyLostError" }),
    );
    expect(kept).toEqual([]);
  });

  it("keeps no new key when the device key still works", async () => {
    const kept: string[] = [];
    await createDatabaseReplacer(
      target.replacerDeps({
        replaceLostDatabaseKey: async (keyHex) => {
          kept.push(keyHex);
        },
      }),
    )(await openedBackup());
    expect(kept).toEqual([]);
  });

  it("leaves no freed pages of the backup's blobs in the restored file", async () => {
    const backup = await openedBackup();
    await backup.run("UPDATE backup.blobs SET bytes = ? WHERE kind = 'import'", [
      new Uint8Array(256 * 1024),
    ]);
    await createDatabaseReplacer(target.replacerDeps())(backup);
    expect(await target.db.all("PRAGMA freelist_count")).toEqual([{ freelist_count: 0 }]);
  });

  it("exports with the raw device key", async () => {
    const seen: string[] = [];
    const backup = await openedBackup();
    const real = backup.exportTo;
    backup.exportTo = async (path, key) => {
      seen.push(String(key));
      return real(path, key);
    };
    await createDatabaseReplacer(target.replacerDeps())(backup);
    expect(seen).toEqual([`x'${"ab".repeat(32)}'`]);
  });

  it("leaves the old database in place and usable when the new one cannot be built", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const backup = await openedBackup();
    backup.exportTo = async () => {
      throw new Error("no space");
    };
    await expect(createDatabaseReplacer(target.replacerDeps())(backup)).rejects.toThrow("no space");
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
      "33333333-3333-4333-8333-333333333333",
    ]);
    expect(target.files.exists(RESTORING_DB)).toBe(false);
  });

  it("puts the old file back when the swapped one does not open", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    let opens = 0;
    const deps = target.replacerDeps();
    const replace = createDatabaseReplacer({
      ...deps,
      reopen: async () => {
        opens++;
        if (opens === 1) throw new Error("does not open");
        await deps.reopen();
      },
    });
    await expect(replace(await openedBackup())).rejects.toThrow("does not open");
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
      "33333333-3333-4333-8333-333333333333",
    ]);
    expect(target.files.exists(REPLACED_DB)).toBe(false);
  });

  it.each([
    ["leaving nothing", false],
    ["leaving part of it", true],
  ])("puts the old file back when moving the new one into place fails, %s", async (_, part) => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const deps = target.replacerDeps();
    const files = {
      ...target.files,
      move(from: string, to: string) {
        if (from === RESTORING_DB && to === LIVE_DB) {
          // Expo copies when a rename does not work.
          if (part) writeFileSync(target.files.pathOf(LIVE_DB), "half");
          throw new Error("rename failed");
        }
        target.files.move(from, to);
      },
    };
    await expect(createDatabaseReplacer({ ...deps, files })(await openedBackup())).rejects.toThrow(
      "rename failed",
    );
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
      "33333333-3333-4333-8333-333333333333",
    ]);
    expect(target.files.exists(REPLACED_DB)).toBe(false);
    expect(target.files.exists(RESTORING_DB)).toBe(false);
  });

  it("keeps the live file when the swap fails before it was set aside", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const deps = target.replacerDeps();
    const files = {
      ...target.files,
      move(from: string, to: string) {
        if (from === LIVE_DB) throw new Error("move failed");
        target.files.move(from, to);
      },
    };
    await expect(createDatabaseReplacer({ ...deps, files })(await openedBackup())).rejects.toThrow(
      "move failed",
    );
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
      "33333333-3333-4333-8333-333333333333",
    ]);
  });

  it("keeps the live file when the swap cannot ask whether there is one", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const deps = target.replacerDeps();
    const files = {
      ...target.files,
      exists(name: string) {
        if (name === LIVE_DB) throw new Error("cannot look");
        return target.files.exists(name);
      },
    };
    await expect(createDatabaseReplacer({ ...deps, files })(await openedBackup())).rejects.toThrow(
      "cannot look",
    );
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
      "33333333-3333-4333-8333-333333333333",
    ]);
  });

  it("refuses a restored database that does not match the backup", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const backup = await openedBackup();
    const real = backup.exportTo;
    backup.exportTo = async (path, key) => {
      await real(path, key);
      const damaged = createNodeSqliteDriver(path);
      await damaged.run("DELETE FROM activities");
      await damaged.close();
    };
    await expect(createDatabaseReplacer(target.replacerDeps())(backup)).rejects.toThrow(
      "does not match",
    );
    expect(target.files.exists(RESTORING_DB)).toBe(false);
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
      "33333333-3333-4333-8333-333333333333",
    ]);
  });

  it("restores the old file even when reopening fails every time", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const deps = target.replacerDeps();
    let broken = true;
    const replace = createDatabaseReplacer({
      ...deps,
      reopen: async () => {
        if (broken) throw new Error("does not open");
        await deps.reopen();
      },
    });
    await expect(replace(await openedBackup())).rejects.toThrow("does not open");
    expect(target.files.exists(LIVE_DB)).toBe(true);
    expect(target.files.exists(REPLACED_DB)).toBe(false);
    broken = false;
    await deps.reopen();
    expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
      "33333333-3333-4333-8333-333333333333",
    ]);
  });

  describe("when a look, a delete or the clean-up itself fails", () => {
    const OLD = "33333333-3333-4333-8333-333333333333";
    const ids = async (phone: Harness) =>
      (await createActivityStore(phone.db).list()).map((a) => a.id);
    const contents = (name: string) => readFileSync(target.files.pathOf(name), "utf8");

    /** The files as the app has them: `remove` looks first, so a wrong answer reaches it too. */
    const seenThrough = (files: DatabaseFiles, exists: DatabaseFiles["exists"]): DatabaseFiles => ({
      ...files,
      exists,
      remove(name) {
        if (exists(name)) files.remove(name);
      },
    });

    beforeEach(() => createActivityStore(target.db).add(activity({ id: OLD })));

    it.each(["does not open", "is damaged"])(
      "keeps the old history whichever look wrongly finds no file, when the new file %s",
      async (end) => {
        let wrongAt = 0;
        for (let wasWrong = true; wasWrong; ) {
          wrongAt++;
          const phone = await createHarness();
          try {
            await createActivityStore(phone.db).add(activity({ id: OLD }));
            let looks = 0;
            const files = seenThrough(phone.files, (name) => {
              const there = phone.files.exists(name);
              return there && ++looks !== wrongAt;
            });
            const deps = phone.replacerDeps();
            let swapped = false;
            let opens = 0;
            const replace = createDatabaseReplacer({
              ...deps,
              files,
              markSwapped() {
                swapped = true;
              },
              reopen: async () => {
                opens++;
                // Every open of the app starts with it.
                recoverInterruptedReplace(files);
                if (end === "does not open" && swapped && opens === 1) throw new Error(end);
                await deps.reopen();
              },
              verifyLive: async () => (end === "is damaged" ? "damaged" : "intact"),
            });
            await expect(replace(await openedBackup())).rejects.toThrow();
            expect(await ids(phone), `wrong at look ${wrongAt}`).toEqual([OLD]);
            wasWrong = looks >= wrongAt;
          } finally {
            phone.cleanup();
          }
        }
        // The live file alone is looked for more than once.
        expect(wrongAt).toBeGreaterThan(2);
      },
    );

    it("puts back the old file it set aside although no look ever finds it there", async () => {
      const deps = target.replacerDeps();
      const files = seenThrough(
        target.files,
        (name) => name !== REPLACED_DB && target.files.exists(name),
      );
      let opens = 0;
      const reopen = async () => {
        recoverInterruptedReplace(files);
        if (++opens === 1) throw new Error("does not open");
        await deps.reopen();
      };
      await expect(
        createDatabaseReplacer({ ...deps, files, reopen })(await openedBackup()),
      ).rejects.toThrow("does not open");
      expect(await ids(target)).toEqual([OLD]);
    });

    it("keeps the live file when an older replaced copy cannot be deleted", async () => {
      writeFileSync(target.files.pathOf(REPLACED_DB), "older");
      let refused = false;
      const files = {
        ...target.files,
        remove(name: string) {
          if (name === REPLACED_DB && !refused) {
            refused = true;
            throw new Error("cannot delete");
          }
          target.files.remove(name);
        },
      };
      await expect(
        createDatabaseReplacer(target.replacerDeps({ files }))(await openedBackup()),
      ).rejects.toThrow("cannot delete");
      expect(await ids(target)).toEqual([OLD]);
      expect(contents(REPLACED_DB)).toBe("older");
      expect(target.files.exists(RESTORING_DB)).toBe(false);
    });

    it.each([
      ["once", 1],
      ["every time", Number.POSITIVE_INFINITY],
    ])(
      "keeps the live file beside an older replaced copy when the look for it throws %s",
      async (_, times) => {
        writeFileSync(target.files.pathOf(REPLACED_DB), "older");
        let throws = 0;
        const files = seenThrough(target.files, (name) => {
          if (name === LIVE_DB && throws++ < times) throw new Error("cannot look");
          return target.files.exists(name);
        });
        const deps = target.replacerDeps({ files });
        await expect(createDatabaseReplacer(deps)(await openedBackup())).rejects.toThrow(
          "cannot look",
        );
        // A clean-up that could not look either leaves the open to the next caller.
        if (times > 1) await deps.reopen();
        expect(await ids(target)).toEqual([OLD]);
        expect(contents(REPLACED_DB)).toBe("older");
        expect(target.files.exists(RESTORING_DB)).toBe(false);
      },
    );

    it.each([
      ["stays with a live file the look missed", false, "rows"],
      ["does not stay beside the new file", true, null],
    ])("a write-ahead log %s", async (_, found, expected) => {
      const wal = target.files.pathOf(`${LIVE_DB}-wal`);
      let left = false;
      const seen: Array<string | null> = [];
      const deps = target.replacerDeps();
      const files = seenThrough(target.files, (name) => {
        const there = target.files.exists(name);
        return name === LIVE_DB && !found ? false : there;
      });
      await createDatabaseReplacer({
        ...deps,
        files,
        closeLive: async () => {
          await deps.closeLive();
          // A clean close leaves none; a process killed before a start that failed does.
          if (!left) writeFileSync(wal, "rows");
          left = true;
        },
        reopen: async () => {
          seen.push(target.files.exists(`${LIVE_DB}-wal`) ? readFileSync(wal, "utf8") : null);
          target.files.remove(`${LIVE_DB}-wal`);
          await deps.reopen();
        },
      })(await openedBackup()).catch(() => undefined);
      expect(seen).toEqual([expected]);
      expect(await ids(target)).toEqual([found ? activity().id : OLD]);
    });

    describe("throws the first error with the clean-up's failure on it, and opens nothing", () => {
      const busy = new Error("busy");
      const failure = (deps: ReplaceDeps, backup: AttachedBackup) =>
        createDatabaseReplacer(deps)(backup).then(
          () => undefined,
          (e: unknown) => e,
        );
      /** Counts the opens; the first one fails when `fails` says so. */
      function counted(deps: ReplaceDeps, fails: boolean) {
        const opens = { count: 0 };
        const reopen = async () => {
          if (++opens.count === 1 && fails) throw new Error("does not open");
          await deps.reopen();
        };
        return { opens, reopen };
      }

      it("when the old file cannot be moved back, which the next start does", async () => {
        const deps = target.replacerDeps();
        const { opens, reopen } = counted(deps, true);
        const files = {
          ...target.files,
          move(from: string, to: string) {
            if (from === REPLACED_DB) throw busy;
            target.files.move(from, to);
          },
        };
        const error = await failure({ ...deps, files, reopen }, await openedBackup());
        expect(error).toMatchObject({ message: "does not open", cleanUpError: busy });
        expect(opens.count).toBe(1);
        expect(target.files.exists(LIVE_DB)).toBe(false);
        recoverInterruptedReplace(target.files);
        await deps.reopen();
        expect(await ids(target)).toEqual([OLD]);
      });

      it.each([
        ["does not open", true],
        ["the restored database failed its integrity check", false],
      ])("when the new file cannot be closed (%s)", async (message, fails) => {
        const deps = target.replacerDeps({ verifyLive: async () => "damaged" });
        const { opens, reopen } = counted(deps, fails);
        let closes = 0;
        const closeLive = async () => {
          if (++closes === 2) throw busy;
          await deps.closeLive();
        };
        const error = await failure({ ...deps, closeLive, reopen }, await openedBackup());
        expect(error).toMatchObject({ message, cleanUpError: busy });
        expect(opens.count).toBe(1);
        expect(target.files.exists(LIVE_DB)).toBe(true);
        expect(target.files.exists(REPLACED_DB)).toBe(true);
      });

      it.each([
        ["does not open", true],
        ["the restored database failed its integrity check", false],
      ])(
        "when the old file cannot be dropped after its key was replaced (%s)",
        async (message, fails) => {
          let kept = false;
          const files = {
            ...target.files,
            remove(name: string) {
              if (name === REPLACED_DB && kept) throw busy;
              target.files.remove(name);
            },
          };
          const { deps } = lostKeyDeps({
            files,
            verifyLive: async () => "damaged",
            replaceLostDatabaseKey: async () => {
              kept = true;
            },
          });
          const { opens, reopen } = counted(deps, fails);
          const error = await failure({ ...deps, reopen }, await openedBackup());
          expect(error).toMatchObject({ message, cleanUpError: busy });
          expect(opens.count).toBe(1);
        },
      );

      it("when a file that was not built cannot be removed", async () => {
        const deps = target.replacerDeps();
        const { opens, reopen } = counted(deps, false);
        const backup = await openedBackup();
        let failed = false;
        backup.exportTo = async () => {
          failed = true;
          throw new Error("no space");
        };
        const files = {
          ...target.files,
          remove(name: string) {
            if (name === RESTORING_DB && failed) throw busy;
            target.files.remove(name);
          },
        };
        const error = await failure({ ...deps, files, reopen }, backup);
        expect(error).toMatchObject({ message: "no space", cleanUpError: busy });
        expect(opens.count).toBe(0);
      });
    });
  });

  describe("on a phone with no history", () => {
    const onDisk = () => readdirSync(join(target.dir, "SQLite"));
    /** What was on disk at each start the replacer made. */
    let atStart: string[][];

    beforeEach(async () => {
      atStart = [];
      await target.db.close();
      for (const name of onDisk()) target.files.remove(name);
    });

    /** Closes only what a start has opened, as the app does. */
    function withoutHistory(deps: ReplaceDeps): ReplaceDeps {
      let open = false;
      return {
        ...deps,
        closeLive: async () => {
          if (open) await deps.closeLive();
          open = false;
        },
        reopen: async () => {
          atStart.push(onDisk());
          await deps.reopen();
          open = true;
        },
      };
    }

    it("removes the new file when its key cannot be kept, so the next start is ready and empty", async () => {
      let state: "lost" | "existing" = "lost";
      const starts: HistoryDatabase[] = [];
      const { deps } = lostKeyDeps({
        replaceLostDatabaseKey: async () => {
          throw new Error("keystore refused");
        },
        // A start as the app makes one, over a Keystore key without its file.
        reopen: async () => {
          starts.push(
            await openHistory({
              keyPresence: async () => state,
              keyState: async () => state,
              getDatabaseKeyHex: async () => {
                if (state === "lost") throw lost;
                return checkedKeyHex("ab".repeat(32));
              },
              databaseExists: () => [LIVE_DB, REPLACED_DB].some((n) => target.files.exists(n)),
              resetKeys: async () => {
                state = "existing";
              },
              openDriver: async () => createNodeSqliteDriver(target.files.pathOf(LIVE_DB)),
              migrate,
              isKeyLostError: (e) => e === lost,
            }),
          );
        },
      });
      await expect(
        createDatabaseReplacer(withoutHistory(deps))(await openedBackup()),
      ).rejects.toThrow("keystore refused");
      expect(atStart).toEqual([[]]);
      const [start] = starts;
      if (start?.kind !== "ready") throw new Error(`the next start is ${start?.kind}`);
      expect(await createActivityStore(start.db).list()).toEqual([]);
      await start.db.close();
    });

    it("removes the new file when it does not reopen", async () => {
      const deps = target.replacerDeps();
      let opens = 0;
      const replace = createDatabaseReplacer(
        withoutHistory({
          ...deps,
          reopen: async () => {
            if (++opens === 1) {
              // What an open that fails can leave beside the file.
              for (const s of ["-wal", "-shm"]) writeFileSync(target.files.pathOf(LIVE_DB + s), "");
              throw new Error("does not open");
            }
            await deps.reopen();
          },
        }),
      );
      await expect(replace(await openedBackup())).rejects.toThrow("does not open");
      expect(atStart).toEqual([[LIVE_DB], []]);
      expect(await createActivityStore(target.db).list()).toEqual([]);
    });

    it("removes the new file when it is damaged", async () => {
      const deps = target.replacerDeps({ verifyLive: async () => "damaged" });
      await expect(
        createDatabaseReplacer(withoutHistory(deps))(await openedBackup()),
      ).rejects.toThrow("integrity");
      expect(atStart).toEqual([[LIVE_DB], []]);
      expect(await createActivityStore(target.db).list()).toEqual([]);
    });

    it("keeps the new file when it is damaged and its replacement key is kept", async () => {
      const { deps } = lostKeyDeps({ verifyLive: async () => "damaged" });
      await expect(
        createDatabaseReplacer(withoutHistory(deps))(await openedBackup()),
      ).rejects.toThrow("integrity");
      expect(atStart).toEqual([[LIVE_DB]]);
      expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
        activity().id,
      ]);
    });

    it("keeps the new file when it does not reopen after its replacement key was kept", async () => {
      const { deps } = lostKeyDeps();
      let opens = 0;
      const replace = createDatabaseReplacer(
        withoutHistory({
          ...deps,
          reopen: async () => {
            if (++opens === 1) throw new Error("does not open");
            await deps.reopen();
          },
        }),
      );
      await expect(replace(await openedBackup())).rejects.toThrow("does not open");
      expect(atStart).toEqual([[LIVE_DB], [LIVE_DB]]);
      expect((await createActivityStore(target.db).list()).map((a) => a.id)).toEqual([
        activity().id,
      ]);
    });

    it("puts back a replaced copy that the swap could not remove", async () => {
      writeFileSync(target.files.pathOf(REPLACED_DB), "old");
      const deps = target.replacerDeps({
        reopen: async () => {
          throw new Error("does not open");
        },
      });
      const files = {
        ...target.files,
        remove(name: string) {
          if (name === REPLACED_DB) throw new Error("cannot delete");
          target.files.remove(name);
        },
      };
      await expect(
        createDatabaseReplacer(withoutHistory({ ...deps, files }))(await openedBackup()),
      ).rejects.toThrow("cannot delete");
      expect(onDisk()).toEqual([LIVE_DB]);
      expect(readFileSync(target.files.pathOf(LIVE_DB), "utf8")).toBe("old");
    });

    it("leaves no file when the native side cannot reach the key", async () => {
      const unavailable = new Error("cannot reach the database key");
      const fail = async () => {
        throw unavailable;
      };
      const deps = target.replacerDeps({ databaseKeyHex: fail, reopen: fail });
      await expect(createDatabaseReplacer(withoutHistory(deps))(await openedBackup())).rejects.toBe(
        unavailable,
      );
      expect(atStart).toEqual([[]]);
      expect(onDisk()).toEqual([]);
    });
  });

  it("waits for a running store call before it closes the database", async () => {
    const order: string[] = [];
    let release!: () => void;
    const busy = target.gate.shared(
      () =>
        new Promise<void>((r) => {
          release = () => {
            order.push("call done");
            r();
          };
        }),
    );
    const deps = target.replacerDeps();
    const replace = createDatabaseReplacer({
      ...deps,
      closeLive: async () => {
        order.push("closed");
        await deps.closeLive();
      },
    });
    const done = replace(await openedBackup());
    await new Promise((r) => setTimeout(r, 10));
    release();
    await Promise.all([busy, done]);
    expect(order).toEqual(["call done", "closed"]);
  });
});

describe("interrupted swap recovery", () => {
  it("moves the replaced file back when the live file is gone", () => {
    writeFileSync(target.files.pathOf(REPLACED_DB), "old");
    target.files.remove(LIVE_DB);
    recoverInterruptedReplace(target.files);
    expect(target.files.exists(LIVE_DB)).toBe(true);
    expect(target.files.exists(REPLACED_DB)).toBe(false);
  });

  it("keeps the replaced copy while the live file is unproven, and drops a half-built file", () => {
    writeFileSync(target.files.pathOf(REPLACED_DB), "old");
    writeFileSync(target.files.pathOf(RESTORING_DB), "new");
    recoverInterruptedReplace(target.files);
    expect(target.files.exists(LIVE_DB)).toBe(true);
    expect(target.files.exists(REPLACED_DB)).toBe(true);
    expect(target.files.exists(RESTORING_DB)).toBe(false);
  });

  it("puts the replaced copy back over a live file that did not open", () => {
    writeFileSync(target.files.pathOf(REPLACED_DB), "old");
    putBackReplacedCopy(target.files);
    expect(readFileSync(target.files.pathOf(LIVE_DB), "utf8")).toBe("old");
    expect(target.files.exists(REPLACED_DB)).toBe(false);
  });

  it("leaves the live file alone when nothing was set aside", () => {
    putBackReplacedCopy(target.files);
    expect(target.files.exists(LIVE_DB)).toBe(true);
  });

  it("drops the replaced copy once the live file has proven itself", () => {
    writeFileSync(target.files.pathOf(REPLACED_DB), "old");
    discardReplacedCopy(target.files);
    expect(target.files.exists(REPLACED_DB)).toBe(false);
    expect(target.files.exists(LIVE_DB)).toBe(true);
  });
});
