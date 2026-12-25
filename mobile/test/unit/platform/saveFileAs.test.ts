import { beforeEach, describe, expect, it, vi } from "vitest";

const sizes = new Map<string, number>();
let created = 0;
let written: number;
let copyFails: Error | undefined;
let named = 0;

vi.mock("expo-file-system", () => ({
  Paths: { cache: "cache", document: "doc" },
  Directory: class {},
  File: class {
    readonly uri: string;
    constructor(uri: string) {
      this.uri = uri;
    }
    get size() {
      return sizes.get(this.uri) ?? 0;
    }
  },
}));
let pickedSize: unknown;
vi.mock("expo-document-picker", () => ({
  getDocumentAsync: async () => ({
    canceled: false,
    assets: [{ uri: "content://downloads/b.db", name: "b.db", size: pickedSize }],
  }),
}));
vi.mock("../../../src/platform/platformModule.js", () => ({
  createDocument: async () => {
    created++;
    return "content://docs/b.db";
  },
  copyToUri: async () => {
    if (copyFails) throw copyFails;
    return written;
  },
  displayNameOf: async () => {
    named++;
    return "b.db";
  },
}));

const { pickRestoreFile, saveFileAs } = await import("../../../src/platform/backupPlatform.js");

beforeEach(() => {
  created = 0;
  named = 0;
  copyFails = undefined;
  sizes.clear();
  sizes.set("file:///cache/backup/b.db", 8192);
});

describe("saveFileAs", () => {
  it("names the saved document when every byte was written", async () => {
    written = 8192;
    await expect(saveFileAs("/cache/backup/b.db", "b.db", "x")).resolves.toEqual({ name: "b.db" });
  });

  it("fails with the native copy's own error, without asking for the name", async () => {
    copyFails = new Error("cannot open the document");
    await expect(saveFileAs("/cache/backup/b.db", "b.db", "x")).rejects.toBe(copyFails);
    expect(named).toBe(0);
  });

  it("fails when the document got fewer bytes than the file holds", async () => {
    written = 4096;
    await expect(saveFileAs("/cache/backup/b.db", "b.db", "x")).rejects.toThrow(
      "the saved copy is incomplete",
    );
  });

  it("fails when the document got more bytes than the file holds", async () => {
    written = 16384;
    await expect(saveFileAs("/cache/backup/b.db", "b.db", "x")).rejects.toThrow(
      "the saved copy is incomplete",
    );
  });

  it("fails when the file's own size cannot be read, even if the counts agree", async () => {
    sizes.clear();
    written = 0;
    await expect(saveFileAs("/cache/backup/b.db", "b.db", "x")).rejects.toThrow(
      "the saved copy is incomplete",
    );
  });

  it("does not open the picker for a file whose size cannot be read", async () => {
    sizes.clear();
    await expect(saveFileAs("/cache/backup/b.db", "b.db", "x")).rejects.toThrow(
      "the saved copy is incomplete",
    );
    expect(created).toBe(0);
  });
});

describe("pickRestoreFile", () => {
  it("passes on a size the provider reports", async () => {
    pickedSize = 8192;
    expect(await pickRestoreFile()).toEqual({
      uri: "content://downloads/b.db",
      name: "b.db",
      size: 8192,
    });
  });

  it.each([undefined, -1, Number.NaN, Number.POSITIVE_INFINITY, "8192"])(
    "leaves out a size that is no byte count (%s)",
    async (size) => {
      pickedSize = size;
      expect(await pickRestoreFile()).toEqual({ uri: "content://downloads/b.db", name: "b.db" });
    },
  );
});
