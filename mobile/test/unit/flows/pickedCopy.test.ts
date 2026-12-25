import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join, posix } from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { WebToNative } from "../../../src/bridge/protocol.js";
import { COPY } from "../../../src/copy.js";
import type { SourceFile } from "../../../src/fog/store.js";

// The real picker, import flow, fog store and release over one made-up disk: what is left on it is what counts.
const phone = vi.hoisted(() => ({
  app: "/data/user/0/codes.madera.crossfog",
  disk: new Map<string, string>(),
  /** The document the picker gives next, by its name; null is a picker that was closed. */
  picks: null as string | null,
  copyFails: false,
  deleteFails: false,
}));
const { app, disk } = phone;
const FOG = `${app}/files/fog`;
const PICKED = `${app}/cache/DocumentPicker/0b1c5a52-6b1e-4c0e-9a57-2f1f0f5f8f11.zip`;

vi.mock("expo-document-picker", () => ({
  getDocumentAsync: async () => {
    if (phone.picks === null) return { canceled: true };
    disk.set(PICKED, `bytes of ${phone.picks}`);
    return { canceled: false, assets: [{ uri: `file://${PICKED}`, name: phone.picks }] };
  },
}));
vi.mock("expo-sharing", () => ({}));
vi.mock("expo-file-system", () => {
  type Part = string | { uri: string };
  // As Expo does it: the first part is parsed as a URL, the others are names joined to its path.
  const resolved = (parts: Part[]) => {
    const [first = "", ...rest] = parts.map((p) => (typeof p === "string" ? p : p.uri));
    const url = new URL(first);
    url.pathname = posix.join(url.pathname, ...rest.map(encodeURIComponent));
    return url;
  };
  class Entry {
    uri: string;
    constructor(...parts: Part[]) {
      this.uri = resolved(parts).toString();
    }
    get path() {
      return decodeURIComponent(new URL(this.uri).pathname);
    }
  }
  class File extends Entry {
    get exists() {
      return disk.has(this.path);
    }
    delete() {
      if (!this.exists) throw new Error(`${this.path} does not exist`);
      if (phone.deleteFails && this.path.startsWith(`${app}/cache/`))
        throw new TypeError(`cannot delete ${this.path}`);
      disk.delete(this.path);
    }
    async copy(to: File) {
      const content = disk.get(this.path);
      if (content === undefined || phone.copyFails) throw new Error(`cannot read ${this.path}`);
      disk.set(to.path, content);
    }
    async move(to: File) {
      await this.copy(to);
      disk.delete(this.path);
      this.uri = to.uri;
    }
    async write(content: string) {
      disk.set(this.path, content);
    }
    async text() {
      return disk.get(this.path) ?? "";
    }
    async bytes() {
      return new TextEncoder().encode(disk.get(this.path));
    }
  }
  class Directory extends Entry {
    readonly exists = true;
    list() {
      const inside = [...disk.keys()].filter((k) => posix.dirname(k) === this.path);
      return inside.map((path) => new File(`file://${path}`));
    }
  }
  const at = (dir: string) => ({ uri: `file://${app}/${dir}/` });
  return { File, Directory, Paths: { cache: at("cache"), document: at("files") } };
});

const { Directory, Paths } = await import("expo-file-system");
const { createImportFlow } = await import("../../../src/flows/importFlow.js");
const { createFogStore } = await import("../../../src/fog/store.js");
const { fileFromSystemPath, filesFromShareIntent } = await import(
  "../../../src/import/incoming.js"
);
const { pickBackupFile } = await import("../../../src/import/pick.js");
const { createExpoFileStore } = await import("../../../src/platform/expoFileStore.js");
const { makeReleaseSource } = await import("../../../src/platform/nativeHandlers.js");

let warn: ReturnType<typeof vi.spyOn>;
beforeEach(() => {
  disk.clear();
  phone.picks = "fog.zip";
  phone.copyFails = false;
  phone.deleteFails = false;
  warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
});
afterEach(() => vi.restoreAllMocks());

const OK = { v: 1, type: "loaded", fingerprint: "", ok: true, tiles: 1 } as const;
const BAD = { v: 1, type: "loaded", fingerprint: "", ok: false, reason: "unzip" } as const;
type Verdict = Extract<WebToNative, { type: "loaded" }>;

function start(os = "android") {
  const said: string[] = [];
  const busy: boolean[] = [];
  const answers: ((yes: boolean) => void)[] = [];
  const reload = { fails: false };
  const sha256Hex = async (b: Uint8Array) => createHash("sha256").update(b).digest("hex");
  const store = createFogStore(createExpoFileStore(new Directory(Paths.document, "fog")), {
    sha256Hex,
    now: () => 0,
  });
  const flow = createImportFlow({
    store,
    pickFile: pickBackupFile,
    confirmReplace: () => new Promise((r) => answers.push(r)),
    notify: (t) => said.push(t),
    queueNotice: (t) => said.push(t),
    releaseSource: makeReleaseSource(os),
    setBusy: (on) => busy.push(on),
    remount: async () => {
      if (reload.fails) throw new Error("no page");
    },
  });
  /** The name of the fog that is saved now. */
  const saved = async () => (await store.current())?.name ?? null;
  /** Answers the replace question that is open, or is asked next. */
  const answer = async (yes: boolean) => {
    await vi.waitFor(() => expect(answers.length).toBeGreaterThan(0));
    answers.shift()?.(yes);
  };
  return { flow, said, busy, answers, reload, saved, answer };
}

/** Puts a file at the address and hands it over as a share. */
function shared(uri: string, name: string): SourceFile {
  disk.set(decodeURIComponent(new URL(uri).pathname), `bytes of ${name}`);
  const [file] = filesFromShareIntent([{ path: uri, fileName: name }]);
  if (!file) throw new Error("no file");
  return file;
}

const outsideFog = () => [...disk.keys()].filter((k) => !k.startsWith(`${FOG}/`)).sort();

describe("the copy of a picked backup is gone", () => {
  it("after an import that worked", async () => {
    const t = start();
    await t.flow.pick();
    await t.flow.loaded(OK);
    expect(await t.saved()).toBe("fog.zip");
    expect(outsideFog()).toEqual([]);
  });

  it("after an import that could not begin", async () => {
    const t = start();
    phone.copyFails = true;
    await t.flow.pick();
    expect(t.said).toEqual([COPY.importFailed]);
    expect(outsideFog()).toEqual([]);
  });

  it("after an import that could not be shown", async () => {
    const t = start();
    t.reload.fails = true;
    await t.flow.pick();
    expect(t.said).toEqual([COPY.importFailed]);
    expect(outsideFog()).toEqual([]);
  });

  it("after an import that the page found wanting", async () => {
    const t = start();
    await t.flow.pick();
    await t.flow.loaded(BAD);
    expect(t.said).toEqual([COPY.notABackup]);
    expect(await t.saved()).toBeNull();
    expect(outsideFog()).toEqual([]);
  });

  it("after an import whose page died", async () => {
    const t = start();
    await t.flow.pick();
    await t.flow.processGone(false);
    expect(t.said).toEqual([COPY.importFailed]);
    expect(outsideFog()).toEqual([]);
  });

  it("after a file that is not a zip was refused", async () => {
    const t = start();
    phone.picks = "fog.gpx";
    await t.flow.pick();
    expect(t.said).toEqual([COPY.zipOnly]);
    expect(t.busy).toEqual([false]);
    expect(outsideFog()).toEqual([]);
  });

  it("after a newer import took its place, whose shared file stays", async () => {
    const t = start();
    await t.flow.pick();
    const newer = shared(`file://${app}/cache/newer.zip`, "newer.zip");
    await t.flow.incoming(newer);
    const ended = t.flow.loaded(OK);
    await t.answer(true);
    await ended;
    await t.flow.loaded(OK);
    expect(await t.saved()).toBe("newer.zip");
    expect(outsideFog()).toEqual([`${app}/cache/newer.zip`]);
  });
});

describe("a file that was shared or opened stays", () => {
  const ends: [string, (t: ReturnType<typeof start>, file: SourceFile) => Promise<void>][] = [
    [
      "an import that worked",
      async (t, file) => {
        await t.flow.incoming(file);
        await t.flow.loaded(OK);
        expect(await t.saved()).toBe(file.name);
      },
    ],
    [
      "an import that could not begin",
      async (t, file) => {
        phone.copyFails = true;
        await t.flow.incoming(file);
        expect(t.said).toEqual([COPY.importFailed]);
      },
    ],
    [
      "an import that the page found wanting",
      async (t, file) => {
        await t.flow.incoming(file);
        await t.flow.loaded(BAD);
        expect(t.said).toEqual([COPY.notABackup]);
      },
    ],
    [
      "a file that is not a zip was refused",
      async (t, file) => {
        await t.flow.incoming({ ...file, name: "fog.gpx" });
        expect(t.said).toEqual([COPY.zipOnly]);
      },
    ],
    ["it was turned away", (t, file) => t.flow.refuse(file)],
    [
      "the page died while it waited for its turn",
      async (t, file) => {
        await t.flow.pick();
        // the pick's own copy is gone by now, so what is left is the shared file
        disk.set(decodeURIComponent(new URL(file.uri).pathname), "bytes");
        await t.flow.incoming(file);
        await t.flow.processGone(false);
      },
    ],
    [
      "the replace question was answered with no",
      async (t, file) => {
        await t.flow.incoming(shared(`file://${app}/cache/first.zip`, "first.zip"));
        await t.flow.loaded(OK);
        disk.delete(`${app}/cache/first.zip`);
        const asked = t.flow.incoming(file);
        await t.answer(false);
        await asked;
        expect(await t.saved()).toBe("first.zip");
      },
    ],
  ];
  const addresses = [
    `${app}/cache/fog.zip`,
    `${app}/cache/DocumentPicker/fog.zip`,
    `${app}/files/fog.zip`,
    "/storage/emulated/0/Download/fog.zip",
  ];

  it.each(ends.flatMap(([after, run]) => addresses.map((at) => [after, at, run] as const)))(
    "after %s (%s)",
    async (_, at, run) => {
      const t = start();
      await run(t, shared(`file://${at}`, "fog.zip"));
      expect(outsideFog()).toEqual([at]);
    },
  );

  it("after it was opened from another app", async () => {
    const at = `${app}/cache/fog.zip`;
    disk.set(at, "bytes of fog.zip");
    const file = fileFromSystemPath(`file://${at}`);
    if (!file) throw new Error("no file");
    const t = start();
    await t.flow.incoming(file);
    await t.flow.loaded(OK);
    expect(await t.saved()).toBe("fog.zip");
    expect(outsideFog()).toEqual([at]);
  });
});

// The last one that holds the address decides when, and the picker's copy whether.
describe("a pick and a share of one address", () => {
  const share = () => shared(`file://${PICKED}`, "shared.zip");

  it("keep the copy for the share that waits, and it is gone after that one", async () => {
    const t = start();
    await t.flow.pick();
    await t.flow.loaded(OK);
    // the question is open while the pick runs from its start to its end
    const sharing = t.flow.incoming(share());
    await vi.waitFor(() => expect(t.answers).toHaveLength(1));
    await t.flow.pick();
    expect(outsideFog()).toEqual([PICKED]);
    await t.answer(false);
    await sharing;
    expect(outsideFog()).toEqual([]);
  });

  it("keep the copy for a share when the picked file was refused, and it is gone after that one", async () => {
    const t = start();
    await t.flow.pick();
    await t.flow.loaded(OK);
    const sharing = t.flow.incoming(share());
    await vi.waitFor(() => expect(t.answers).toHaveLength(1));
    phone.picks = "fog.gpx";
    await t.flow.pick();
    expect(t.said).toEqual([COPY.zipOnly]);
    expect(outsideFog()).toEqual([PICKED]);
    await t.answer(false);
    await sharing;
    expect(outsideFog()).toEqual([]);
  });

  it("keep the copy for the pick when the share is done first, and it is gone after the pick", async () => {
    const t = start();
    await t.flow.pick();
    await t.flow.loaded(OK);
    const sharing = t.flow.incoming(share());
    await vi.waitFor(() => expect(t.answers).toHaveLength(1));
    const picking = t.flow.pick();
    await t.answer(false);
    await sharing;
    await picking;
    await t.flow.loaded(OK);
    expect(await t.saved()).toBe("fog.zip");
    expect(outsideFog()).toEqual([]);
  });
});

describe("a copy that cannot be deleted", () => {
  const ends: [string, string, Verdict | null, string[], string | null][] = [
    ["an import that worked", "fog.zip", OK, [], "fog.zip"],
    ["an import that the page found wanting", "fog.zip", BAD, [COPY.notABackup], null],
    ["a file that is not a zip", "fog.gpx", null, [COPY.zipOnly], null],
  ];
  it.each(ends)("changes nothing about %s, and only its class is logged", async (...row) => {
    const [, name, verdict, said, saved] = row;
    const t = start();
    phone.picks = name;
    phone.deleteFails = true;
    await t.flow.pick();
    if (verdict) await t.flow.loaded(verdict);
    expect(outsideFog()).toEqual([PICKED]);
    expect(t.said).toEqual(said);
    expect(await t.saved()).toBe(saved);
    expect(t.flow.active()).toBe(false);
    expect(t.busy.at(-1)).toBe(false);
    expect(warn.mock.calls).toEqual([
      ["crossfog: import could not release a source file", "TypeError"],
    ]);
  });
});

it("the file that goes is the one whose name was checked", async () => {
  // a URL loses a space at its end, a name does not
  disk.set(PICKED, "a");
  disk.set(`${PICKED} `, "b");
  await makeReleaseSource("android")({
    uri: `file://${PICKED} `,
    name: "fog.zip",
    ownCopy: true,
  });
  expect(outsideFog()).toEqual([PICKED]);
});

// Should an update move the folder, every picked copy would stay in the cache and nothing would say so.
it("the installed picker puts its copies where the release looks for them", () => {
  const picker = dirname(
    createRequire(import.meta.url).resolve("expo-document-picker/package.json"),
  );
  const module = "android/src/main/java/expo/modules/documentpicker/DocumentPickerModule.kt";
  expect(readFileSync(join(picker, module), "utf8")).toMatch(
    /generateOutputPath\(\s*context\.cacheDir,\s*"DocumentPicker",/,
  );
});

describe("the Inbox", () => {
  const at = `${app}/files/Inbox/My Fog.zip`;
  async function open(os: string) {
    const t = start(os);
    await t.flow.incoming(shared(`file://${app}/files/Inbox/My%20Fog.zip`, "My Fog.zip"));
    await t.flow.loaded(OK);
    expect(await t.saved()).toBe("My Fog.zip");
  }

  it("is emptied by an import on iOS", async () => {
    await open("ios");
    expect(outsideFog()).toEqual([]);
  });

  it("is a folder like any other on Android", async () => {
    await open("android");
    expect(outsideFog()).toEqual([at]);
  });
});
