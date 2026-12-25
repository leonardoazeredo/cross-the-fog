import { createHash } from "node:crypto";
import { readdirSync, readFileSync, rmSync } from "node:fs";
import { dirname, join } from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createBackupFlow } from "../../../src/backup/backup.js";
import { createDatabaseReplacer } from "../../../src/backup/replace.js";
import { createRestoreFlow } from "../../../src/backup/restore.js";
import type { NativeToWeb } from "../../../src/bridge/protocol.js";
import { type Controller, createController } from "../../../src/controller.js";
import { COPY } from "../../../src/copy.js";
import { createBackupFlows } from "../../../src/flows/backup.js";
import { type ComposedFlows, createFlows } from "../../../src/flows/compose.js";
import { createExportFlow } from "../../../src/flows/exportFlow.js";
import { createShell, type Shell } from "../../../src/flows/shell.js";
import { createFogStore } from "../../../src/fog/store.js";
import { createActivityStore } from "../../../src/history/activityStore.js";
import {
  createMemoryActivityStore,
  createMemoryRouteStore,
} from "../../../src/history/memoryStores.js";
import type { ActivityStore } from "../../../src/history/types.js";
import { createFakeWatchLink, type FakeWatchLink } from "../../../src/link/fakeWatchLink.js";
import { createPassphraseAsker } from "../../../src/ui/passphraseAsker.js";
import { createHarness, type Harness } from "../../support/backupHarness.js";
import { createMemoryExportFs, type MemoryExportFs } from "../../support/memoryExportFs.js";
import { createMemoryFileStore, type MemoryFileStore } from "../../support/memoryFileStore.js";
import { copyNodeBackup, openNodeBackup } from "../../support/nodeSqliteDriver.js";

// The native module's save dialog, one for the phone and not one for each screen.
const dialog = vi.hoisted(() => ({
  sizeOf: (_path: string): number => 0,
  answer: async (): Promise<string | null> => null,
  copy: async (_path: string): Promise<number> => 0,
}));
vi.mock("expo-document-picker", () => ({}));
vi.mock("expo-file-system", () => ({
  Paths: {},
  Directory: class {},
  File: class {
    readonly size: number;
    constructor(uri: string) {
      this.size = dialog.sizeOf(decodeURIComponent(uri.replace("file://", "")));
    }
  },
}));
vi.mock("../../../src/platform/platformModule.js", () => ({
  createDocument: () => dialog.answer(),
  copyToUri: (path: string) => dialog.copy(path),
  displayNameOf: async () => "chosen name",
}));
const { saveFileAs } = await import("../../../src/platform/backupPlatform.js");

// Two screens in one process, each wired as WebShell wires them.
const FOG = { a: new Uint8Array([1, 2, 3]), b: new Uint8Array([4, 5, 6]) };
type Name = keyof typeof FOG;
const uri = (name: Name) => `file:///cache/${name}.zip`;
const sources = { [uri("a")]: FOG.a, [uri("b")]: FOG.b };
const sha = (b: Uint8Array) => createHash("sha256").update(b).digest("hex");
const nameOf = (fingerprint: string) =>
  (["a", "b"] as const).find((name) => sha(FOG[name]) === fingerprint);
const WALK = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const WALK_IN_BACKUP = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
const GPX =
  '<gpx><trk><trkseg><trkpt lat="51.4769" lon="0.0005"><time>2026-03-01T10:00:00Z</time></trkpt></trkseg></trk></gpx>';
const RESTORED = "Restored: history, routes, fog and settings.";
const FOG_NOT_REPLACED = "History restored, but the saved fog is unchanged. Import it again.";

/** Where a restore can be held. */
type Step = "passphrase" | "confirm" | "replace" | "settings";

interface Phone {
  fs: MemoryFileStore;
  openShell: () => Shell;
  link: FakeWatchLink;
  /** The history database and the temporary files; none in the tests of an import. */
  db?: Harness;
  backupPath: string;
  /** Where an export is put together. */
  exports: MemoryExportFs;
  saveAs: typeof saveFileAs;
  /** Called at a step of a restore, when it picks and copies its file, and before a walk is stored. */
  at: Partial<Record<Step | "pick" | "copy" | "store", () => Promise<unknown>>>;
}

interface Screen {
  c: Controller;
  flows: ComposedFlows;
  sent: NativeToWeb[];
  said: string[];
  load: { now: number };
  /** Android takes the screen away: it asks and hears nothing more, and what it had begun goes on. */
  end(): void;
}

const dbs: Harness[] = [];
let warn: ReturnType<typeof vi.spyOn>;
beforeEach(() => {
  warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
});
afterEach(() => {
  vi.restoreAllMocks();
  for (const db of dbs.splice(0)) db.cleanup();
});

function phone(fs = createMemoryFileStore({ sources: { ...sources } }), db?: Harness): Phone {
  let clock = 0;
  const backupPath = db ? join(db.dir, "saved.db") : "";
  return {
    fs,
    openShell: createShell({
      openFolder: () => fs,
      sha256Hex: async (b) => sha(b),
      now: () => (clock += 1000),
    }),
    link: createFakeWatchLink(),
    ...(db && { db }),
    backupPath,
    exports: createMemoryExportFs(),
    saveAs: async (path, name) => {
      copyNodeBackup(path, backupPath);
      return { name };
    },
    at: {},
  };
}

async function save(p: Phone, name: Name): Promise<void> {
  const { store } = p.openShell();
  await store.beginImport({ uri: uri(name), name: `${name}.zip` }, "picker");
  await store.promotePending();
}

function historyIn(db: Harness, at: Phone["at"] = {}): ActivityStore {
  const inDb = <R>(fn: (store: ReturnType<typeof createActivityStore>) => Promise<R>) =>
    db.gate.shared(() => fn(createActivityStore(db.db)));
  return {
    async add(a) {
      await at.store?.();
      return inDb(async (s) => ({ ...(await s.add(a)), provisional: false }));
    },
    list: () => inDb((s) => s.list()),
    listReadable: () => inDb((s) => s.listReadable()),
    get: (id) => inDb((s) => s.get(id)),
    gpx: (id) => inDb((s) => s.gpx(id)),
    delete: (id) => inDb((s) => s.delete(id)),
  };
}

const scratchFiles = (db: Harness) => dirname(db.scratch.path("any"));

function screen(p: Phone, cleaners: (() => unknown)[] = []): Screen {
  const { fs, store, guard, hold, cleanOnce } = p.openShell();
  const { db } = p;
  const sent: NativeToWeb[] = [];
  const said: string[] = [];
  const load = { now: 0 };
  const done = async () => undefined;
  const passphrases = createPassphraseAsker(async (request) => {
    if (!request) return;
    await p.at.passphrase?.();
    request.resolve({ kind: "passphrase", passphrase: "correct horse" });
  });
  const exportFlow = createExportFlow({
    fs: p.exports,
    saveAs: p.saveAs,
    notify: (t) => said.push(t),
    status: (exportId, state) => sent.push({ v: 1, type: "exportStatus", exportId, state }),
    now: () => 0,
  });
  cleanOnce([
    ...cleaners,
    exportFlow.clear,
    ...(db
      ? [
          () => {
            for (const name of readdirSync(scratchFiles(db))) rmSync(join(scratchFiles(db), name));
          },
        ]
      : []),
  ]);
  let stop = () => {};
  const composed = createFlows({
    link: p.link,
    activities: db ? historyIn(db, p.at) : createMemoryActivityStore(),
    routes: createMemoryRouteStore(),
    send: (m) => sent.push(m),
    revisionOf: async (gpx) => sha(new TextEncoder().encode(gpx)),
    now: () => 0,
    exportFlow,
    hold,
    ...(db && {
      backup: createBackupFlows({
        notify: (t) => said.push(t),
        alert: (t) => said.push(t),
        backup: createBackupFlow({
          withDb: (fn) => db.gate.shared(() => fn(db.db)),
          openBackup: openNodeBackup,
          fogStore: store,
          fs,
          scratch: db.scratch,
          settings: { request: async () => '{"f2m_units":"imperial"}' },
          askPassphrase: () => passphrases.ask("backup"),
          confirmUnencrypted: async () => true,
          saveAs: p.saveAs,
          now: () => 0,
        }),
        restore: createRestoreFlow({
          pickFile: () => {
            const picked = async () => {
              await p.at.pick?.();
              return { uri: "content://downloads/b.db", name: "b.db" };
            };
            return passphrases.untilEnd(picked());
          },
          copyFromUri: async (_uri, dest) => {
            await p.at.copy?.();
            copyNodeBackup(p.backupPath, dest);
            return { size: 8192, head: "00".repeat(16) };
          },
          scratch: db.scratch,
          openBackup: openNodeBackup,
          replaceDatabase: async (backup) => {
            await p.at.replace?.();
            await createDatabaseReplacer(db.replacerDeps())(backup);
          },
          fogStore: store,
          confirm: async () => {
            await p.at.confirm?.();
            return true;
          },
          askPassphrase: () => passphrases.ask("restore"),
          settings: { apply: async () => void (await p.at.settings?.()) },
        }),
      }),
    }),
  });
  const flows: ComposedFlows = {
    ...composed,
    start() {
      stop = composed.start();
      return stop;
    },
  };
  const c = createController({
    store,
    guard,
    fs,
    send(msg) {
      sent.push(msg);
      if (msg.type === "notice") said.push(msg.text);
    },
    remount: (n) => {
      load.now = n;
    },
    pickFile: async () => ({ uri: uri("b"), name: "b.zip" }),
    confirmReplace: async () => true,
    confirmClear: async () => true,
    notify: (t) => said.push(t),
    shareExport: done,
    openExternal: done,
    openAbout: () => undefined,
    openPairing: () => undefined,
    exitApp: () => undefined,
    releaseSource: done,
    setBusy: () => undefined,
    now: () => 0,
    chunkBytes: 1_048_576,
    flows,
  });
  const end = () => {
    passphrases.end();
    stop();
  };
  return { c, flows, sent, said, load, end };
}

/** The page of a screen, until it stands: it asks for the copy that it is told of and gives a good verdict. */
async function settlePage(s: Screen): Promise<void> {
  for (let i = 0; i < 6; i++) {
    const load = s.load.now;
    s.sent.length = 0;
    await s.c.onWebMessage({ v: 1, type: "ready" }, load);
    const told = s.sent.find((m) => m.type === "reload");
    if (told) {
      const { fingerprint } = told;
      await s.c.onWebMessage({ v: 1, type: "needBytes", fingerprint }, load);
      if (s.sent.some((m) => m.type === "chunk"))
        await s.c.onWebMessage({ v: 1, type: "loaded", fingerprint, ok: true, tiles: 1 }, load);
    }
    if (s.load.now === load) return;
  }
  throw new Error("the page never stands");
}

async function start(s: Screen): Promise<void> {
  await s.c.start();
  await settlePage(s);
}

const pick = (s: Screen) => s.c.onWebMessage({ v: 1, type: "pickBackup" }, s.load.now);
const restore = (s: Screen) => s.c.onWebMessage({ v: 1, type: "restore" }, s.load.now);
const backup = (s: Screen) => s.c.onWebMessage({ v: 1, type: "backup" }, s.load.now);
const exportFog = (s: Screen) =>
  s.c.onWebMessage(
    {
      v: 1,
      type: "exportBinary",
      exportId: "e1",
      name: "aaaa",
      index: 0,
      total: 1,
      files: 1,
      data: "AQID",
    },
    s.load.now,
  );

/** What the next start of the app finds saved, with its zip. */
async function afterRestart(files: Map<string, Uint8Array>): Promise<Name | null> {
  const fs = createMemoryFileStore({ files: new Map(files) });
  const store = createFogStore(fs, { sha256Hex: async (b) => sha(b), now: () => 0 });
  await store.recover();
  const saved = await store.current();
  if (!saved) return null;
  const name = nameOf(saved.sha256);
  if (!name) throw new Error("a fog that nobody brought");
  expect(fs.files.get(`${saved.sha256}.zip`)).toEqual(FOG[name]);
  return name;
}

/** Numbers from 0 to 1 that are the same for the same seed. */
function randomFrom(seed: number): () => number {
  let state = seed;
  return () => {
    state = (state + 0x6d2b79f5) | 0;
    let t = Math.imul(state ^ (state >>> 15), 1 | state);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 2 ** 32;
  };
}

/**
 * Lets the file calls that are under way go on one at a time, in the order of `random`. Each stops before its effect and
 * once more before its answer, so an answer can be old when it comes; `createText` writes and then moves.
 */
function oneAtATime(fs: MemoryFileStore, random: () => number) {
  const waiting: { call: string; go: () => void }[] = [];
  const trace: string[] = [];
  const turn = (call: string) => new Promise<void>((go) => waiting.push({ call, go }));
  const { files } = fs;
  const stop =
    <A extends string[], R>(call: string, real: (...args: A) => Promise<R>) =>
    async (...args: A): Promise<R> => {
      await turn(`${call} ${args.join(" ")}`);
      try {
        return await real(...args);
      } finally {
        await turn(`answer to ${call} ${args.join(" ")}`);
      }
    };
  const { list, exists, readText, readBytes, importFrom, rename, remove } = fs;
  Object.assign(fs, {
    list: stop("list", list),
    exists: stop("exists", exists),
    readText: stop("readText", readText),
    readBytes: stop("readBytes", readBytes),
    importFrom: stop("importFrom", importFrom),
    rename: stop("rename", rename),
    remove: stop("remove", remove),
    async createText(name: string, text: string) {
      await turn(`write ${name}.tmp`);
      files.set(`${name}.tmp`, new TextEncoder().encode(text));
      await stop("rename", rename)(`${name}.tmp`, name);
    },
  });
  return {
    trace,
    /** Runs `work` to its end; `after` hears of every call that went on, by its number. */
    async run(work: Promise<unknown>, after: (n: number) => void): Promise<void> {
      let over = false;
      const end = work.finally(() => {
        over = true;
      });
      end.catch(() => undefined);
      for (let n = 1; ; n++) {
        await new Promise((resolve) => setImmediate(resolve));
        if (over && waiting.length === 0) break;
        const [next] = waiting.splice(Math.floor(random() * waiting.length), 1);
        if (!next) throw new Error("nothing is under way and the work does not end");
        trace.push(next.call);
        next.go();
        await new Promise((resolve) => setImmediate(resolve));
        after(n);
      }
      await end;
    },
  };
}

/** What would be saved if the app were killed now; throws when a pointer names a zip that is not there or not whole. */
function savedNow(files: Map<string, Uint8Array>): Name | null {
  const pointers = [...files.keys()].filter((n) => /^current-\d+\.json$/.test(n)).sort();
  const names = pointers.map((pointer) => {
    const { sha256 } = JSON.parse(new TextDecoder().decode(files.get(pointer))) as {
      sha256: string;
    };
    const zip = files.get(`${sha256}.zip`);
    if (!zip) throw new Error(`${pointer} has no zip`);
    const name = nameOf(sha256);
    if (!name || sha(zip) !== sha256) throw new Error(`${pointer} names another fog`);
    return name;
  });
  return names.at(-1) ?? null;
}

describe("a second screen that starts while an import is copied or kept", () => {
  it.each<[string, Name | null]>([
    ["another fog is saved", "a"],
    ["nothing is saved", null],
  ])("leaves the old or the new fog whole at every moment, when %s", async (_w, saved) => {
    const importing = async (random: () => number) => {
      const p = phone();
      if (saved) await save(p, saved);
      const first = screen(p);
      await start(first);
      const files = oneAtATime(p.fs, random);
      return { p, files, begin: () => pick(first).then(() => settlePage(first)) };
    };
    let calls = 0;
    const alone = await importing(() => 0);
    await alone.files.run(alone.begin(), (n) => {
      calls = n;
    });
    const ends = new Set<Name | null>();
    for (let seed = 1; seed <= 300; seed++) {
      const random = randomFrom(seed);
      const { p, files, begin } = await importing(random);
      const at = 1 + Math.floor(random() * (calls - 1));
      const second: { screen?: Promise<void> } = {};
      const come = () => {
        second.screen ??= start(screen(p));
        return second.screen;
      };
      try {
        await files.run(begin(), (n) => {
          if (n === at) void come();
          expect([saved, "b"]).toContain(savedNow(p.fs.files));
        });
        expect(second.screen).toBeDefined();
        await files.run(come(), () => {
          expect([saved, "b"]).toContain(savedNow(p.fs.files));
        });
        const end = await afterRestart(p.fs.files);
        expect([saved, "b"]).toContain(end);
        ends.add(end);
      } catch (e) {
        throw new Error(`seed ${seed}: ${String(e)}\n${files.trace.join("\n")}`, { cause: e });
      }
    }
    // Both ends were met, so the second screen came early enough to stop the import and late enough to leave it.
    expect(ends).toEqual(new Set([saved, "b"]));
  });
});

async function phoneWithHistory(): Promise<Phone & { db: Harness }> {
  const db = await createHarness();
  dbs.push(db);
  Object.assign(db.sources, sources);
  return { ...phone(createMemoryFileStore({ sources: db.sources }), db), db };
}

describe("a second screen under the save dialog of the first", () => {
  it.each([
    ["a backup", "saved", COPY.backupSaved("chosen name")],
    ["a backup", "cancelled", undefined],
    ["a backup", "not copied", COPY.backupFailed],
    ["an export", "saved", COPY.fogExportSaved("chosen name")],
    ["an export", "cancelled", undefined],
    ["an export", "not copied", COPY.fogExportFailed],
  ] as const)(
    "%s, %s: the late answer ends it, and no temporary file stays",
    async (what, how, told) => {
      const p = await phoneWithHistory();
      p.saveAs = saveFileAs;
      const bytesAt = (path: string) =>
        p.exports.files.get(path.replace("/cache/", "")) ?? readFileSync(path);
      const temporary = () => {
        const paths = [
          ...[...p.exports.files.keys()].map(p.exports.absolute),
          ...p.db.scratch.left().map(p.db.scratch.path),
        ];
        return new Map(paths.map((path) => [path, bytesAt(path)]));
      };
      const copies = new Map<string, Uint8Array>();
      dialog.sizeOf = (path) => bytesAt(path).length;
      dialog.copy = async (path) => {
        if (how === "not copied") throw new Error("path detail");
        copies.set(path, bytesAt(path));
        return bytesAt(path).length;
      };
      let answer = (_document: string | null) => {};
      const open = new Promise<void>((shown) => {
        dialog.answer = () => {
          shown();
          return new Promise((resolve) => {
            answer = resolve;
          });
        };
      });
      const first = screen(p);
      await start(first);
      const ended = what === "a backup" ? backup(first) : exportFog(first);
      await open;
      const before = temporary();
      expect(before.size).toBeGreaterThan(0);

      const second = screen(p);
      await start(second);
      first.end();
      expect(temporary()).toEqual(before);
      answer(how === "cancelled" ? null : "content://made-up/1");
      await ended;

      expect(temporary()).toEqual(new Map());
      // The file for the dialog is the last one made.
      expect([...copies]).toEqual(how === "saved" ? [...before].slice(-1) : []);
      expect(first.said).toEqual(told === undefined ? [] : [told]);
      expect(second.said).toEqual([]);
    },
  );
});

describe("a second screen beside a running restore", () => {
  const stage = (p: Phone, activityId: string) =>
    p.link.stage({ activityId, encoderVersion: "e", gpx: GPX });
  const stageWalk = (p: Phone) => stage(p, WALK);
  /** A phone with fog a and no walk, and a backup of another one with fog b and a walk. */
  async function restorable(): Promise<Phone & { db: Harness }> {
    const other = await phoneWithHistory();
    await save(other, "b");
    const from = screen(other);
    stage(other, WALK_IN_BACKUP);
    await from.flows.handOffNow();
    await backup(from);
    expect(from.said).toHaveLength(1);
    const p = await phoneWithHistory();
    await save(p, "a");
    copyNodeBackup(other.backupPath, p.backupPath);
    return p;
  }
  /** While the restore's copy of the fog is staged, the clean-up of another screen drops it like any unfinished import. */
  async function expectEnd(first: Screen, p: Phone, step: Step): Promise<void> {
    const dropped = step === "replace";
    expect(first.said).toEqual([dropped ? FOG_NOT_REPLACED : RESTORED]);
    expect(await afterRestart(p.fs.files)).toBe(dropped ? "a" : "b");
  }
  const walks = async (db: Harness) => (await historyIn(db).list()).map((a) => a.id).sort();
  /** Neither lost nor there twice: in the history that the restore brought, and no longer staged. */
  async function expectWalkKept(p: Phone & { db: Harness }): Promise<void> {
    await vi.waitFor(async () => expect(await p.link.pendingActivities()).toEqual([]));
    expect(await walks(p.db)).toEqual([WALK, WALK_IN_BACKUP]);
  }
  const steps: Step[] = ["passphrase", "confirm", "replace", "settings"];

  // What is seen during a restore is checked after it: a throw in its middle would only end the restore.
  it.each(
    steps.flatMap((step) => [["is made", step] as const, ["was there before", step] as const]),
  )("%s: a walk that comes at step %s waits for the end of the restore", async (when, step) => {
    const p = await restorable();
    const first = screen(p);
    await start(first);
    first.flows.start();
    const before = when === "is made" ? null : screen(p);
    let released: string[] | undefined;
    p.at[step] = async () => {
      stageWalk(p);
      const second = before ?? screen(p);
      await start(second);
      second.flows.start();
      await second.flows.handOffNow();
      released = [...p.link.released()];
    };

    await restore(first);

    expect(released).toEqual([]);
    await expectEnd(first, p, step);
    await expectWalkKept(p);
  });

  it("is storing a walk when the restore begins: it waits for the end of the restore too", async () => {
    const p = await restorable();
    const first = screen(p);
    await start(first);
    const second = screen(p);
    await start(second);
    stageWalk(p);
    let go = () => {};
    const held = new Promise<void>((resolve) => {
      go = resolve;
    });
    let looks: Promise<void> | undefined;
    await new Promise<void>((storing) => {
      p.at.store = () => {
        storing();
        return held;
      };
      looks = second.flows.handOffNow();
    });
    let seen: unknown;
    p.at.confirm = async () => {
      go();
      await looks;
      seen = { stored: await walks(p.db), released: [...p.link.released()] };
    };

    await restore(first);

    expect(seen).toEqual({ stored: [WALK], released: [] });
    await expectEnd(first, p, "confirm");
    await expectWalkKept(p);
  });

  it.each<[string, "pick" | "copy" | "passphrase"]>([
    ["goes under the file picker of its restore", "pick"],
    ["goes while its restore asks for the passphrase", "passphrase"],
    ["has gone when its restore comes to ask for the passphrase", "copy"],
  ])("takes the walks again when the first one %s", async (_when, step) => {
    const p = await restorable();
    const first = screen(p);
    await start(first);
    let go = () => {};
    const held = new Promise<void>((resolve) => {
      go = resolve;
    });
    let restored: Promise<void> | undefined;
    await new Promise<void>((reached) => {
      p.at[step] = () => {
        reached();
        return held;
      };
      // The dialog of a screen that has gone is not on the phone, so nobody answers.
      if (step === "copy") p.at.passphrase = () => new Promise(() => {});
      restored = restore(first);
    });
    const second = screen(p);
    await start(second);
    second.flows.start();
    stageWalk(p);
    await second.flows.handOffNow();
    expect(p.link.released()).toEqual([]);

    first.end();
    if (step === "copy") go();

    await vi.waitFor(() => expect(p.link.released()).toEqual([WALK]));
    await restored;
    // An answer that comes late.
    go();
    await new Promise((resolve) => setImmediate(resolve));
    expect(p.db.scratch.left()).toEqual([]);
    expect(await walks(p.db)).toEqual([WALK]);
    expect([first.said, second.said]).toEqual([[], []]);
    expect(await afterRestart(p.fs.files)).toBe("a");
  });

  /** The walks that the page of a screen was told of last, and each count of walks that cannot be read. */
  const told = ({ sent }: Screen) => ({
    walks: sent
      .flatMap((m) => (m.type === "activities" ? [m.items.map((a) => a.id).sort()] : []))
      .at(-1),
    unreadable: sent.flatMap((m) => (m.type === "unreadableActivities" ? [m.count] : [])),
  });

  it.each([
    ["is there after it too", { goes: false, comes: [WALK] }],
    ["is there after it too, and no walk came", { goes: false, comes: [] }],
    ["has gone before its end", { goes: true, comes: [WALK] }],
  ])("tells of the restored walks and of the count when the first one %s", async (_when, how) => {
    const { goes, comes } = how;
    const p = await restorable();
    const first = screen(p);
    await start(first);
    first.flows.start();
    const second: { screen?: Screen; told?: ReturnType<typeof told> } = {};
    p.at.replace = async () => {
      p.link.stageUnreadable("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
      for (const walk of comes) stage(p, walk);
      const s = screen(p);
      await start(s);
      s.flows.start();
      await s.flows.handOffNow();
      Object.assign(second, { screen: s, told: told(s) });
      if (goes) first.end();
    };

    await restore(first);

    // With no walk to hold back the count is whole at once.
    expect(second.told).toEqual({ walks: [], unreadable: comes.length > 0 ? [] : [1] });
    await vi.waitFor(() =>
      expect(told(second.screen as Screen)).toEqual({
        walks: [...comes, WALK_IN_BACKUP],
        unreadable: [1],
      }),
    );
    expect(await walks(p.db)).toEqual([...comes, WALK_IN_BACKUP]);
    expect(await p.link.pendingActivities()).toEqual([]);
    if (goes) expect(p.link.released()).toEqual(comes);
  });

  it("is not there when the screen of the restore goes: the walk is taken all the same", async () => {
    const p = await restorable();
    const first = screen(p);
    await start(first);
    first.flows.start();
    p.at.replace = async () => {
      stageWalk(p);
      first.end();
    };

    await restore(first);
    await expectWalkKept(p);
  });

  it("begins a restore of its own: the walk waits for the end of both", async () => {
    const p = await restorable();
    const first = screen(p);
    const second = screen(p);
    for (const s of [first, second]) {
      await start(s);
      s.flows.start();
    }
    /** Resolves with what lets the restore go on that comes to `step`. */
    const stopAt = (step: Step) =>
      new Promise<() => void>((reached) => {
        p.at[step] = () => new Promise<void>((go) => reached(go));
      });
    const atSettings = stopAt("settings");
    const firstRestore = restore(first);
    const endFirst = await atSettings;
    const asks = stopAt("confirm");
    const secondRestore = restore(second);
    const goOn = await asks;
    p.at = {};
    stageWalk(p);

    endFirst();
    await firstRestore;
    await first.flows.handOffNow();
    await second.flows.handOffNow();
    const early = [...p.link.released()];
    goOn();
    await secondRestore;

    expect(early).toEqual([]);
    expect([first.said, second.said]).toEqual([[RESTORED], [RESTORED]]);
    await expectWalkKept(p);
  });

  it.each(steps)("leaves the files of a restore that is at step %s", async (step) => {
    const p = await restorable();
    const first = screen(p);
    await start(first);
    const files = { before: [] as string[], after: [] as string[] };
    p.at[step] = async () => {
      files.before = p.db.scratch.left();
      await start(screen(p));
      files.after = p.db.scratch.left();
    };

    await restore(first);

    expect(files.before).not.toEqual([]);
    expect(files.after).toEqual(files.before);
    await expectEnd(first, p, step);
  });
});

it("starts when a clean-up fails, does the others, and logs no more than the class", async () => {
  const p = phone();
  await save(p, "a");
  const done: string[] = [];
  const first = screen(p, [
    () => {
      throw new TypeError("path detail");
    },
    async () => {
      throw new RangeError("path detail");
    },
    () => done.push("the last"),
  ]);
  await start(first);
  expect(done).toEqual(["the last"]);
  expect(first.sent.some((m) => m.type === "chunk")).toBe(true);
  expect(warn.mock.calls).toEqual([
    ["crossfog: shell could not clear a temporary folder", "TypeError"],
    ["crossfog: shell could not clear a temporary folder", "RangeError"],
  ]);
});
