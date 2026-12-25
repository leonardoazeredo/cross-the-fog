import { afterEach, describe, expect, it, vi } from "vitest";
import { COPY } from "../../../src/copy.js";
import { createImportFlow } from "../../../src/flows/importFlow.js";
import {
  type CopyMeta,
  createFogStore,
  type FogStore,
  type SourceFile,
} from "../../../src/fog/store.js";
import { createMemoryFileStore } from "../../support/memoryFileStore.js";

const META: CopyMeta = {
  name: "Sync.zip",
  sha256: "a".repeat(64),
  size: 3,
  savedAt: "2026-10-01T09:00:00.000Z",
  source: "picker",
};

// The fog saved before the import under test: not the staged copy, which `META` is.
const PREVIOUS: CopyMeta = {
  ...META,
  name: "Before.zip",
  sha256: "c".repeat(64),
  savedAt: "2026-09-01T09:00:00.000Z",
};

// The error message carries a path; `onlyNamesLogged` checks that only the error class reaches the log.
const fail = () => Promise.reject(new Error("disk at /data/user/0 is full"));

function setup(
  store: Partial<FogStore>,
  remount: () => Promise<void> = async () => undefined,
  releaseSource?: (uri: string) => Promise<void>,
  pickFile: () => Promise<SourceFile | null> = async () => ({
    uri: "file:///cache/a.zip",
    name: "a.zip",
  }),
  confirmReplace?: (name: string) => Promise<boolean>,
) {
  let remounts = 0;
  const full: FogStore = {
    recover: async () => ({ discardedPending: false }),
    current: async () => null,
    pending: async () => META,
    beginImport: async () => META,
    promotePending: async () => undefined,
    discardPending: async () => undefined,
    clear: async () => undefined,
    ...store,
  };
  const busy: boolean[] = [];
  const notified: string[] = [];
  const queued: string[] = [];
  const released: string[] = [];
  const confirms: string[] = [];
  const flow = createImportFlow({
    store: full,
    pickFile,
    confirmReplace:
      confirmReplace ??
      (async (name) => {
        confirms.push(name);
        return true;
      }),
    notify: (t) => notified.push(t),
    releaseSource:
      releaseSource ??
      (async (uri) => {
        released.push(uri);
      }),
    setBusy: (on) => busy.push(on),
    queueNotice: (t) => queued.push(t),
    remount: () => {
      remounts++;
      return remount();
    },
  });
  return { flow, busy, notified, queued, released, confirms, remounts: () => remounts };
}

const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
afterEach(() => warn.mockClear());

function onlyNamesLogged(): void {
  for (const args of warn.mock.calls) {
    expect(args).toHaveLength(2);
    expect(args[1]).toBe("Error");
  }
}

const LOADED_OK = { v: 1, type: "loaded", fingerprint: META.sha256, ok: true, tiles: 1 } as const;
const LOADED_BAD = {
  v: 1,
  type: "loaded",
  fingerprint: META.sha256,
  ok: false,
  reason: "unzip",
} as const;

describe("import flow verdicts", () => {
  it("keeps a good copy and does not reload the page", async () => {
    const promoted: string[] = [];
    const { flow, busy, remounts } = setup({ promotePending: async () => void promoted.push("p") });
    await flow.pick();
    const before = remounts();

    await flow.loaded(LOADED_OK);

    expect(promoted).toEqual(["p"]);
    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(remounts()).toBe(before);
  });

  it("drops a bad copy, queues its notice and reloads the page once after the verdict", async () => {
    const discarded: string[] = [];
    const { flow, queued, remounts } = setup({
      discardPending: async () => void discarded.push("d"),
    });
    await flow.pick();
    const before = remounts();

    await flow.loaded(LOADED_BAD);

    expect(discarded).toEqual(["d"]);
    expect(flow.active()).toBe(false);
    expect(queued).toEqual([COPY.notABackup]);
    expect(remounts()).toBe(before + 1);
  });

  it.each([
    ["unzip", COPY.notABackup],
    ["noTiles", COPY.notABackup],
    // tiles that were there but unreadable are not "not a backup"
    ["corrupt", COPY.damagedBackup],
    // nothing was learnt about the file, so the person is not sent looking for another one
    ["checksum", COPY.importFailed],
    ["memory", COPY.importFailed],
    ["unknown", COPY.importFailed],
  ] as const)("words a %s verdict", async (reason, text) => {
    const { flow, queued } = setup({});
    await flow.pick();

    await flow.loaded({ ...LOADED_BAD, reason });

    expect(queued).toEqual([text]);
  });

  it("keeps a wrong file, a damaged one and a failed open worded apart", () => {
    expect(COPY.damagedBackup).not.toBe(COPY.notABackup);
    expect(COPY.importFailed).not.toBe(COPY.notABackup);
  });
});

describe("a bad import whose page cannot be reloaded", () => {
  it("says why, ends busy and reloads no second time", async () => {
    let calls = 0;
    const { flow, busy, notified, queued, remounts } = setup({}, async () => {
      if (++calls === 2) await fail();
    });
    await flow.pick();

    await flow.loaded(LOADED_BAD);

    expect(notified).toEqual([COPY.notABackup]);
    expect(queued).toEqual([]);
    expect(remounts()).toBe(2);
    expect(busy.at(-1)).toBe(false);
    expect(flow.active()).toBe(false);
  });
});

describe("import flow failures", () => {
  it("drops the copy, reloads the previous fog and says so once when the good copy cannot be promoted", async () => {
    const discarded: string[] = [];
    const { flow, busy, notified, queued, remounts } = setup({
      promotePending: fail,
      discardPending: async () => void discarded.push("d"),
    });
    await flow.pick();
    expect(flow.active()).toBe(true);
    expect(remounts()).toBe(1);

    await expect(
      flow.loaded({ v: 1, type: "loaded", fingerprint: META.sha256, ok: true, tiles: 1 }),
    ).resolves.toBeUndefined();

    expect(discarded).toEqual(["d"]);
    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(queued).toEqual([COPY.importFailed]);
    expect(notified).toEqual([]);
    expect(remounts()).toBe(2);
    onlyNamesLogged();
  });

  describe("when the promote fails after the new copy became the saved fog", () => {
    const LOADED = { v: 1, type: "loaded", fingerprint: META.sha256, ok: true, tiles: 1 } as const;

    it("reports the import as done: the page keeps the new fog and nothing is said", async () => {
      const discarded: string[] = [];
      const { flow, busy, notified, queued, remounts } = setup({
        promotePending: fail,
        current: async () => META,
        discardPending: async () => void discarded.push("d"),
      });
      await flow.pick();

      await expect(flow.loaded(LOADED)).resolves.toBeUndefined();

      expect(notified).toEqual([]);
      expect(queued).toEqual([]);
      expect(remounts()).toBe(1);
      expect(flow.active()).toBe(false);
      expect(busy.at(-1)).toBe(false);
      // What the promote left behind is cleared once, not the copy the saved fog is.
      expect(discarded).toEqual(["d"]);
      onlyNamesLogged();
    });

    it("still ends the import as done when what the promote left cannot be cleared", async () => {
      const { flow, busy, notified, queued, remounts } = setup({
        promotePending: fail,
        current: async () => META,
        discardPending: fail,
      });
      await flow.pick();

      await flow.loaded(LOADED);

      expect(notified).toEqual([]);
      expect(queued).toEqual([]);
      expect(remounts()).toBe(1);
      expect(flow.active()).toBe(false);
      expect(busy.at(-1)).toBe(false);
      onlyNamesLogged();
    });

    it.each([
      ["an older fog", { ...META, sha256: "b".repeat(64) }],
      ["an older copy of the same file", { ...META, savedAt: "2026-09-01T09:00:00.000Z" }],
      ["no fog", null],
    ])("does not, when the saved fog is %s", async (_, saved) => {
      const { flow, queued, remounts } = setup({
        promotePending: fail,
        current: async () => saved,
      });
      await flow.pick();

      await flow.loaded(LOADED);

      expect(queued).toEqual([COPY.importFailed]);
      expect(remounts()).toBe(2);
      onlyNamesLogged();
    });

    it("does not take an unreadable saved fog for the new copy", async () => {
      const { flow, queued, remounts } = setup({ promotePending: fail, current: fail });
      await flow.pick();

      await flow.loaded(LOADED);

      expect(queued).toEqual([COPY.importFailed]);
      expect(remounts()).toBe(2);
      onlyNamesLogged();
    });

    it("does not when the staged copy could not be read before the promote", async () => {
      const { flow, queued, remounts } = setup({
        pending: fail,
        promotePending: async () => {
          throw new Error("no pending import");
        },
        current: async () => META,
      });
      await flow.pick();

      await flow.loaded(LOADED);

      expect(queued).toEqual([COPY.importFailed]);
      expect(remounts()).toBe(2);
      onlyNamesLogged();
    });
  });

  it("tells the user now and leaves the page alone when the unkept copy cannot be dropped either", async () => {
    const { flow, busy, notified, queued, remounts } = setup({
      promotePending: fail,
      discardPending: fail,
    });
    await flow.pick();

    await expect(
      flow.loaded({ v: 1, type: "loaded", fingerprint: META.sha256, ok: true, tiles: 1 }),
    ).resolves.toBeUndefined();

    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(notified).toEqual([COPY.importFailed]);
    expect(queued).toEqual([]);
    expect(remounts()).toBe(1);
    onlyNamesLogged();
  });

  it("falls back to a toast when the previous fog cannot be reloaded after a failed promote", async () => {
    let remounts = 0;
    const { flow, busy, notified, queued } = setup({ promotePending: fail }, () =>
      remounts++ === 0 ? Promise.resolve() : fail(),
    );
    await flow.pick();

    await expect(
      flow.loaded({ v: 1, type: "loaded", fingerprint: META.sha256, ok: true, tiles: 1 }),
    ).resolves.toBeUndefined();

    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(notified).toEqual([COPY.importFailed]);
    expect(queued).toEqual([]);
    onlyNamesLogged();
  });

  it("drops a verdict's copy instead of keeping it when no import is running", async () => {
    const calls: string[] = [];
    const { flow, queued, notified } = setup({
      promotePending: async () => void calls.push("promote"),
      discardPending: async () => void calls.push("discard"),
    });

    await flow.loaded(LOADED_OK);

    expect(calls).toEqual(["discard"]);
    expect(queued).toEqual([]);
    expect(notified).toEqual([]);
    expect(flow.active()).toBe(false);
  });

  it("reloads the page after dropping a verdict's copy, and leaves it alone when the drop fails", async () => {
    const dropped = setup({});
    await dropped.flow.loaded(LOADED_OK);
    expect(dropped.remounts()).toBe(1);

    const stuck = setup({ discardPending: fail });
    await stuck.flow.loaded(LOADED_OK);
    expect(stuck.remounts()).toBe(0);
    expect(stuck.notified).toEqual([]);
    expect(stuck.queued).toEqual([]);
    onlyNamesLogged();
  });

  it("says once that a leftover import failed when nobody was told of it", async () => {
    const told = setup({ discardPending: async () => "untold" });
    await told.flow.loaded(LOADED_OK);
    expect(told.remounts()).toBe(1);
    expect(told.queued).toEqual([COPY.importFailed]);
    expect(told.notified).toEqual([]);

    // No page comes that could show a notice.
    const stuck = setup({ discardPending: async () => "untold" }, fail);
    await stuck.flow.loaded(LOADED_OK);
    expect(stuck.queued).toEqual([]);
    expect(stuck.notified).toEqual([COPY.importFailed]);
    onlyNamesLogged();
  });

  it("drops a bad verdict's leftover copy with no 'not a backup' notice", async () => {
    const calls: string[] = [];
    const { flow, queued, notified, remounts } = setup({
      discardPending: async () => void calls.push("discard"),
    });

    await flow.loaded({
      v: 1,
      type: "loaded",
      fingerprint: META.sha256,
      ok: false,
      reason: "unzip",
    });

    expect(calls).toEqual(["discard"]);
    expect(remounts()).toBe(1);
    expect(queued).toEqual([]);
    expect(notified).toEqual([]);
  });

  it("drops a leftover copy's verdict while the picker is open and keeps that import going", async () => {
    const calls: string[] = [];
    let chosen: (f: SourceFile | null) => void = () => undefined;
    const { flow } = setup(
      {
        promotePending: async () => void calls.push("promote"),
        discardPending: async () => void calls.push("discard"),
      },
      undefined,
      undefined,
      () => new Promise((r) => (chosen = r)),
    );
    const picking = flow.pick();

    await flow.loaded(LOADED_OK);

    expect(calls).toEqual(["discard"]);
    expect(flow.active()).toBe(true);
    chosen(null);
    await picking;
  });

  it("does not reject when the page cannot be reloaded after dropping a verdict's copy", async () => {
    const { flow, notified, queued } = setup({}, fail);

    await expect(flow.loaded(LOADED_OK)).resolves.toBeUndefined();

    expect(notified).toEqual([]);
    expect(queued).toEqual([]);
    onlyNamesLogged();
  });

  it("still takes a queued share when the unkept copy cannot be dropped either", async () => {
    const begun: string[] = [];
    const { flow, confirms } = setup({
      promotePending: fail,
      discardPending: fail,
      current: async () => PREVIOUS,
      beginImport: async (file) => {
        begun.push(file.name);
        return META;
      },
    });
    await flow.pick();
    await flow.incoming({ uri: "file:///cache/b.zip", name: "b.zip" });

    await flow.loaded(LOADED_OK);

    expect(confirms).toEqual(["b.zip"]);
    expect(begun).toEqual(["a.zip", "b.zip"]);
    expect(flow.active()).toBe(true);
    onlyNamesLogged();
  });

  it("drops the unkept copy and brings the previous fog back before a queued share begins", async () => {
    const calls: string[] = [];
    let remounts = 0;
    const { flow } = setup(
      {
        promotePending: fail,
        current: async () => PREVIOUS,
        discardPending: async () => void calls.push("discard"),
        beginImport: async () => {
          calls.push("begin");
          return META;
        },
      },
      async () => void calls.push(`remount${remounts++}`),
    );
    await flow.pick();
    await flow.incoming({ uri: "file:///cache/b.zip", name: "b.zip" });

    await flow.loaded(LOADED_OK);

    expect(calls).toEqual(["begin", "remount0", "discard", "remount1", "begin", "remount2"]);
  });

  it("ends the import when the bad copy cannot be discarded", async () => {
    const { flow, busy, notified, remounts } = setup({ discardPending: fail });
    await flow.pick();

    await expect(
      flow.loaded({ v: 1, type: "loaded", fingerprint: META.sha256, ok: false, reason: "unzip" }),
    ).resolves.toBeUndefined();

    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(notified).toEqual([COPY.importFailed]);
    expect(remounts()).toBe(1);
    onlyNamesLogged();
  });

  it("takes a share queued behind an import whose copy could not be kept, once", async () => {
    const { flow, confirms, remounts } = setup({
      promotePending: fail,
      current: async () => PREVIOUS,
    });
    await flow.pick();
    await flow.incoming({ uri: "file:///cache/b.zip", name: "b.zip" });
    expect(confirms).toEqual([]);

    await flow.loaded(LOADED_OK);

    expect(confirms).toEqual(["b.zip"]);
    expect(flow.active()).toBe(true);
    expect(remounts()).toBe(3);
  });

  it("ends the import and does not reject when the page cannot be reloaded after a bad copy", async () => {
    let remounts = 0;
    // The first remount shows the pending copy; only the one after the bad verdict fails.
    const { flow, busy, queued, notified } = setup({}, () =>
      remounts++ === 0 ? Promise.resolve() : fail(),
    );
    await flow.pick();

    await expect(
      flow.loaded({ v: 1, type: "loaded", fingerprint: META.sha256, ok: false, reason: "unzip" }),
    ).resolves.toBeUndefined();

    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(queued).toEqual([]);
    expect(notified).toEqual([COPY.notABackup]);
    onlyNamesLogged();
  });

  it("still words a damaged backup as damaged when the page cannot be reloaded", async () => {
    let remounts = 0;
    const { flow, notified } = setup({}, () => (remounts++ === 0 ? Promise.resolve() : fail()));
    await flow.pick();

    await flow.loaded({ ...LOADED_BAD, reason: "corrupt" });

    expect(notified).toEqual([COPY.damagedBackup]);
    onlyNamesLogged();
  });

  it("keeps a running import when a refused share cannot be released", async () => {
    let choose: (f: SourceFile | null) => void = () => undefined;
    const { flow, busy } = setup({}, undefined, fail, () => new Promise((r) => (choose = r)));
    const picking = flow.pick();

    await expect(
      flow.incoming({ uri: "file:///cache/b.7z", name: "b.7z" }),
    ).resolves.toBeUndefined();

    expect(flow.active()).toBe(true);
    expect(busy).toEqual([]);
    choose(null);
    await picking;
  });

  it("keeps a pick that started while a share waited on its replace question", async () => {
    let choose: (f: SourceFile | null) => void = () => undefined;
    let refuse: (e: Error) => void = () => undefined;
    let asked = false;
    const { flow } = setup(
      { current: async () => META },
      undefined,
      undefined,
      () => new Promise((r) => (choose = r)),
      () =>
        new Promise<boolean>((_, j) => {
          asked = true;
          refuse = j;
        }),
    );
    const sharing = flow.incoming({ uri: "file:///cache/b.zip", name: "b.zip" });
    await vi.waitFor(() => expect(asked).toBe(true));
    const picking = flow.pick();
    refuse(new Error("dialog gone"));
    await sharing;

    expect(flow.active()).toBe(true);
    choose(null);
    await picking;
  });

  it.each([true, false])(
    "asks before a shared file is taken when the saved fog cannot be read (answer %s)",
    async (yes) => {
      const asked: string[] = [];
      const { flow, notified } = setup(
        { current: fail },
        undefined,
        undefined,
        undefined,
        (name) => {
          asked.push(name);
          return Promise.resolve(yes);
        },
      );

      await flow.incoming({ uri: "file:///cache/b.zip", name: "b.zip" });

      expect(asked).toEqual(["b.zip"]);
      expect(flow.active()).toBe(yes);
      expect(notified).toEqual([]);
      expect(warn).toHaveBeenCalledTimes(1);
      onlyNamesLogged();
    },
  );

  it("ends the import when the page dies and the pending copy cannot be read", async () => {
    const { flow, busy, queued } = setup({ pending: fail });
    await flow.pick();

    await expect(flow.processGone(false)).resolves.toBeUndefined();

    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(queued).toEqual([COPY.importFailed]);
    onlyNamesLogged();
  });

  it("says at once that an import could not begin, and releases its file", async () => {
    const { flow, queued, notified, released, remounts } = setup({ beginImport: fail });
    await flow.pick();

    expect(flow.active()).toBe(false);
    expect(notified).toEqual([COPY.importFailed]);
    expect(queued).toEqual([]);
    expect(released).toEqual(["file:///cache/a.zip"]);
    expect(remounts()).toBe(0);
    expect(warn).toHaveBeenCalledTimes(1);
    onlyNamesLogged();
  });

  it("drops a copy the page could not be reloaded to show", async () => {
    const discarded: string[] = [];
    const { flow, busy, notified } = setup(
      { discardPending: async () => void discarded.push("d") },
      fail,
    );

    await expect(flow.pick()).resolves.toBeUndefined();

    expect(discarded).toEqual(["d"]);
    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(notified).toEqual([COPY.importFailed]);
    onlyNamesLogged();
  });

  it("drops an interrupted import's copy even when the pending copy cannot be read", async () => {
    const discarded: string[] = [];
    const { flow, busy, queued } = setup({
      pending: fail,
      discardPending: async () => void discarded.push("d"),
    });
    await flow.pick();

    await flow.processGone(false);

    expect(discarded).toEqual(["d"]);
    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(queued).toEqual([COPY.importFailed]);
    onlyNamesLogged();
  });

  it("says an interrupted import failed once when its copy can neither be read nor dropped", async () => {
    const { flow, queued } = setup({ pending: fail, discardPending: fail });
    await flow.pick();

    await expect(flow.processGone(false)).resolves.toBeUndefined();

    expect(flow.active()).toBe(false);
    expect(queued).toEqual([COPY.importFailed]);
    expect(warn).toHaveBeenCalledTimes(2);
    onlyNamesLogged();
  });

  it("says nothing when the page dies before a copy was staged", async () => {
    const discarded: string[] = [];
    let choose: (file: SourceFile | null) => void = () => undefined;
    const { flow, queued } = setup(
      { pending: async () => null, discardPending: async () => void discarded.push("d") },
      undefined,
      undefined,
      () =>
        new Promise((resolve) => {
          choose = resolve;
        }),
    );
    const picking = flow.pick();

    await flow.processGone(false);

    expect(queued).toEqual([]);
    expect(discarded).toEqual([]);
    choose(null);
    await picking;
  });

  it("says once that a staged copy the store no longer gives failed when the page dies", async () => {
    const discardPending = vi.fn(async () => undefined);
    const { flow, queued, busy } = setup({ pending: async () => null, discardPending });
    await flow.pick();

    await flow.processGone(false);
    await flow.processGone(false);

    expect(queued).toEqual([COPY.importFailed]);
    expect(discardPending).toHaveBeenCalledOnce();
    expect(busy).toEqual([true, false]);
  });

  it("releases the cached file of a share queued behind an import when the page dies", async () => {
    const { flow, released, busy, queued } = setup({ pending: async () => null });
    await flow.pick();
    await flow.incoming({ uri: "file:///cache/b.zip", name: "b.zip" });
    expect(released).toEqual(["file:///cache/a.zip"]);

    await flow.processGone(false);

    expect(released).toEqual(["file:///cache/a.zip", "file:///cache/b.zip"]);
    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(queued).toEqual([COPY.importFailed]);
  });

  it("releases nothing more when the page dies with no share queued", async () => {
    const { flow, released } = setup({ pending: async () => null });
    await flow.pick();

    await flow.processGone(false);

    expect(released).toEqual(["file:///cache/a.zip"]);
  });

  it("does not hand the share a dead page dropped to the next import", async () => {
    const { flow, released, remounts } = setup({ pending: async () => null });
    await flow.pick();
    await flow.incoming({ uri: "file:///cache/b.zip", name: "b.zip" });
    await flow.processGone(false);
    const before = remounts();

    await flow.pick();

    expect(released.filter((u) => u.endsWith("b.zip"))).toHaveLength(1);
    expect(remounts()).toBe(before + 1);
  });

  it("logs a failed release of the queued share by class only and still ends the flow", async () => {
    const released: string[] = [];
    const { flow, busy, queued } = setup(
      { pending: async () => null },
      async () => undefined,
      async (uri) => {
        released.push(uri);
        if (uri.endsWith("b.zip")) throw new Error("cannot delete /data/user/0/cache/b.zip");
      },
    );
    await flow.pick();
    await flow.incoming({ uri: "file:///cache/b.zip", name: "b.zip" });

    await expect(flow.processGone(false)).resolves.toBeUndefined();

    expect(released).toContain("file:///cache/b.zip");
    expect(flow.active()).toBe(false);
    expect(busy.at(-1)).toBe(false);
    expect(queued).toEqual([COPY.importFailed]);
    expect(warn).toHaveBeenCalledTimes(1);
    onlyNamesLogged();
  });

  it("says only that the file is not a zip when a refused share cannot be released", async () => {
    const notified: string[] = [];
    const flow = createImportFlow({
      store: {
        recover: async () => ({ discardedPending: false }),
        current: async () => null,
        pending: async () => null,
        beginImport: async () => META,
        promotePending: async () => undefined,
        discardPending: async () => undefined,
        clear: async () => undefined,
      },
      pickFile: async () => null,
      confirmReplace: async () => true,
      notify: (t) => notified.push(t),
      releaseSource: fail,
      setBusy: () => undefined,
      queueNotice: () => undefined,
      remount: async () => undefined,
    });

    await flow.incoming({ uri: "file:///cache/b.7z", name: "b.7z" });

    expect(notified).toEqual([COPY.zipOnly]);
    onlyNamesLogged();
  });
});

// A share's replace question (and the store read before it) can stay open while a pick starts; these hold the
// share at each await so the pick can start in between.
function racing(opts: {
  current: "saved" | "none";
  /** What the store answers to `beginImport` for a file; the default begins it. */
  begin?: (name: string) => Promise<CopyMeta>;
  /** What `releaseSource` does for a uri after it is recorded; the default returns at once. */
  release?: (uri: string) => Promise<void>;
}) {
  const begun: string[] = [];
  const released: string[] = [];
  const asked: string[] = [];
  const answers: Array<(yes: boolean) => void> = [];
  const failAnswers: Array<(e: Error) => void> = [];
  const reads: Array<() => void> = [];
  let pickDone: (f: SourceFile | null) => void = () => undefined;
  let pickFail: (e: Error) => void = () => undefined;
  const flow = createImportFlow({
    store: {
      recover: async () => ({ discardedPending: false }),
      current: () =>
        new Promise((r) => {
          reads.push(() => r(opts.current === "saved" ? META : null));
        }),
      pending: async () => META,
      beginImport: async (file) => {
        begun.push(file.name);
        return opts.begin ? opts.begin(file.name) : META;
      },
      promotePending: async () => undefined,
      discardPending: async () => undefined,
      clear: async () => undefined,
    },
    pickFile: () =>
      new Promise((r, j) => {
        pickDone = r;
        pickFail = j;
      }),
    confirmReplace: (name) =>
      new Promise<boolean>((r, j) => {
        asked.push(name);
        answers.push(r);
        failAnswers.push(j);
      }),
    notify: () => undefined,
    releaseSource: async (uri) => {
      released.push(uri);
      await opts.release?.(uri);
    },
    setBusy: () => undefined,
    queueNotice: () => undefined,
    remount: async () => undefined,
  });
  const tick = () => new Promise((r) => setTimeout(r, 0));
  const share = (name: string) => flow.incoming({ uri: `file:///cache/${name}`, name });
  /** Starts a pick, hands it a.zip and waits until its copy is staged. */
  const pickA = async () => {
    const picking = flow.pick();
    pickDone({ uri: "file:///cache/a.zip", name: "a.zip" });
    await picking;
  };
  /** Lets the share's store read finish, so it waits on its replace question. */
  const readSaved = async () => {
    reads.shift()?.();
    await tick();
  };
  /** Starts a pick and leaves the picker open; `cancelPick` closes it with no file. */
  const startPick = () => flow.pick();
  const cancelPick = () => pickDone(null);
  const finishPick = (f: SourceFile | null) => pickDone(f);
  const failPick = () => pickFail(new Error("picker gone"));
  /** A share b whose question was confirmed while the picker was open, so it waits in the queue. */
  const queueBehindPick = async () => {
    const sharing = share("b.zip");
    await readSaved();
    const picking = startPick();
    answers[0]?.(true);
    await sharing;
    return { picking }; // wrapped: returning the promise itself would make the caller wait for the pick to end
  };
  /** The hand-over a pick that ended without a verdict must make: the queued share is asked about again. */
  const askAgain = async (picking: Promise<void>) => {
    await tick();
    reads.shift()?.();
    await tick();
    answers[1]?.(true);
    await picking;
  };
  return {
    flow,
    begun,
    released,
    asked,
    answers,
    failAnswers,
    reads,
    share,
    pickA,
    readSaved,
    tick,
    startPick,
    cancelPick,
    finishPick,
    failPick,
    queueBehindPick,
    askAgain,
  };
}

describe("an import whose staged copy is gone", () => {
  // Starts an import and holds the discard of its end open until `finish`.
  async function endingImport(over: Partial<FogStore> = {}) {
    let finish!: () => void;
    const discarding = new Promise<undefined>((resolve) => {
      finish = () => resolve(undefined);
    });
    const s = setup({ discardPending: () => discarding, ...over });
    await s.flow.pick();
    const waiting = s.flow.waiting();
    if (!waiting) throw new Error("no import is waiting");
    return { ...s, waiting, ended: s.flow.copyGone(waiting), finish };
  }

  it("is not ended a second time by a store read that fails meanwhile", async () => {
    const { flow, notified, busy, waiting, ended, finish } = await endingImport();
    expect(flow.waiting()).toBeNull();
    await flow.fail(waiting);
    finish();
    await ended;
    expect(notified).toEqual([COPY.importFailed]);
    expect(busy).toEqual([true, false]);
  });

  it("stays the running import when the page dies meanwhile, until it has ended", async () => {
    const { flow, notified, queued, busy, ended, finish } = await endingImport({
      pending: async () => null,
    });
    await flow.processGone(false);
    expect(flow.active()).toBe(true);
    finish();
    await ended;
    expect(flow.active()).toBe(false);
    expect(busy).toEqual([true, false]);
    expect(notified).toEqual([COPY.importFailed]);
    expect(queued).toEqual([]);
  });

  it("is not told a second time while a dead page's import is being dropped", async () => {
    let finish: () => void = () => undefined;
    const discarding = new Promise<undefined>((resolve) => {
      finish = () => resolve(undefined);
    });
    const { flow, notified, queued } = setup({
      pending: async () => null,
      discardPending: () => discarding,
    });
    await flow.pick();
    const waiting = flow.waiting();
    const gone = flow.processGone(false);
    await Promise.resolve();
    await Promise.resolve();
    if (waiting) await Promise.race([flow.copyGone(waiting), Promise.resolve()]);
    finish();
    await gone;
    expect(waiting).not.toBeNull();
    expect(notified).toEqual([]);
    expect(queued).toEqual([COPY.importFailed]);
  });

  it("touches nothing of the import that came after the one it was asked about", async () => {
    const discardPending = vi.fn(async () => undefined);
    const { flow, notified } = setup({ discardPending });
    await flow.pick();
    const first = flow.waiting();
    await flow.fail(first);
    await flow.pick();
    if (first) await flow.copyGone(first);
    await flow.fail(first);
    await flow.fail(null);
    expect(first).not.toBeNull();
    expect(notified).toEqual([COPY.importFailed]); // the first one's
    expect(discardPending).not.toHaveBeenCalled();
    expect(flow.active()).toBe(true);
  });
});

describe("a share that waits while a pick starts", () => {
  it("queues the share when the user confirms, then asks again after the pick ends", async () => {
    const t = racing({ current: "saved" });
    const sharing = t.share("b.zip");
    await t.readSaved();
    expect(t.asked).toEqual(["b.zip"]);

    await t.pickA();
    expect(t.begun).toEqual(["a.zip"]);
    t.answers[0]?.(true);
    await sharing;

    expect(t.begun).toEqual(["a.zip"]);
    expect(t.flow.active()).toBe(true);

    const ended = t.flow.loaded(LOADED_OK);
    await t.tick();
    t.reads.shift()?.();
    await t.tick();
    expect(t.asked).toEqual(["b.zip", "b.zip"]);
    t.answers[1]?.(true);
    await ended;

    expect(t.begun).toEqual(["a.zip", "b.zip"]);
  });

  it("queues nothing when the user cancels", async () => {
    const t = racing({ current: "saved" });
    const sharing = t.share("b.zip");
    await t.readSaved();
    await t.pickA();

    t.answers[0]?.(false);
    await sharing;
    await t.flow.loaded(LOADED_OK);
    await t.tick();

    expect(t.asked).toEqual(["b.zip"]);
    expect(t.begun).toEqual(["a.zip"]);
    // a.zip is released once the pick staged it; b.zip is released because it will never be imported
    expect(t.released).toEqual(["file:///cache/a.zip", "file:///cache/b.zip"]);
  });

  it("queues the share when the pick starts during the store read, with no question to confirm", async () => {
    const t = racing({ current: "none" });
    const sharing = t.share("b.zip");
    await t.pickA();

    t.reads.shift()?.();
    await sharing;
    expect(t.begun).toEqual(["a.zip"]);
    expect(t.asked).toEqual([]);

    const ended = t.flow.loaded(LOADED_OK);
    await t.tick();
    t.reads.shift()?.();
    await ended;

    expect(t.begun).toEqual(["a.zip", "b.zip"]);
  });

  it("keeps only the newer of two queued shares when they queue in order, and releases the older one's file", async () => {
    const t = racing({ current: "saved" });
    const first = t.share("b.zip");
    await t.readSaved();
    await t.pickA();
    t.answers[0]?.(true);
    await first;

    await t.share("c.zip");

    expect(t.released).toEqual(["file:///cache/a.zip", "file:///cache/b.zip"]);
    const ended = t.flow.loaded(LOADED_OK);
    await t.tick();
    t.reads.shift()?.();
    await t.tick();
    expect(t.asked).toEqual(["b.zip", "c.zip"]);
    t.answers[1]?.(true);
    await ended;

    expect(t.begun).toEqual(["a.zip", "c.zip"]);
  });

  it("hands the queued share over when the pick is cancelled in the picker", async () => {
    const t = racing({ current: "saved" });
    const { picking } = await t.queueBehindPick();

    t.cancelPick();
    await t.askAgain(picking);

    expect(t.asked).toEqual(["b.zip", "b.zip"]);
    expect(t.begun).toEqual(["b.zip"]);
  });

  it("hands the queued share over when the picked file is not a zip", async () => {
    const t = racing({ current: "saved" });
    const { picking } = await t.queueBehindPick();

    t.finishPick({ uri: "file:///cache/a.txt", name: "a.txt" });
    await t.askAgain(picking);

    expect(t.asked).toEqual(["b.zip", "b.zip"]);
    expect(t.begun).toEqual(["b.zip"]);
  });

  it("hands the queued share over when the picked import cannot begin", async () => {
    const t = racing({
      current: "saved",
      begin: (name) =>
        name === "a.zip" ? Promise.reject(new Error("disk full")) : Promise.resolve(META),
    });
    const { picking } = await t.queueBehindPick();

    t.finishPick({ uri: "file:///cache/a.zip", name: "a.zip" });
    await t.askAgain(picking);

    expect(t.asked).toEqual(["b.zip", "b.zip"]);
    expect(t.begun).toEqual(["a.zip", "b.zip"]);
  });

  it("hands the queued share over when the picker fails", async () => {
    const t = racing({ current: "saved" });
    const { picking } = await t.queueBehindPick();

    t.failPick();
    await t.askAgain(picking);

    expect(t.asked).toEqual(["b.zip", "b.zip"]);
    expect(t.begun).toEqual(["b.zip"]);
  });

  it("hands the next queued share over when a share's own import cannot begin", async () => {
    let failB: (e: Error) => void = () => undefined;
    const t = racing({
      current: "none",
      begin: (name) =>
        name === "b.zip"
          ? new Promise<CopyMeta>((_, j) => {
              failB = j;
            })
          : Promise.resolve(META),
    });
    const first = t.share("b.zip");
    t.reads.shift()?.();
    await t.tick();
    await t.share("c.zip");

    failB(new Error("disk full"));
    await t.tick();
    t.reads.shift()?.(); // b's incoming does not end until the queued c has been handled
    await first;

    expect(t.begun).toEqual(["b.zip", "c.zip"]);
    expect(t.flow.active()).toBe(true);
  });

  it("keeps the share that reaches the queue last, and releases the one it replaces", async () => {
    const t = racing({ current: "saved" });
    const b = t.share("b.zip");
    await t.readSaved();
    await t.pickA();
    await t.share("c.zip");
    expect(t.released).toEqual(["file:///cache/a.zip"]);

    t.answers[0]?.(true);
    await b;

    expect(t.released).toEqual(["file:///cache/a.zip", "file:///cache/c.zip"]);
    const ended = t.flow.loaded(LOADED_OK);
    await t.tick();
    t.reads.shift()?.();
    await t.tick();
    expect(t.asked).toEqual(["b.zip", "b.zip"]);
    t.answers[1]?.(true);
    await ended;
    expect(t.begun).toEqual(["a.zip", "b.zip"]);
  });

  it("keeps the cached copy when the same file is shared twice while a pick runs", async () => {
    const t = racing({ current: "saved" });
    const { picking } = await t.queueBehindPick();
    await t.share("b.zip");

    expect(t.released).toEqual([]);
    t.cancelPick();
    await t.askAgain(picking);

    expect(t.begun).toEqual(["b.zip"]);
  });

  it("does not hand a share over a second time when its own import's verdict arrives", async () => {
    const t = racing({ current: "saved" });
    const { picking } = await t.queueBehindPick();
    t.cancelPick();
    await t.askAgain(picking);
    expect(t.begun).toEqual(["b.zip"]);

    await t.flow.loaded(LOADED_OK);
    await t.tick();

    expect(t.asked).toEqual(["b.zip", "b.zip"]);
    expect(t.begun).toEqual(["b.zip"]);
    expect(t.flow.active()).toBe(false);
  });

  it("imports the share at once when no pick starts meanwhile", async () => {
    const t = racing({ current: "saved" });
    const sharing = t.share("b.zip");
    await t.readSaved();
    t.answers[0]?.(true);
    await sharing;

    expect(t.begun).toEqual(["b.zip"]);
    expect(t.asked).toEqual(["b.zip"]);
    expect(t.flow.active()).toBe(true);
  });
});

// The share intent names its cache copy after the file, so two shares of one file have one path and one release
// would delete the other's copy: the file goes only when the last share holding it is done with it.
describe("one file shared twice", () => {
  const B = "file:///cache/b.zip";
  const gate = () => {
    let open: () => void = () => undefined;
    let refuse: (e: Error) => void = () => undefined;
    const promise = new Promise<void>((r, j) => {
      open = r;
      refuse = j;
    });
    return { promise, open, refuse };
  };

  it("keeps the copy for the queued share when the running import has taken its own", async () => {
    const held = gate();
    let calls = 0;
    const releasedAtBegin: number[] = [];
    let t!: ReturnType<typeof racing>;
    t = racing({
      current: "none",
      begin: async () => {
        releasedAtBegin.push(t.released.length);
        if (calls++ === 0) await held.promise;
        return META;
      },
    });
    const first = t.share("b.zip");
    await t.tick();
    t.reads.shift()?.();
    await t.tick();
    const second = t.share("b.zip");
    await t.tick();
    held.open();
    await first;
    expect(t.released).toEqual([]);

    const ended = t.flow.loaded(LOADED_OK);
    await t.tick();
    t.reads.shift()?.();
    await Promise.all([ended, second]);

    expect(releasedAtBegin).toEqual([0, 0]);
    expect(t.released).toEqual([B]);
  });

  it("keeps the copy for the queued share when the replace question is cancelled", async () => {
    const t = racing({ current: "saved" });
    const first = t.share("b.zip");
    await t.readSaved();
    const picking = t.startPick();
    await t.share("b.zip");

    t.answers[0]?.(false);
    await first;
    expect(t.released).toEqual([]);

    t.cancelPick();
    await t.askAgain(picking);

    expect(t.begun).toEqual(["b.zip"]);
    expect(t.released).toEqual([B]);
  });

  it("keeps the copy for the queued share when the running import cannot begin", async () => {
    const held = gate();
    let calls = 0;
    const t = racing({
      current: "none",
      begin: async () => {
        if (calls++ === 0) {
          await held.promise;
          throw new Error("disk full");
        }
        return META;
      },
    });
    const first = t.share("b.zip");
    await t.tick();
    t.reads.shift()?.();
    await t.tick();
    const second = t.share("b.zip");
    await t.tick();
    held.open();
    await t.tick();
    expect(t.released).toEqual([]);

    t.reads.shift()?.();
    await Promise.all([first, second]);

    expect(t.begun).toEqual(["b.zip", "b.zip"]);
    expect(t.released).toEqual([B]);
  });

  it("keeps the copy for the queued share when the share's own question fails", async () => {
    const t = racing({ current: "saved" });
    const first = t.share("b.zip");
    await t.readSaved();
    const picking = t.startPick();
    await t.share("b.zip");

    t.failAnswers[0]?.(new Error("dialog gone"));
    await first;
    expect(t.released).toEqual([]);

    t.cancelPick();
    await t.askAgain(picking);

    expect(t.begun).toEqual(["b.zip"]);
    expect(t.released).toEqual([B]);
  });

  it("deletes the copy once the last of two shares is done with it", async () => {
    const t = racing({ current: "saved" });
    const { picking } = await t.queueBehindPick();
    await t.share("b.zip");
    t.cancelPick();
    await t.askAgain(picking);

    expect(t.released).toEqual([B]);
  });

  it("keeps the file a running import is still reading when the page dies with the same file queued", async () => {
    const held = gate();
    const t = racing({
      current: "none",
      begin: async () => {
        await held.promise;
        return META;
      },
    });
    const first = t.share("b.zip");
    await t.tick();
    t.reads.shift()?.();
    await t.tick();
    await t.share("b.zip");

    await t.flow.processGone(false);
    expect(t.released).toEqual([]);

    held.open();
    await first;
    // the queued share waits for the import, which goes on, and is the last to hold the file
    expect(t.released).toEqual([]);
    const ended = t.flow.loaded(LOADED_OK);
    await t.tick();
    t.reads.shift()?.();
    await ended;
    expect(t.begun).toEqual(["b.zip", "b.zip"]);
    expect(t.released).toEqual([B]);
  });

  it("asks about the newer share next while the older queued share's release is still pending", async () => {
    const releasing = gate();
    const t = racing({
      current: "saved",
      release: (uri) => (uri.endsWith("b.zip") ? releasing.promise : Promise.resolve()),
    });
    const first = t.share("b.zip");
    await t.readSaved();
    await t.pickA();
    t.answers[0]?.(true);
    await first;
    const second = t.share("c.zip");
    await t.tick();

    const ended = t.flow.loaded(LOADED_OK);
    await t.tick();
    t.reads.shift()?.();
    await t.tick();
    expect(t.asked).toEqual(["b.zip", "c.zip"]);

    releasing.open();
    t.answers[1]?.(true);
    await Promise.all([ended, second]);
    expect(t.begun).toEqual(["a.zip", "c.zip"]);
  });
});

describe("a backup with damaged tiles, over the real fog store", () => {
  const SOURCES = {
    "file:///cache/saved.zip": new Uint8Array([1]),
    "file:///cache/a.zip": new Uint8Array([2]),
  };

  async function damagedImport(savedBefore: boolean) {
    const fs = createMemoryFileStore({ sources: SOURCES });
    let clock = 0;
    const store = createFogStore(fs, {
      sha256Hex: async (b) => String(b[0]).repeat(64),
      now: () => ++clock,
    });
    if (savedBefore) {
      await store.beginImport({ uri: "file:///cache/saved.zip", name: "saved.zip" }, "picker");
      await store.promotePending();
    }
    const h = setup(store);
    await h.flow.pick();
    const before = h.remounts();
    const verdict = (corrupt: number) =>
      h.flow.loaded({ ...LOADED_OK, fingerprint: "2".repeat(64), corrupt });
    return { ...h, fs, store, before, verdict };
  }

  it.each([
    [
      1,
      "That backup is damaged: 1 of its fog tiles couldn't be read. Your saved fog is unchanged.",
    ],
    [
      3,
      "That backup is damaged: 3 of its fog tiles couldn't be read. Your saved fog is unchanged.",
    ],
  ])("keeps the saved copy and says so once (%i damaged)", async (corrupt, text) => {
    const h = await damagedImport(true);

    await h.verdict(corrupt);

    expect((await h.store.current())?.name).toBe("saved.zip");
    expect(await h.store.pending()).toBeNull();
    expect(h.queued).toEqual([text]);
    expect(h.notified).toEqual([]);
    expect(h.remounts()).toBe(h.before + 1);
    expect(h.flow.active()).toBe(false);
    expect(h.busy.at(-1)).toBe(false);
  });

  it("keeps the good tiles when nothing is saved", async () => {
    const h = await damagedImport(false);

    await h.verdict(1);

    expect((await h.store.current())?.name).toBe("a.zip");
    expect(h.queued).toEqual([]);
    expect(h.remounts()).toBe(h.before);
    expect(h.busy.at(-1)).toBe(false);
  });

  it("does not replace the saved copy when the store cannot say there is one", async () => {
    const h = await damagedImport(true);
    const { readText } = h.fs;
    // The pointer is read by the question; the discard after it reads pending.json and the pointer again.
    let failures = 1;
    h.fs.readText = async (name) => {
      if (name.startsWith("current-") && failures-- > 0) throw new Error("disk at /data/user/0");
      return readText(name);
    };

    await h.verdict(1);

    expect((await h.store.current())?.name).toBe("saved.zip");
    expect(await h.store.pending()).toBeNull();
    expect(h.queued).toHaveLength(1);
    onlyNamesLogged();
  });

  it("keeps the saved copy, and says so once, when the damaged one cannot be dropped", async () => {
    const h = await damagedImport(true);
    const { remove } = h.fs;
    h.fs.remove = async (name) => {
      if (name === "pending.json") throw new Error("disk at /data/user/0");
      return remove(name);
    };

    await h.verdict(1);

    expect((await h.store.current())?.name).toBe("saved.zip");
    expect(h.notified).toEqual([COPY.importFailed]);
    expect(h.queued).toEqual([]);
    expect(h.remounts()).toBe(h.before);
    expect(h.busy.at(-1)).toBe(false);
    onlyNamesLogged();
  });
});
