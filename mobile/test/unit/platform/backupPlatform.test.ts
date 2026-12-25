import { beforeEach, expect, it, vi } from "vitest";

const disk = new Set<string>();
const folders = new Set<string>();
let createFails = false;
let deleteFails = false;
let missed = 0;
let missedByDelete = 0;
vi.mock("expo-document-picker", () => ({}));
vi.mock("../../../src/platform/expoSqliteDriver.js", () => ({}));
vi.mock("../../../src/platform/platformModule.js", () => ({}));
vi.mock("expo-file-system", () => ({
  Paths: { document: "doc", cache: "cache" },
  // `create` looks too, and throws for a folder that is there unless it is told that this is fine.
  Directory: class {
    readonly uri: string;
    constructor(...parts: string[]) {
      this.uri = `file:///${parts.join("/")}`;
    }
    get exists() {
      return missed-- <= 0 && folders.has(this.uri);
    }
    create({ idempotent = false }) {
      if (createFails) throw new Error("could not be created");
      if (folders.has(this.uri) && !idempotent) throw new Error("it already exists");
      folders.add(this.uri);
    }
    delete() {
      if (deleteFails) throw new Error("not deleted");
      folders.delete(this.uri);
    }
  },
  // As Expo's on Android: `delete` throws for a file that its own look does not find, and `rename` refuses a target that
  // is there.
  File: class {
    readonly name: string;
    readonly uri: string;
    constructor(...parts: (string | { uri: string })[]) {
      this.name = String(parts.at(-1));
      this.uri = parts.map((part) => (typeof part === "string" ? part : part.uri)).join("/");
    }
    get exists() {
      return missed-- <= 0 && disk.has(this.name);
    }
    delete() {
      if (missedByDelete-- > 0 || deleteFails || !disk.delete(this.name)) {
        throw new Error("not deleted");
      }
    }
    rename(to: string) {
      if (disk.has(to)) throw new Error("already exists");
      if (!disk.delete(this.name)) throw new Error("no such file");
      disk.add(to);
    }
  },
}));

const { createDatabaseFiles, createScratch } = await import(
  "../../../src/platform/backupPlatform.js"
);
const files = createDatabaseFiles();

beforeEach(() => {
  disk.clear();
  folders.clear();
  createFails = false;
  deleteFails = false;
  missed = 0;
  missedByDelete = 0;
});

it("removes a file, has nothing to do for one that is not there, and throws when it stays", () => {
  disk.add("a.db");
  files.remove("a.db");
  files.remove("a.db");
  expect([...disk]).toEqual([]);

  disk.add("a.db");
  deleteFails = true;
  expect(() => files.remove("a.db")).toThrow("not deleted");
  missed = 1;
  expect(() => files.remove("a.db"), "after one look that misses it").toThrow("not deleted");
});

it("removes a file that the delete's own look missed", () => {
  disk.add("a.db");
  missedByDelete = 1;
  files.remove("a.db");
  expect([...disk]).toEqual([]);
});

it("moves a file by a rename, which never copies, and refuses a target that is there", () => {
  disk.add("a.db");
  files.move("a.db", "b.db");
  expect([...disk]).toEqual(["b.db"]);

  disk.add("a.db");
  expect(() => files.move("a.db", "b.db")).toThrow("already exists");
  expect([...disk].sort()).toEqual(["a.db", "b.db"]);
});

it("makes the folder of the temporary files for the file that needs it, so one that cannot be made stops no start", () => {
  createFails = true;
  const scratch = createScratch();
  scratch.clear();
  expect(() => scratch.path("a.db")).toThrow("could not be created");

  createFails = false;
  expect(scratch.path("a.db")).toBe("/cache/backup/a.db");
  expect([...folders]).toEqual(["file:///cache/backup"]);
  missed = 1;
  expect(scratch.path("a.db"), "after a look that misses the folder").toBe("/cache/backup/a.db");
  scratch.clear();
  expect([...folders]).toEqual([]);
  expect(scratch.path("b.db")).toBe("/cache/backup/b.db");
  expect([...folders]).toEqual(["file:///cache/backup"]);
});
