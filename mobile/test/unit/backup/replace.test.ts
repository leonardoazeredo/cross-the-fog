import { existsSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { afterEach, beforeEach, describe, expect, it, type MockInstance, vi } from "vitest";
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
import { markOf } from "../../../src/backup/restoredMark.js";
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

  it("says that a file was swapped in only for its own open of that file", async () => {
    const deps = target.replacerDeps();
    const opens: Array<{ swappedIn: boolean; marked: boolean }> = [];
    const reopen: ReplaceDeps["reopen"] = async (swappedIn) => {
      await deps.reopen();
      opens.push({
        swappedIn: swappedIn !== undefined,
        marked: (await markOf(target.db)) === "restored",
      });
    };
    await createDatabaseReplacer({ ...deps, reopen })(await openedBackup());
    expect(opens).toEqual([{ swappedIn: true, marked: true }]);

    opens.length = 0;
    const databaseKeyHex = async () => {
      throw new Error("keystore busy");
    };
    await expect(
      createDatabaseReplacer({ ...deps, reopen, databaseKeyHex })(await openedBackup()),
    ).rejects.toThrow("keystore busy");
    expect(opens).toEqual([{ swappedIn: false, marked: false }]);

    opens.length = 0;
    await expect(
      createDatabaseReplacer({ ...deps, reopen, verifyLive: async () => "damaged" })(
        await openedBackup(),
      ),
    ).rejects.toThrow("integrity");
    expect(opens).toEqual([
      { swappedIn: true, marked: true },
      { swappedIn: false, marked: false },
    ]);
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
              deps.files.move(from, to);
              order.push(`move ${from}`);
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

  it("puts the old file back when moving the new one into place fails", async () => {
    await createActivityStore(target.db).add(
      activity({ id: "33333333-3333-4333-8333-333333333333" }),
    );
    const deps = target.replacerDeps();
    const files = {
      ...target.files,
      move(from: string, to: string) {
        if (from === RESTORING_DB && to === LIVE_DB) throw new Error("rename failed");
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
    const files = {
      ...target.files,
      exists(name: string) {
        if (name === LIVE_DB) throw new Error("cannot look");
        return target.files.exists(name);
      },
    };
    await expect(
      createDatabaseReplacer(target.replacerDeps({ files }))(await openedBackup()),
    ).rejects.toThrow("cannot look");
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
        if (broken) throw new TypeError("does not open");
        await deps.reopen();
      },
    });
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    await expect(replace(await openedBackup())).rejects.toThrow("does not open");
    expect(warn.mock.calls).toEqual([["crossfog: restore reopen", "TypeError"]]);
    warn.mockRestore();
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

    const seenThrough = (files: DatabaseFiles, exists: DatabaseFiles["exists"]): DatabaseFiles => ({
      ...files,
      exists,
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
            const deps = phone.replacerDeps({ files });
            const replace = createDatabaseReplacer({
              ...deps,
              reopen: async (swappedIn) => {
                if (swappedIn && end === "does not open") throw new Error(end);
                // Every other open of the app starts with it.
                if (!swappedIn) recoverInterruptedReplace(files);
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
        expect(wrongAt).toBeGreaterThan(1);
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
        if (++opens === 1) throw new Error("does not open");
        recoverInterruptedReplace(files);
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
      ["finds", true],
      ["misses", false],
    ])(
      "the old file's log goes aside and comes back with it when the look %s the live file",
      async (_, found) => {
        const wal = (name: string) => target.files.pathOf(`${name}-wal`);
        const logAt = (name: string) =>
          existsSync(wal(name)) ? readFileSync(wal(name), "utf8") : null;
        const files = seenThrough(target.files, (name) =>
          name === LIVE_DB && !found ? false : target.files.exists(name),
        );
        const deps = target.replacerDeps({ files });
        const seen: Array<{ live: string | null; replaced: string | null }> = [];
        await expect(
          createDatabaseReplacer({
            ...deps,
            // The old history did not open, so nothing has merged its log.
            prepare: async () => {
              writeFileSync(wal(LIVE_DB), "rows");
              return deps.prepare();
            },
            reopen: async (swappedIn) => {
              seen.push({ live: logAt(LIVE_DB), replaced: logAt(REPLACED_DB) });
              if (swappedIn) throw new Error("does not open");
              target.files.remove(`${LIVE_DB}-wal`);
              await deps.reopen();
            },
          })(await openedBackup()),
        ).rejects.toThrow("does not open");
        expect(seen).toEqual([
          { live: null, replaced: "rows" },
          { live: "rows", replaced: null },
        ]);
        expect(await ids(target)).toEqual([OLD]);
      },
    );

    it("drops a log that belongs to no file from the name the old one is moved to", async () => {
      writeFileSync(target.files.pathOf(`${REPLACED_DB}-wal`), "of no file");
      const deps = target.replacerDeps();
      const reopen: ReplaceDeps["reopen"] = async (swappedIn) => {
        if (swappedIn) throw new Error("does not open");
        expect(target.files.exists(`${LIVE_DB}-wal`)).toBe(false);
        await deps.reopen();
      };
      await expect(
        createDatabaseReplacer({ ...deps, reopen })(await openedBackup()),
      ).rejects.toThrow("does not open");
      expect(await ids(target)).toEqual([OLD]);
    });

    it("deletes no copy that was not found when the restore began, however the look answers", async () => {
      writeFileSync(target.files.pathOf(REPLACED_DB), "the only walks");
      const files = seenThrough(
        target.files,
        (name) => name !== REPLACED_DB && target.files.exists(name),
      );
      await expect(
        createDatabaseReplacer(target.replacerDeps({ files }))(await openedBackup()),
      ).rejects.toThrow("already exists");
      expect(contents(REPLACED_DB)).toBe("the only walks");
      expect(await ids(target)).toEqual([OLD]);
    });

    it.each(["the old file cannot be deleted", "the mark cannot be cleared"])(
      "has worked all the same when %s, and leaves the rest to the next open",
      async (what) => {
        const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
        try {
          const fail = () => {
            throw new RangeError("busy: /data/x");
          };
          const deps = target.replacerDeps();
          let checked = false;
          await createDatabaseReplacer({
            ...deps,
            verifyLive: async () => {
              checked = true;
              return "intact";
            },
            files: {
              ...target.files,
              remove(name) {
                if (checked && what.startsWith("the old file")) fail();
                target.files.remove(name);
              },
            },
            settle: async () => (what.startsWith("the mark") ? fail() : deps.settle()),
          })(await openedBackup());
          expect(await ids(target)).toEqual([activity().id]);
          expect(await markOf(target.db)).toBe("restored");
          expect(warn.mock.calls).toEqual([["crossfog: restore clean-up", "RangeError"]]);
        } finally {
          warn.mockRestore();
        }
      },
    );

    it("closes a last open that failed, so the next caller looks anew", async () => {
      const deps = target.replacerDeps();
      const order: string[] = [];
      await expect(
        createDatabaseReplacer({
          ...deps,
          closeLive: async () => {
            order.push("close");
            await deps.closeLive();
          },
          reopen: async () => {
            order.push("reopen");
            throw new Error("history is unavailable");
          },
        })(await openedBackup()),
      ).rejects.toThrow("history is unavailable");
      expect(order).toEqual(["close", "reopen", "close", "reopen", "close"]);
    });

    describe("throws the first error, logs the class of the clean-up's failure, and opens nothing", () => {
      const busy = new RangeError("busy: /data/x");
      let warn: MockInstance;
      beforeEach(() => {
        warn = vi.spyOn(console, "warn").mockImplementation(() => {});
      });
      afterEach(() => {
        warn.mockRestore();
      });
      const cleanUpLogged = () =>
        expect(warn.mock.calls).toEqual([["crossfog: restore clean-up", "RangeError"]]);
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
        expect(error).toEqual(new Error("does not open"));
        cleanUpLogged();
        expect(opens.count).toBe(1);
        expect(target.files.exists(LIVE_DB)).toBe(false);
        recoverInterruptedReplace(target.files);
        await deps.reopen();
        expect(await ids(target)).toEqual([OLD]);
      });

      it("when the old file cannot be moved back and no look finds it any more", async () => {
        const deps = target.replacerDeps();
        const { opens, reopen } = counted(deps, true);
        const files = {
          ...target.files,
          exists: (name: string) => name !== REPLACED_DB && target.files.exists(name),
          move(from: string, to: string) {
            if (from === REPLACED_DB) throw busy;
            target.files.move(from, to);
          },
        };
        const error = await failure({ ...deps, files, reopen }, await openedBackup());
        expect(error).toEqual(new Error("does not open"));
        // An open here would make an empty history.
        expect(opens.count).toBe(1);
        expect(warn.mock.calls).toEqual([["crossfog: restore clean-up", "Error"]]);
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
        expect(error).toEqual(new Error(message));
        cleanUpLogged();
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
          expect(error).toEqual(new Error(message));
          cleanUpLogged();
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
        expect(error).toEqual(new Error("no space"));
        cleanUpLogged();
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

  describe("on a phone whose only history is a replaced copy", () => {
    const OLD = "33333333-3333-4333-8333-333333333333";
    const ids = async () => (await createActivityStore(target.db).list()).map((a) => a.id);
    const onDisk = () => readdirSync(join(target.dir, "SQLite")).sort();

    beforeEach(async () => {
      await createActivityStore(target.db).add(activity({ id: OLD }));
      await target.db.close();
      target.files.move(LIVE_DB, REPLACED_DB);
    });

    /** The history is not open yet, as after a start that failed. */
    const closed = (over: Partial<ReplaceDeps> = {}): ReplaceDeps => {
      const deps = target.replacerDeps(over);
      let open = false;
      return {
        ...deps,
        closeLive: async () => {
          if (open) await deps.closeLive();
          open = false;
        },
        reopen: async (swappedIn) => {
          await (over.reopen ?? deps.reopen)(swappedIn);
          open = true;
        },
      };
    };

    it("ends before it builds when the copy cannot be moved back", async () => {
      const files = {
        ...target.files,
        move(from: string, to: string) {
          if (from === REPLACED_DB) throw new Error("cannot move");
          target.files.move(from, to);
        },
      };
      const backup = await openedBackup();
      let exported = false;
      backup.exportTo = async () => {
        exported = true;
      };
      const before = readFileSync(target.files.pathOf(REPLACED_DB));
      const reopen = async () => {
        throw new Error("does not open");
      };
      await expect(createDatabaseReplacer(closed({ files, reopen }))(backup)).rejects.toThrow(
        "cannot move",
      );
      expect(exported).toBe(false);
      expect(onDisk()).toEqual([REPLACED_DB]);
      expect(readFileSync(target.files.pathOf(REPLACED_DB)).equals(before)).toBe(true);
    });

    it("replaces it when the restore works", async () => {
      await createDatabaseReplacer(closed())(await openedBackup());
      expect(await ids()).toEqual([activity().id]);
      await target.db.close();
      expect(onDisk()).toEqual([LIVE_DB]);
    });

    it("has it live when the restore fails after the swap", async () => {
      const deps = closed({ verifyLive: async () => "damaged" });
      await expect(createDatabaseReplacer(deps)(await openedBackup())).rejects.toThrow("integrity");
      expect(await ids()).toEqual([OLD]);
      await target.db.close();
      expect(onDisk()).toEqual([LIVE_DB]);
    });

    describe("beside a live file that does not open", () => {
      beforeEach(() => {
        for (const name of [LIVE_DB, `${LIVE_DB}-wal`]) {
          writeFileSync(target.files.pathOf(name), "not a history that opens");
        }
      });
      const prepare = async () => "live" as const;

      it("replaces both when the restore works, and leaves no log for the new file to find", async () => {
        let logs: boolean | undefined;
        const files = {
          ...target.files,
          move(from: string, to: string) {
            if (from === RESTORING_DB) logs = target.files.exists(`${LIVE_DB}-wal`);
            target.files.move(from, to);
          },
        };
        await createDatabaseReplacer(closed({ prepare, files }))(await openedBackup());
        expect(logs).toBe(false);
        expect(await ids()).toEqual([activity().id]);
        await target.db.close();
        expect(onDisk()).toEqual([LIVE_DB]);
      });

      it.each(["the new file cannot be moved in", "the new file is damaged"])(
        "has it live when %s, since the other file made room",
        async (what) => {
          const files = {
            ...target.files,
            move(from: string, to: string) {
              if (what.includes("moved") && from === RESTORING_DB) throw new Error("cannot move");
              target.files.move(from, to);
            },
          };
          const deps = closed({ prepare, files, verifyLive: async () => "damaged" });
          await expect(createDatabaseReplacer(deps)(await openedBackup())).rejects.toThrow();
          expect(await ids()).toEqual([OLD]);
          await target.db.close();
          expect(onDisk()).toEqual([LIVE_DB]);
        },
      );
    });
  });

  it("marks the file it builds, and takes the mark away once the file was checked", async () => {
    await createDatabaseReplacer(target.replacerDeps({ verifyLive: async () => "unknown" }))(
      await openedBackup(),
    );
    expect(await markOf(target.db)).toBe("restored");
    await createDatabaseReplacer(target.replacerDeps())(await openedBackup());
    expect(await markOf(target.db)).toBeNull();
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

  const wal = (name: string) => `${name}-wal`;
  const write = (name: string, contents: string) =>
    writeFileSync(target.files.pathOf(name), contents);
  const read = (name: string) =>
    target.files.exists(name) ? readFileSync(target.files.pathOf(name), "utf8") : null;

  it("leaves a log at the live name to the file that comes back, whatever is at the other", () => {
    target.files.remove(LIVE_DB);
    write(REPLACED_DB, "old");
    write(wal(LIVE_DB), "its rows");
    write(wal(REPLACED_DB), "of no file");
    recoverInterruptedReplace(target.files);
    expect(read(LIVE_DB)).toBe("old");
    expect(read(wal(LIVE_DB))).toBe("its rows");
  });

  it("takes no log to a live file that no look finds", () => {
    write(REPLACED_DB, "old");
    write(wal(REPLACED_DB), "its rows");
    const files = {
      ...target.files,
      exists: (name: string) => name !== LIVE_DB && target.files.exists(name),
    };
    expect(() => recoverInterruptedReplace(files)).toThrow("already exists");
    expect(read(wal(LIVE_DB))).toBeNull();
    expect(read(wal(REPLACED_DB))).toBe("its rows");
  });

  it.each([
    ["the live file", LIVE_DB, putBackReplacedCopy],
    ["the replaced copy", REPLACED_DB, discardReplacedCopy],
    ["a half-built file", RESTORING_DB, recoverInterruptedReplace],
  ])("deletes the logs of %s before the file, so none is left for another one", (_, name, run) => {
    write(REPLACED_DB, "old");
    write(name, "goes");
    write(wal(name), "rows");
    write(`${name}-shm`, "index");
    const files = {
      ...target.files,
      remove(file: string) {
        if (file === name) throw new Error("killed here");
        target.files.remove(file);
      },
    };
    expect(() => run(files)).toThrow("killed here");
    expect(read(name)).toBe("goes");
    expect([read(wal(name)), read(`${name}-shm`)]).toEqual([null, null]);
  });

  it("says so when the copy does not come back and no look finds it any more", () => {
    write(REPLACED_DB, "old");
    let looks = 0;
    const files = {
      ...target.files,
      exists: (name: string) => (name === REPLACED_DB ? looks++ === 0 : target.files.exists(name)),
      move() {
        throw new Error("cannot move");
      },
    };
    expect(() => putBackReplacedCopy(files)).toThrow("not back");
  });

  it("refuses to put back a copy that no look finds, and leaves the live file alone", () => {
    expect(() => putBackReplacedCopy(target.files)).toThrow("not back");
    expect(target.files.exists(LIVE_DB)).toBe(true);
  });

  it("drops the replaced copy once the live file has proven itself", () => {
    writeFileSync(target.files.pathOf(REPLACED_DB), "old");
    discardReplacedCopy(target.files);
    expect(target.files.exists(REPLACED_DB)).toBe(false);
    expect(target.files.exists(LIVE_DB)).toBe(true);
  });
});
