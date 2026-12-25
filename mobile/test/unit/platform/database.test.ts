import { afterEach, beforeEach, describe, expect, it, type MockInstance, vi } from "vitest";
import { LIVE_DB, REPLACED_DB } from "../../../src/backup/replace.js";
import type { RestoreNotice } from "../../../src/backup/restoredMark.js";
import type { AttachedBackup, NotADatabaseError, SqlDriver } from "../../../src/db/driver.js";
import { checkedKeyHex } from "../../../src/db/keyHex.js";

// File contents by name in the SQLite directory; a move carries the contents, so a test can tell
// which file was opened.
const disk = new Map<string, string>();
/** The number in the header of a file, and the files with no walk and no route in them, by their contents. */
const header = new Map<string, number>();
const empty = new Set<string>();
const onlyRoutes = new Set<string>();
/** Files with a damaged page in their tables, in the indexes of the ids, and in both. */
const badTables = new Set<string>();
const badIndexes = new Set<string>();
const unreadable = new Set<string>();
/** Files whose close fails. */
const stayOpen = new Set<string>();
/** Looks that find nothing although the file is there; each answers once. */
const missed: string[] = [];
let moveFails: (from: string) => boolean;
let removeFails: boolean;
let markStays: boolean;
/** So many writes of a mark fail, and the ones after them do not. */
let markFails: number;
const opened: string[] = [];
/** The names that were opened on a connection that was there already, as Expo hands one out. */
const shared: string[] = [];
let openFile: (contents: string) => Promise<SqlDriver>;
let readKey: () => Promise<string>;
let readPresence: () => Promise<string>;
let readState: () => Promise<string>;
let replaceKey: () => Promise<void>;

vi.mock("expo-file-system", () => ({
  Paths: { document: "doc" },
  File: class {
    readonly name: string;
    constructor(...parts: string[]) {
      this.name = parts.at(-1) ?? "";
    }
    get exists() {
      return disk.has(this.name);
    }
  },
}));
vi.mock("../../../src/platform/backupPlatform.js", () => ({
  createDatabaseFiles: () => ({
    pathOf: (name: string) => name,
    exists(name: string) {
      const at = missed.indexOf(name);
      if (at >= 0) missed.splice(at, 1);
      return at < 0 && disk.has(name);
    },
    remove(name: string) {
      if (removeFails && disk.has(name)) throw new Error("cannot delete");
      disk.delete(name);
    },
    // As Expo's `File.rename` does.
    move(from: string, to: string) {
      const file = disk.get(from);
      if (disk.has(to)) throw new Error("the destination already exists");
      if (file === undefined || moveFails(from)) throw new Error("not moved");
      events.push(`move ${from}`);
      disk.set(to, file);
      disk.delete(from);
    },
  }),
}));
// Hoisted so the factory, rerun by each vi.resetModules, hands out the spy the test checks.
const { resetKeys, KeyUnavailableError } = vi.hoisted(() => ({
  resetKeys: vi.fn(async () => {}),
  KeyUnavailableError: class KeyUnavailableError extends Error {},
}));
vi.mock("../../../src/platform/platformModule.js", () => ({
  KeyLostError: class extends Error {},
  KeyUnavailableError,
  keyPresence: () => readPresence(),
  keyState: () => readState(),
  replaceLostDatabaseKey: () => replaceKey(),
  getDatabaseKeyHex: () => readKey(),
  databaseFileIsShort: async (name: string) => {
    shortAsked.push(name);
    return shortAnswer;
  },
  resetKeys,
}));
vi.mock("expo-crypto", () => ({ getRandomBytes: () => new Uint8Array(32) }));
let checkFile: (contents: string) => Promise<"intact" | "damaged">;
const checked: string[] = [];
const checkedKeys: string[] = [];
const shortAsked: string[] = [];
const events: string[] = [];
const shortAnswers: Array<boolean | null | undefined> = [];
let shortAnswer: boolean | null = null;
vi.mock("../../../src/platform/expoSqliteDriver.js", () => ({
  checkFileIntegrity: async ({
    name,
    keyHex,
    isShort,
  }: {
    name: string;
    keyHex: string;
    isShort?: () => Promise<boolean | null>;
  }) => {
    const contents = disk.get(name) ?? "";
    checked.push(contents);
    checkedKeys.push(keyHex);
    shortAnswers.push(await isShort?.());
    return checkFile(contents);
  },
  createExpoSqliteDriver: async ({
    name,
    newConnection,
  }: {
    name: string;
    newConnection?: true;
  }) => {
    if (!newConnection) shared.push(name);
    // SQLite makes the file it does not find.
    if (!disk.has(name)) {
      disk.set(name, "made");
      empty.add("made");
    }
    const contents = disk.get(name) ?? "";
    opened.push(contents);
    return Object.assign(await openFile(contents), { contents });
  },
}));
let migrateFile: (contents: string) => Promise<number>;
vi.mock("../../../src/db/schema.js", async (importOriginal) => ({
  ...(await importOriginal<typeof import("../../../src/db/schema.js")>()),
  migrate: (db: SqlDriver & { contents: string }) => migrateFile(db.contents),
}));

// As `restoredMark.ts` writes them; spelled out, since a file on a phone keeps the number over an update of the app.
const RESTORED = 0x43665263;
const OLDER_IS_BACK = 0x43665264;
const DAMAGED_KEPT = 0x43665265;
const STANDS_IN = 0x43665266;
const DAMAGED_SEEN = 0x43665267;
// SQLCipher gives a connection up for good at the first damaged page that it reads; a transaction has one of its own.
const driver = (): SqlDriver & { contents: string; givenUp: boolean } => ({
  contents: "",
  givenUp: false,
  async exec(sql) {
    const number = /^PRAGMA application_id = (\d+)$/.exec(sql)?.[1];
    if (number === undefined) return;
    if (markStays || markFails-- > 0) throw new RangeError("disk full at /data/x");
    header.set(this.contents, Number(number));
  },
  exportTo: vi.fn(),
  run: vi.fn(),
  async all<T>(sql: string) {
    if (this.givenUp) throw new Error("Error code 1: SQL logic error");
    if (/application_id/.test(sql)) {
      return [{ application_id: header.get(this.contents) ?? 0 }] as T[];
    }
    const damaged = /NOT INDEXED/.test(sql) ? badTables : badIndexes;
    this.givenUp = unreadable.has(this.contents) || damaged.has(this.contents);
    if (this.givenUp) throw new Error("Error code 1: SQL logic error");
    const nothing = /activities/.test(sql) && onlyRoutes.has(this.contents);
    return (nothing || empty.has(this.contents) ? [] : [{}]) as T[];
  },
  async transaction(fn) {
    const itsOwn = { ...this, givenUp: false };
    return fn(itsOwn);
  },
  close: vi.fn(async function (this: { contents: string }) {
    events.push(`close ${this.contents}`);
    if (stayOpen.has(this.contents)) throw new RangeError("database is locked: /data/x");
  }),
});
// Built from the module graph the code under test loaded, so its `instanceof` holds.
let NotADb: typeof NotADatabaseError;
let NewerSchemaError: typeof import("../../../src/db/schema.js").NewerSchemaError;
const wrongKey = () => new NotADb("file is not a database");

async function createDatabase() {
  // The module keeps the open per process; each test starts from freshly imported modules, as a new
  // process would.
  vi.resetModules();
  ({ NotADatabaseError: NotADb } = await import("../../../src/db/driver.js"));
  ({ NewerSchemaError } = await import("../../../src/db/schema.js"));
  return (await import("../../../src/platform/database.js")).createDatabase();
}

// A later open in the same process after a failed one: unlike createDatabase it keeps the module state.
async function openAgain() {
  return (await import("../../../src/platform/database.js")).createDatabase();
}

beforeEach(() => {
  readKey = async () => checkedKeyHex("ab".repeat(32));
  readPresence = async () => "existing";
  readState = async () => "existing";
  replaceKey = async () => {};
  migrateFile = async () => 1;
  checkFile = async () => "intact";
  disk.clear();
  header.clear();
  empty.clear();
  onlyRoutes.clear();
  badTables.clear();
  badIndexes.clear();
  unreadable.clear();
  stayOpen.clear();
  missed.length = 0;
  moveFails = () => false;
  removeFails = false;
  markStays = false;
  markFails = 0;
  opened.length = 0;
  shared.length = 0;
  checked.length = 0;
  checkedKeys.length = 0;
  shortAnswers.length = 0;
  shortAsked.length = 0;
  events.length = 0;
  shortAnswer = null;
});

describe("createDatabase with a key that does not open the file", () => {
  it("reports key-lost rather than a failed open", async () => {
    disk.set(LIVE_DB, "live");
    openFile = async () => {
      throw wrongKey();
    };
    await expect(createDatabase()).resolves.toEqual({ kind: "keyLost" });
    expect(disk.get(LIVE_DB)).toBe("live");
  });

  it("puts a replaced copy back and opens it when the live file will not open with the key", async () => {
    disk.set(LIVE_DB, "restored");
    disk.set(REPLACED_DB, "old");
    openFile = async (contents) => {
      if (contents === "restored") throw wrongKey();
      return driver();
    };
    expect((await createDatabase()).kind).toBe("ready");
    // The copy is opened to see that it holds a history, to write into it that it is back, and as the live file.
    expect(opened).toEqual(["restored", "old", "old", "old"]);
    expect(disk.get(LIVE_DB)).toBe("old");
    // A copy that is known to hold something comes back whatever a check would say.
    expect(checked).toEqual([]);
  });

  it("reports key-lost when the put-back copy does not open either", async () => {
    disk.set(LIVE_DB, "restored");
    disk.set(REPLACED_DB, "old");
    openFile = async (contents) => {
      if (contents === "restored" || disk.get(LIVE_DB) === "old") throw wrongKey();
      return driver();
    };
    await expect(createDatabase()).resolves.toEqual({ kind: "keyLost" });
    expect(opened).toEqual(["restored", "old", "old", "old"]);
  });

  it("passes any other failure on", async () => {
    disk.set(LIVE_DB, "live");
    openFile = async () => {
      throw new Error("disk full");
    };
    await expect(createDatabase()).rejects.toThrow("disk full");
    expect(checked).toEqual([]);
  });

  it("rejects, never reporting key-lost, when the native side cannot reach the key", async () => {
    disk.set(LIVE_DB, "live");
    resetKeys.mockClear();
    const unavailable = new KeyUnavailableError();
    readKey = async () => {
      throw unavailable;
    };
    openFile = async () => driver();
    await expect(createDatabase()).rejects.toBe(unavailable);
    expect(disk.get(LIVE_DB)).toBe("live");
    expect(resetKeys).not.toHaveBeenCalled();
  });
});

describe("createDatabase after a restore that stopped before the replaced copy was dropped", () => {
  beforeEach(() => {
    disk.set(LIVE_DB, "restored");
    disk.set(REPLACED_DB, "old");
    header.set("restored", RESTORED);
    openFile = async () => driver();
  });

  it("checks a restored file that opened in full before the copy is dropped, and drops it when intact", async () => {
    expect((await createDatabase()).kind).toBe("ready");
    expect(opened).toEqual(["restored"]);
    expect(checked).toEqual(["restored"]);
    expect(disk.has(REPLACED_DB)).toBe(false);
  });

  it("has the check ask the native side whether the live file is shorter than its header", async () => {
    shortAnswer = true;
    await createDatabase();
    expect(shortAsked).toEqual([LIVE_DB]);
    expect(shortAnswers).toEqual([true]);
  });

  it("puts the copy back, closing the restored file first, when a file that opened fails the check", async () => {
    checkFile = async (contents) => (contents === "restored" ? "damaged" : "intact");
    expect((await createDatabase()).kind).toBe("ready");
    expect(events).toEqual(["close old", "close restored", "close old", `move ${REPLACED_DB}`]);
    expect(opened).toEqual(["restored", "old", "old", "old"]);
    expect(disk.get(LIVE_DB)).toBe("old");
    expect(disk.has(REPLACED_DB)).toBe(false);
  });

  const oldFileHasAnotherKey = () => {
    checkFile = async (contents) => {
      if (contents === "old") throw wrongKey();
      return "damaged";
    };
    openFile = async (contents) => {
      if (contents === "old") throw wrongKey();
      return driver();
    };
  };

  it("keeps the restored file and drops a replaced copy the current key cannot open, when the check finds the restored file damaged", async () => {
    oldFileHasAnotherKey();
    expect((await createDatabase()).kind).toBe("ready");
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.has(REPLACED_DB)).toBe(false);
  });

  it("keeps both files when the replaced copy gives no answer", async () => {
    unreadable.add("old");
    checkFile = async (contents) => {
      if (contents === "old") throw new Error("integrity_check could not read a page");
      return "damaged";
    };
    // The next start may find that the old one is sound, so nothing is said of this one yet.
    expect(await createDatabase()).not.toHaveProperty("restoreNotice");
    expect(header.get("restored")).toBe(RESTORED);
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it("keeps the restored file and drops a replaced copy the current key cannot open, when the restored file's open fails", async () => {
    oldFileHasAnotherKey();
    migrateFile = async (contents) => {
      if (contents === "restored") throw new Error("Error code 1: SQL logic error");
      return 1;
    };
    await expect(createDatabase()).rejects.toThrow("SQL logic error");
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.has(REPLACED_DB)).toBe(false);
  });

  it("keeps both files and reports key-lost when the key opens neither file", async () => {
    checkFile = async () => {
      throw wrongKey();
    };
    openFile = async () => {
      throw wrongKey();
    };
    await expect(createDatabase()).resolves.toEqual({ kind: "keyLost" });
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it("keeps both files, and opens the restored one, when the check gives no verdict", async () => {
    checkFile = async () => {
      throw new Error("integrity_check could not read a page");
    };
    expect((await createDatabase()).kind).toBe("ready");
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it("does not check a file that is no restored one when there is no copy beside it", async () => {
    disk.delete(REPLACED_DB);
    header.clear();
    expect((await createDatabase()).kind).toBe("ready");
    expect(checked).toEqual([]);
  });

  it("keeps both files when the key is out of reach, and opens the restored one next time", async () => {
    const unavailable = new KeyUnavailableError();
    readKey = async () => {
      throw unavailable;
    };
    await expect(createDatabase()).rejects.toBe(unavailable);
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");

    readKey = async () => checkedKeyHex("ab".repeat(32));
    expect((await openAgain()).kind).toBe("ready");
    expect(opened).toEqual(["restored"]);
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.has(REPLACED_DB)).toBe(false);
  });

  it("keeps both files when the Keystore fails and there is no key file to read", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    try {
      const unavailable = new KeyUnavailableError();
      const fail = async () => {
        throw unavailable;
      };
      readPresence = fail;
      readKey = fail;
      await expect(createDatabase()).rejects.toBe(unavailable);
      expect(opened).toEqual([]);
      // The check of the live file ends at the key, which is no verdict on the file.
      expect(checked).toEqual([]);
      expect(warn).toHaveBeenCalledWith("crossfog: restore integrity-check", "Error");
      expect(disk.get(LIVE_DB)).toBe("restored");
      expect(disk.get(REPLACED_DB)).toBe("old");
    } finally {
      warn.mockRestore();
    }
  });

  it("keeps both files when the open fails with a disk error", async () => {
    openFile = async () => {
      throw new Error("disk I/O error");
    };
    await expect(createDatabase()).rejects.toThrow("disk I/O error");
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it.each([
    "Error code 13: database or disk is full",
    "unable to open database file",
    "out of memory",
    "attempt to write a readonly database",
    "SQLITE_PROTOCOL",
    "database is locked",
    "an activity vanished while its GPX was deflated",
    "Cannot read properties of undefined",
  ])(
    "keeps both files when the migration fails for a reason that is no proof (%s)",
    async (message) => {
      migrateFile = async () => {
        throw new Error(message);
      };
      await expect(createDatabase()).rejects.toThrow(message);
      expect(disk.get(LIVE_DB)).toBe("restored");
      expect(disk.get(REPLACED_DB)).toBe("old");
    },
  );

  it("puts the replaced copy back when the restored file is from a newer app, without running the check", async () => {
    migrateFile = async (contents) => {
      if (contents === "restored") throw new NewerSchemaError(9);
      return 1;
    };
    // Not damaged, so the owner is not told that it is.
    expect(await createDatabase()).not.toHaveProperty("restoreNotice");
    expect(opened).toEqual(["restored", "old", "old"]);
    expect(disk.get(LIVE_DB)).toBe("old");
    expect(disk.has(REPLACED_DB)).toBe(false);
    expect(checked).toEqual([]);
  });

  it.each([
    ["the migration", "migration"],
    ["the driver's open", "open"],
  ])(
    "puts the replaced copy back when the check finds the file damaged, whatever the error from %s says",
    async (_, where) => {
      checkFile = async (contents) => (contents === "restored" ? "damaged" : "intact");
      const fail = new Error("Error code 1: SQL logic error");
      if (where === "migration") {
        migrateFile = async (contents) => {
          if (contents === "restored") throw fail;
          return 1;
        };
      } else {
        openFile = async (contents) => {
          if (contents === "restored") throw fail;
          return driver();
        };
      }
      expect(await createDatabase()).toMatchObject({ restoreNotice: "olderHistoryIsBack" });
      expect(checked).toEqual(["restored"]);
      expect(opened).toEqual(["restored", "old", "old", "old"]);
      expect(disk.get(LIVE_DB)).toBe("old");
      expect(disk.has(REPLACED_DB)).toBe(false);
    },
  );

  it.each([
    "database disk image is malformed",
    "SQLITE_CORRUPT: database corrupt",
    "Error code 11: database disk image is malformed",
    "Error code 1: SQL logic error",
  ])(
    "keeps both files when the error reads as corrupt (%s) but the check finds the file intact",
    async (message) => {
      migrateFile = async (contents) => {
        if (contents === "restored") throw new Error(message);
        return 1;
      };
      await expect(createDatabase()).rejects.toThrow(message);
      expect(checked).toEqual(["restored"]);
      expect(disk.get(LIVE_DB)).toBe("restored");
      expect(disk.get(REPLACED_DB)).toBe("old");
    },
  );

  it("keeps both files, logging the check's error class, when the check cannot run", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    try {
      checkFile = async () => {
        throw new RangeError("Error code 11: database disk image is malformed at /data/x");
      };
      migrateFile = async () => {
        throw new Error("database disk image is malformed");
      };
      await expect(createDatabase()).rejects.toThrow("malformed");
      expect(disk.get(LIVE_DB)).toBe("restored");
      expect(disk.get(REPLACED_DB)).toBe("old");
      expect(warn).toHaveBeenCalledWith("crossfog: restore integrity-check", "RangeError");
      expect(JSON.stringify(warn.mock.calls)).not.toContain("/data/x");
    } finally {
      warn.mockRestore();
    }
  });

  it("runs the check with the device key", async () => {
    unreadable.add("old");
    checkFile = async () => "damaged";
    migrateFile = async (contents) => {
      if (contents === "restored") throw new Error("anything");
      return 1;
    };
    readKey = async () => checkedKeyHex("12".repeat(32));
    await createDatabase();
    // The restored file's check, then the replaced copy's.
    expect(checkedKeys).toEqual(["12".repeat(32), "12".repeat(32)]);
  });

  it("keeps both files when the check finds no verdict because the key does not open the file", async () => {
    checkFile = async () => {
      throw new NotADb("page 1 does not verify with this key");
    };
    migrateFile = async () => {
      throw new Error("Error code 1: SQL logic error");
    };
    await expect(createDatabase()).rejects.toThrow("SQL logic error");
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it("keeps both files when the key cannot be read again for the check", async () => {
    migrateFile = async () => {
      throw new Error("database disk image is malformed");
    };
    let reads = 0;
    readKey = async () => {
      // The open reads the key first; the check asks again after the failure.
      if (++reads > 1) throw new KeyUnavailableError();
      return checkedKeyHex("ab".repeat(32));
    };
    await expect(createDatabase()).rejects.toThrow("malformed");
    expect(checked).toEqual([]);
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it("logs only the error class when it puts the replaced copy back", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    try {
      checkFile = async () => "damaged";
      migrateFile = async (contents) => {
        if (contents === "restored") throw new Error("database disk image is malformed at /data/x");
        return 1;
      };
      await createDatabase();
      expect(warn).toHaveBeenCalledWith("crossfog: restore put-back", "Error");
      expect(JSON.stringify(warn.mock.calls)).not.toContain("/data/x");
    } finally {
      warn.mockRestore();
    }
  });

  // The copy's check ending without a verdict must never read as "cannot be opened": that would put
  // back or delete on a guess, and the restored file may be the only readable history.
  const copyGivesNoAnswer = (restoredVerdict: "damaged" | "intact") => {
    unreadable.add("old");
    checkFile = async (contents) => {
      if (contents === "old") throw new Error("integrity_check could not read a page");
      return restoredVerdict;
    };
  };

  it.each([
    ["a newer schema", "newer"],
    ["a failure the check finds damaged", "damaged"],
  ])(
    "keeps both files and rejects when the restored file's open fails with %s and the copy gives no answer",
    async (_, why) => {
      copyGivesNoAnswer(why === "damaged" ? "damaged" : "intact");
      migrateFile = async (contents) => {
        if (contents !== "restored") return 1;
        throw why === "newer"
          ? new NewerSchemaError(9)
          : new Error("Error code 1: SQL logic error");
      };
      await expect(createDatabase()).rejects.toThrow(
        why === "newer" ? undefined : "SQL logic error",
      );
      // The copy is asked in both ways, and once more.
      expect(opened).toEqual(["restored", "old", "old", "old", "old"]);
      expect(disk.get(LIVE_DB)).toBe("restored");
      expect(disk.get(REPLACED_DB)).toBe("old");
    },
  );

  it("reports key-lost with both files in place when the key opens the restored file no better and the copy gives no answer", async () => {
    copyGivesNoAnswer("intact");
    openFile = async (contents) => {
      if (contents === "restored") throw wrongKey();
      return driver();
    };
    await expect(createDatabase()).resolves.toEqual({ kind: "keyLost" });
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it("drops a replaced copy the key cannot open and rethrows when the restored file is from a newer app", async () => {
    oldFileHasAnotherKey();
    migrateFile = async (contents) => {
      if (contents === "restored") throw new NewerSchemaError(9);
      return 1;
    };
    await expect(createDatabase()).rejects.toBeInstanceOf(NewerSchemaError);
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.has(REPLACED_DB)).toBe(false);
  });

  it("leaves the replaced copy to the restore when the process's first open failed and a restore swapped the files", async () => {
    // Setup of the first open: no copy yet, a disk error rejects it.
    disk.clear();
    disk.set(LIVE_DB, "old");
    let failOpen = true;
    migrateFile = async () => {
      if (failOpen) throw new Error("disk full");
      return 1;
    };
    await expect(createDatabase()).rejects.toThrow("disk full");
    // The restore's own steps: close, swap, reopen; its verifyLive decides about the old file.
    failOpen = false;
    checkFile = async () => "damaged";
    const mod = await import("../../../src/platform/database.js");
    await mod.closeDatabase();
    disk.set(REPLACED_DB, "old");
    disk.set(LIVE_DB, "restored");
    opened.length = 0;
    expect(await mod.createDatabase("swappedIn")).toMatchObject({
      kind: "ready",
      provisional: true,
    });
    expect(opened).toEqual(["restored"]);
    expect(checked).toEqual([]);
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it("still puts the replaced copy back at a later open when a restore closed the database and failed before swapping", async () => {
    disk.clear();
    disk.set(LIVE_DB, "unusable");
    disk.set(REPLACED_DB, "old");
    let failOpen = true;
    migrateFile = async (contents) => {
      if (failOpen && contents === "unusable") throw new Error("disk full");
      return 1;
    };
    await expect(createDatabase()).rejects.toThrow("disk full");
    // The restore closed the database, then its build threw: no swap, so no open of a swapped file.
    const mod = await import("../../../src/platform/database.js");
    await mod.closeDatabase();
    failOpen = false;
    checkFile = async (contents) => (contents === "unusable" ? "damaged" : "intact");
    opened.length = 0;
    expect((await openAgain()).kind).toBe("ready");
    expect(disk.get(LIVE_DB)).toBe("old");
    expect(disk.has(REPLACED_DB)).toBe(false);
  });

  describe("log lines", () => {
    // Messages carry a path here: a line that repeated one would tie a file to a place.
    const withWarn = async (body: (warn: ReturnType<typeof vi.spyOn>) => Promise<void>) => {
      const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
      try {
        await body(warn);
        expect(JSON.stringify(warn.mock.calls)).not.toContain("/data/x");
      } finally {
        warn.mockRestore();
      }
    };

    it("logs only the error class when it drops a copy the key cannot open after the restored file failed to open", async () => {
      await withWarn(async (warn) => {
        oldFileHasAnotherKey();
        migrateFile = async (contents) => {
          if (contents === "restored") throw new Error("Error code 1: SQL logic error at /data/x");
          return 1;
        };
        await expect(createDatabase()).rejects.toThrow("SQL logic error");
        expect(warn).toHaveBeenCalledWith("crossfog: restore drop-unreadable-copy", "Error");
      });
    });

    it("logs no error class when it drops a copy the key cannot open after the integrity check found the restored file damaged", async () => {
      await withWarn(async (warn) => {
        oldFileHasAnotherKey();
        expect((await createDatabase()).kind).toBe("ready");
        expect(warn).toHaveBeenCalledWith("crossfog: restore drop-unreadable-copy", "unknown");
      });
    });

    it("logs the put-back after a failed integrity check with no class and no path", async () => {
      await withWarn(async (warn) => {
        checkFile = async (contents) => (contents === "restored" ? "damaged" : "intact");
        expect((await createDatabase()).kind).toBe("ready");
        expect(disk.get(LIVE_DB)).toBe("old");
        expect(warn).toHaveBeenCalledWith(
          "crossfog: restore put-back-after-integrity-check",
          "unknown",
        );
      });
    });

    it("logs only the error classes when the copy cannot be counted and its check cannot run", async () => {
      await withWarn(async (warn) => {
        openFile = async (contents) => {
          if (contents === "old") throw new TypeError("no file at /data/x");
          return driver();
        };
        checkFile = async (contents) => {
          if (contents === "old") throw new RangeError("page unreadable at /data/x");
          return "damaged";
        };
        expect((await createDatabase()).kind).toBe("ready");
        expect(warn).toHaveBeenCalledWith("crossfog: restore copy-count", "TypeError");
        expect(warn).toHaveBeenCalledWith("crossfog: restore copy-check", "RangeError");
      });
    });
  });
});

it("keeps a restored file that holds no walk and no route when it is intact, as the backup had none", async () => {
  const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
  disk.set(LIVE_DB, "restored");
  header.set("restored", RESTORED);
  empty.add("restored");
  disk.set(REPLACED_DB, "old");
  openFile = async () => driver();
  expect(await createDatabase()).toMatchObject({ db: { contents: "restored" } });
  expect([...disk]).toEqual([[LIVE_DB, "restored"]]);
  warn.mockRestore();
});

describe("a start that finds a restored file and no copy", () => {
  let warn: MockInstance;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    disk.set(LIVE_DB, "restored");
    header.set("restored", RESTORED);
    openFile = async () => driver();
  });
  afterEach(() => {
    warn.mockRestore();
  });

  it("checks it in full, and takes the mark away without a word when it is intact", async () => {
    const history = await createDatabase();
    expect(history).not.toHaveProperty("provisional");
    expect(history).not.toHaveProperty("restoreNotice");
    expect(checked).toEqual(["restored"]);
    expect(header.get("restored")).toBe(0);
    expect(warn.mock.calls).toEqual([["crossfog: restore kept-after-check", "unknown"]]);
  });

  it("goes on with a damaged one, deletes nothing, and logs that only once", async () => {
    checkFile = async () => "damaged";
    expect(await createDatabase()).toMatchObject({ kind: "ready", provisional: true });
    expect([...disk]).toEqual([[LIVE_DB, "restored"]]);
    expect(warn.mock.calls).toEqual([["crossfog: restore kept-although-damaged", "unknown"]]);
    expect(await createDatabase()).not.toHaveProperty("provisional");
    expect(checked).toEqual(["restored"]);
    expect(warn).toHaveBeenCalledTimes(1);
  });

  it("deletes no copy that it did not see when the file is damaged, and puts it back next time", async () => {
    disk.set(REPLACED_DB, "old");
    checkFile = async (contents) => (contents === "restored" ? "damaged" : "intact");
    missed.push(REPLACED_DB, REPLACED_DB);
    await createDatabase();
    expect(disk.get(REPLACED_DB)).toBe("old");
    await createDatabase();
    expect([...disk]).toEqual([[LIVE_DB, "old"]]);
  });

  it("asks again at the next start when the check gives no verdict", async () => {
    checkFile = async () => {
      throw new Error("no key");
    };
    expect(await createDatabase()).toMatchObject({ provisional: true });
    expect(header.get("restored")).toBe(RESTORED);
    checkFile = async () => "intact";
    expect(await createDatabase()).not.toHaveProperty("provisional");
    expect(checked).toEqual(["restored", "restored"]);
  });

  it("asks again at the next start when the mark cannot be cleared in two tries", async () => {
    markFails = 1;
    expect(await createDatabase()).not.toHaveProperty("provisional");
    header.set("restored", RESTORED);
    markStays = true;
    expect(await createDatabase()).toMatchObject({ provisional: true });
    expect(warn).toHaveBeenCalledWith("crossfog: restore clean-up", "RangeError");
    expect(JSON.stringify(warn.mock.calls)).not.toContain("/data/x");
    markStays = false;
    expect(await createDatabase()).not.toHaveProperty("provisional");
  });

  it("deletes a copy that no look finds once the file is intact", async () => {
    disk.set(REPLACED_DB, "old");
    missed.push(REPLACED_DB, REPLACED_DB);
    expect(await createDatabase()).not.toHaveProperty("provisional");
    expect([...disk]).toEqual([[LIVE_DB, "restored"]]);
  });

  it("deletes the copy at the next start when it could not at this one", async () => {
    disk.set(REPLACED_DB, "old");
    removeFails = true;
    expect(await createDatabase()).toMatchObject({ kind: "ready", provisional: true });
    expect(header.get("restored")).toBe(RESTORED);
    removeFails = false;
    expect(await createDatabase()).not.toHaveProperty("provisional");
    expect([...disk]).toEqual([[LIVE_DB, "restored"]]);
  });

  it("goes on with a damaged one whose copy holds no walk and no route, as on a new phone", async () => {
    disk.set(REPLACED_DB, "set aside");
    empty.add("set aside");
    checkFile = async (contents) => (contents === "restored" ? "damaged" : "intact");
    expect((await createDatabase()).kind).toBe("ready");
    expect([...disk]).toEqual([[LIVE_DB, "restored"]]);
  });
});

describe("what the owner has to read about a damaged restored file", () => {
  let warn: MockInstance;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    disk.set(LIVE_DB, "restored");
    header.set("restored", RESTORED);
    openFile = async () => driver();
    checkFile = async (contents) => (contents === "restored" ? "damaged" : "intact");
  });
  afterEach(() => {
    warn.mockRestore();
  });

  const read = async (notice: RestoreNotice) =>
    (await import("../../../src/platform/database.js")).restoreNoticeRead(notice);

  it.each<[string, RestoreNotice, number, number]>([
    ["the earlier history is back", "olderHistoryIsBack", OLDER_IS_BACK, 0],
    ["the damaged file stays", "damagedFileKept", DAMAGED_KEPT, DAMAGED_SEEN],
  ])(
    "is there at every start until it was read, and never after: %s",
    async (_, notice, number, after) => {
      if (notice === "olderHistoryIsBack") disk.set(REPLACED_DB, "old");
      const live = notice === "olderHistoryIsBack" ? "old" : "restored";
      for (const _start of [1, 2, 3]) {
        expect(await createDatabase()).toMatchObject({
          restoreNotice: notice,
          db: { contents: live },
        });
        expect(header.get(live)).toBe(number);
      }
      await read(notice);
      // Also for a screen that is built anew in the same process.
      expect(await openAgain()).not.toHaveProperty("restoreNotice");
      const history = await createDatabase();
      expect(history).not.toHaveProperty("restoreNotice");
      // With no older history beside it, the file is as good as any other.
      expect(history).not.toHaveProperty("provisional");
      expect(header.get(live)).toBe(after);
      expect([...disk]).toEqual([[LIVE_DB, live]]);
    },
  );

  it("is written into the copy before that comes back, so no kill on the way loses it", async () => {
    disk.set(REPLACED_DB, "old");
    moveFails = (from) => from === REPLACED_DB;
    await expect(createDatabase()).rejects.toThrow("not moved");
    // As a process killed after the damaged file was deleted leaves it.
    expect([...disk]).toEqual([[REPLACED_DB, "old"]]);
    moveFails = () => false;
    expect(await createDatabase()).toMatchObject({
      restoreNotice: "olderHistoryIsBack",
      db: { contents: "old" },
    });
  });

  it.each([
    ["a damaged page", () => (checkFile = async () => "damaged")],
    ["routes and no walk", () => onlyRoutes.add("old")],
    ["a damaged page in its tables", () => badTables.add("old")],
    ["a damaged page in the indexes of its ids", () => badIndexes.add("old")],
  ])("says that the earlier history is back when that has %s", async (_, given) => {
    disk.set(REPLACED_DB, "old");
    given();
    expect(await createDatabase()).toMatchObject({
      restoreNotice: "olderHistoryIsBack",
      db: { contents: "old" },
    });
    expect([...disk]).toEqual([[LIVE_DB, "old"]]);
  });

  it.each(["has not read that", "has read that"])(
    "says that the damaged file stays while nothing can be read in the copy, and has the copy back once something can, when the owner %s",
    async (owner) => {
      disk.set(REPLACED_DB, "old");
      unreadable.add("old");
      checkFile = async () => "damaged";
      const stays = { provisional: true, db: { contents: "restored" } };
      expect(await createDatabase()).toMatchObject({ ...stays, restoreNotice: "damagedFileKept" });
      if (owner === "has read that") {
        await read("damagedFileKept");
        const history = await createDatabase();
        expect(history).toMatchObject(stays);
        expect(history).not.toHaveProperty("restoreNotice");
      }
      expect(disk.get(REPLACED_DB)).toBe("old");
      unreadable.clear();
      expect(await createDatabase()).toMatchObject({
        restoreNotice: "olderHistoryIsBack",
        db: { contents: "old" },
      });
    },
  );

  it("leaves the older history on the phone after OK, also when the restore that the text asks for fails", async () => {
    disk.set(REPLACED_DB, "old");
    unreadable.add("old");
    checkFile = async () => "damaged";
    expect(await createDatabase()).toMatchObject({ restoreNotice: "damagedFileKept" });
    await read("damagedFileKept");
    const { replaceDatabase } = await import("../../../src/platform/replaceDatabase.js");
    const backup: AttachedBackup = {
      ...driver(),
      exportTo: async (name) => {
        disk.set(name, "restored again");
      },
    };
    await expect(replaceDatabase(backup)).rejects.toThrow("failed its integrity check");
    expect(await createDatabase()).toMatchObject({ db: { contents: "old" } });
    expect([...disk]).toEqual([[LIVE_DB, "old"]]);
  });

  it("is not there while the copy is intact and only reading it fails", async () => {
    disk.set(REPLACED_DB, "old");
    unreadable.add("old");
    expect(await createDatabase()).not.toHaveProperty("restoreNotice");
    expect(header.get("restored")).toBe(RESTORED);
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it("is written once more when one write fails, before anything moves", async () => {
    disk.set(REPLACED_DB, "old");
    markFails = 1;
    moveFails = (from) => from === REPLACED_DB;
    // Killed on the way.
    await expect(createDatabase()).rejects.toThrow("not moved");
    moveFails = () => false;
    expect(await createDatabase()).toMatchObject({ restoreNotice: "olderHistoryIsBack" });
  });

  it("keeps no history away when it cannot be written at all, as on a full phone", async () => {
    disk.set(REPLACED_DB, "old");
    markStays = true;
    expect(await createDatabase()).toMatchObject({
      restoreNotice: "olderHistoryIsBack",
      db: { contents: "old" },
    });
    expect([...disk]).toEqual([[LIVE_DB, "old"]]);
    // One line for the copy, and one for the file that came back.
    const lines = warn.mock.calls.filter(([line]) => line === "crossfog: restore notice");
    expect(lines).toEqual(Array(2).fill(["crossfog: restore notice", "RangeError"]));
  });

  it.each([
    ["is damaged too", "damaged"],
    ["cannot be told so before it moves", "full"],
  ])("outlives the app also when the copy %s", async (_, why) => {
    disk.set(REPLACED_DB, "old");
    if (why === "damaged") checkFile = async () => "damaged";
    else markStays = true;
    migrateFile = async (contents) => {
      if (contents === "restored") throw new Error("Error code 1: SQL logic error");
      // Only the live file is migrated.
      markStays = false;
      return 1;
    };
    expect(await createDatabase()).toMatchObject({ db: { contents: "old" } });
    expect(await createDatabase()).toMatchObject({ restoreNotice: "olderHistoryIsBack" });
  });

  it("waits until the earlier history has opened", async () => {
    disk.set(REPLACED_DB, "old");
    let opens = 0;
    migrateFile = async (contents) => {
      if (contents === "old" && ++opens === 1) throw new Error("disk full");
      return 1;
    };
    await expect(createDatabase()).rejects.toThrow("disk full");
    expect(await createDatabase()).toMatchObject({ restoreNotice: "olderHistoryIsBack" });
  });

  it("is there also when the file cannot be told so, and again when the word that it was read is lost", async () => {
    markStays = true;
    expect(await createDatabase()).toMatchObject({ restoreNotice: "damagedFileKept" });
    await read("damagedFileKept");
    expect(warn).toHaveBeenLastCalledWith("crossfog: restore notice", "RangeError");
    expect(JSON.stringify(warn.mock.calls)).not.toContain("/data/x");
    expect(await createDatabase()).toMatchObject({ restoreNotice: "damagedFileKept" });
    markStays = false;
    await read("damagedFileKept");
    expect(await createDatabase()).not.toHaveProperty("restoreNotice");
  });

  it.each([
    ["no copy", undefined],
    ["a copy that holds nothing, as on a new phone", "set aside"],
  ])("is not there when nothing can be read, with %s, and no file is deleted", async (_, copy) => {
    if (copy !== undefined) {
      disk.set(REPLACED_DB, copy);
      empty.add(copy);
    }
    const before = [...disk];
    migrateFile = async (contents) => {
      if (contents === "restored") throw new Error("Error code 1: SQL logic error");
      return 1;
    };
    await expect(createDatabase()).rejects.toThrow("SQL logic error");
    expect([...disk]).toEqual(before);
    expect(header.get("restored")).toBe(RESTORED);
  });

  it("is due until it was read or another file is open", async () => {
    const start = async () => {
      await createDatabase();
      return import("../../../src/platform/database.js");
    };
    let app = await start();
    expect(app.restoreNoticeDue("damagedFileKept")).toBe(true);
    expect(app.restoreNoticeDue("olderHistoryIsBack")).toBe(false);
    // OK on a text about a file that a restore has replaced since.
    await app.restoreNoticeRead("olderHistoryIsBack");
    expect(app.restoreNoticeDue("damagedFileKept")).toBe(true);
    expect(header.get("restored")).toBe(DAMAGED_KEPT);
    await app.restoreNoticeRead("damagedFileKept");
    expect(app.restoreNoticeDue("damagedFileKept")).toBe(false);

    header.set("restored", RESTORED);
    app = await start();
    await app.closeDatabase();
    expect(app.restoreNoticeDue("damagedFileKept")).toBe(false);
    disk.set(LIVE_DB, "restored again");
    await app.createDatabase("swappedIn");
    expect(app.restoreNoticeDue("damagedFileKept")).toBe(false);
  });

  it("does not reject when the history turns out not to open", async () => {
    vi.resetModules();
    const app = await import("../../../src/platform/database.js");
    openFile = async () => {
      throw new Error("Error code 1: SQL logic error");
    };
    const failing = app.createDatabase().catch(() => "failed");
    await expect(app.restoreNoticeRead("damagedFileKept")).resolves.toBeUndefined();
    expect(await failing).toBe("failed");
  });

  it("leaves the mark of a file that a restore has put there since", async () => {
    await createDatabase();
    const { closeDatabase, createDatabase: openLater } = await import(
      "../../../src/platform/database.js"
    );
    await closeDatabase();
    disk.set(LIVE_DB, "restored again");
    header.set("restored again", RESTORED);
    await openLater("swappedIn");
    await read("damagedFileKept");
    expect(header.get("restored again")).toBe(RESTORED);
  });
});

describe("the file that makes room for the one a restore sets aside", () => {
  let warn: MockInstance;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    disk.set(LIVE_DB, "live");
    openFile = async () => driver();
    checkFile = async () => "intact";
  });
  afterEach(() => {
    warn.mockRestore();
  });

  async function prepareRestore() {
    vi.resetModules();
    ({ NotADatabaseError: NotADb } = await import("../../../src/db/driver.js"));
    ({ NewerSchemaError } = await import("../../../src/db/schema.js"));
    const makesRoom = await (await import("../../../src/platform/database.js")).prepareRestore();
    return [makesRoom, disk.get(LIVE_DB), disk.get(REPLACED_DB)];
  }
  const failsToOpen = (contents: string, error: () => Error) => {
    const open = openFile;
    openFile = async (c) => {
      if (c === contents) throw error();
      return open(c);
    };
  };
  const verdict = (contents: string, answer: () => "intact" | "damaged") => {
    const check = checkFile;
    checkFile = async (c) => (c === contents ? answer() : check(c));
  };
  const none = () => {
    throw new Error("a page could not be read");
  };

  const LIVE: Record<string, () => void> = {
    "opens, holds something and has no mark": () => {},
    "has the mark of a restore and gives no verdict": () => {
      header.set("live", RESTORED);
      verdict("live", none);
    },
    "is a restored one that is damaged, which the owner has not read": () => {
      header.set("live", DAMAGED_KEPT);
      verdict("live", () => "damaged");
    },
    "is a restored one that is damaged, which the owner has read": () => {
      header.set("live", DAMAGED_SEEN);
      verdict("live", () => "damaged");
    },
    "stands in": () => header.set("live", STANDS_IN),
    "is empty": () => empty.add("live"),
    "does not open, and gives no verdict": () => {
      failsToOpen("live", () => new Error("Error code 1: SQL logic error"));
      verdict("live", none);
    },
    "does not open with the key": () => failsToOpen("live", wrongKey),
    "is from a newer app": () => {
      migrateFile = async (contents) => {
        if (contents === "live") throw new NewerSchemaError(9);
        return 1;
      };
    },
  };
  const COPY: Record<string, () => void> = {
    "is a history": () => {},
    "is damaged, and holds something": () => verdict("old", () => "damaged"),
    "is so damaged that nothing can be read": () => {
      unreadable.add("old");
      verdict("old", () => "damaged");
    },
    "gives no answer": () => {
      unreadable.add("old");
      verdict("old", none);
    },
    "holds nothing": () => empty.add("old"),
    "has another key": () => {
      failsToOpen("old", wrongKey);
      verdict("old", () => {
        throw wrongKey();
      });
    },
  };
  // What the settling before it has done is seen in the files that are left.
  const both = (makesRoom: string) => [makesRoom, "live", "old"];
  const copyCameBack = ["nothing", "old", undefined];
  const copyIsGone = ["nothing", "live", undefined];
  const besideAFileThatGivesWay = [
    copyCameBack,
    copyCameBack,
    both("live"),
    both("live"),
    copyIsGone,
    both("copy"),
  ];
  const EXPECTED: Record<string, unknown[][]> = {
    "opens, holds something and has no mark": Array(6).fill(both("copy")),
    "has the mark of a restore and gives no verdict": [
      ...Array(4).fill(both("live")),
      ...Array(2).fill(both("copy")),
    ],
    "is a restored one that is damaged, which the owner has not read": besideAFileThatGivesWay,
    "is a restored one that is damaged, which the owner has read": besideAFileThatGivesWay,
    "stands in": besideAFileThatGivesWay,
    "is empty": besideAFileThatGivesWay,
    "does not open, and gives no verdict": [
      both("live"),
      both("live"),
      ...Array(4).fill(both("copy")),
    ],
    "does not open with the key": [
      copyCameBack,
      copyCameBack,
      copyCameBack,
      both("live"),
      ...Array(2).fill(both("copy")),
    ],
    // An update of this app may open it, so it is not given up for a copy of which nothing is known.
    "is from a newer app": [
      copyCameBack,
      copyCameBack,
      copyCameBack,
      both("copy"),
      both("copy"),
      copyIsGone,
    ],
  };

  it("is none without a copy, whether the live file opens or not", async () => {
    expect(await prepareRestore()).toEqual(["nothing", "live", undefined]);
    LIVE["does not open, and gives no verdict"]?.();
    expect(await prepareRestore()).toEqual(["nothing", "live", undefined]);
  });

  describe.each(Object.keys(LIVE))("beside a live file that %s", (live) => {
    it.each(Object.keys(COPY).map((copy, i) => [copy, EXPECTED[live]?.[i]] as const))(
      "is the right one when the copy %s",
      async (copy, expected) => {
        disk.set(REPLACED_DB, "old");
        LIVE[live]?.();
        COPY[copy]?.();
        expect(await prepareRestore()).toEqual(expected);
      },
    );
  });

  it.each([
    ["has the mark of a restore and gives no verdict", OLDER_IS_BACK],
    ["does not open, and gives no verdict", OLDER_IS_BACK],
    // Nothing that was restored is given up.
    ["stands in", undefined],
  ])(
    "leaves a word in the copy for the owner when it is a live file that %s",
    async (live, number) => {
      disk.set(REPLACED_DB, "old");
      LIVE[live]?.();
      if (live === "stands in") COPY["gives no answer"]?.();
      expect(await prepareRestore()).toEqual(both("live"));
      expect(header.get("old")).toBe(number);
    },
  );

  it("is that live file also when no word can be written, as on a full phone", async () => {
    disk.set(REPLACED_DB, "old");
    LIVE["has the mark of a restore and gives no verdict"]?.();
    markStays = true;
    expect(await prepareRestore()).toEqual(both("live"));
    expect(warn).toHaveBeenLastCalledWith("crossfog: restore notice", "RangeError");
  });

  it("is a damaged live file without a mark in which nothing can be read, beside a copy that is a history", async () => {
    disk.set(REPLACED_DB, "old");
    unreadable.add("live");
    checkFile = async () => "damaged";
    expect(await prepareRestore()).toEqual(both("live"));
  });

  it("is an empty live file also when that cannot be marked, beside a copy that gives no answer", async () => {
    disk.set(REPLACED_DB, "old");
    LIVE["is empty"]?.();
    COPY["gives no answer"]?.();
    markStays = true;
    expect(await prepareRestore()).toEqual(both("live"));
  });

  it("logs why a live file that does not open is given up", async () => {
    disk.set(REPLACED_DB, "old");
    failsToOpen("live", () => new RangeError("no file at /data/x"));
    verdict("live", none);
    await prepareRestore();
    expect(warn).toHaveBeenCalledWith("crossfog: restore live-makes-room", "RangeError");
    expect(JSON.stringify(warn.mock.calls)).not.toContain("/data/x");
  });

  it("is still a live file that was found to be of no use, when a later call fails", async () => {
    disk.set(REPLACED_DB, "old");
    COPY["gives no answer"]?.();
    let asked = 0;
    openFile = async () => {
      throw asked++ === 0 ? wrongKey() : new Error("Error code 1: SQL logic error");
    };
    verdict("live", none);
    expect(await prepareRestore()).toEqual(both("live"));
  });

  it("is not decided while the key cannot be read, which says nothing about the files", async () => {
    readKey = async () => {
      throw new KeyUnavailableError();
    };
    // Nothing to decide.
    expect(await prepareRestore()).toEqual(["nothing", "live", undefined]);
    disk.set(REPLACED_DB, "old");
    await expect(prepareRestore()).rejects.toBeInstanceOf(KeyUnavailableError);
    expect([...disk].sort()).toEqual([
      [LIVE_DB, "live"],
      [REPLACED_DB, "old"],
    ]);
    expect(header.size).toBe(0);
  });

  it.each(["the open", "the key"])("is not a file that failed once, by %s", async (what) => {
    disk.set(REPLACED_DB, "old");
    let failed = false;
    if (what === "the open") {
      const open = openFile;
      openFile = async (contents) => {
        if (contents === "live" && !failed) {
          failed = true;
          throw new Error("Error code 1: SQL logic error");
        }
        return open(contents);
      };
    } else {
      readKey = async () => {
        const { KeyLostError } = await import("../../../src/platform/platformModule.js");
        if (!failed) {
          failed = true;
          throw new KeyLostError();
        }
        return checkedKeyHex("ab".repeat(32));
      };
    }
    expect(await prepareRestore()).toEqual(both("copy"));
    expect(failed).toBe(true);
  });
});

describe("a start on a phone whose history is only at the replaced name", () => {
  let warn: MockInstance;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    disk.set(REPLACED_DB, "old");
    openFile = async () => driver();
  });
  afterEach(() => {
    warn.mockRestore();
  });

  it("moves it back whichever look for it is wrong", async () => {
    missed.push(REPLACED_DB, REPLACED_DB, REPLACED_DB);
    expect(await createDatabase()).toMatchObject({ kind: "ready", db: { contents: "old" } });
    expect([...disk]).toEqual([[LIVE_DB, "old"]]);
  });

  it("opens nothing when the move fails, however one look answers then", async () => {
    moveFails = (from) => from === REPLACED_DB;
    missed.push(REPLACED_DB);
    await expect(createDatabase()).rejects.toThrow("not moved");
    expect(opened).toEqual([]);
    expect([...disk]).toEqual([[REPLACED_DB, "old"]]);
    moveFails = () => false;
    expect(await openAgain()).toMatchObject({ db: { contents: "old" } });
  });

  it("closes the empty file that it made after missing the copy, and puts the copy back", async () => {
    moveFails = (from) => from === REPLACED_DB;
    missed.push(REPLACED_DB, REPLACED_DB);
    openFile = async (contents) => {
      if (contents === "made") moveFails = () => false;
      return driver();
    };
    expect(await createDatabase()).toMatchObject({ kind: "ready", db: { contents: "old" } });
    expect(events).toEqual(["close old", "close made", `move ${REPLACED_DB}`]);
    expect([...disk]).toEqual([[LIVE_DB, "old"]]);
  });

  describe("beside an empty file of an earlier start", () => {
    beforeEach(() => {
      disk.set(LIVE_DB, "made");
      empty.add("made");
    });
    const noAnswer = () => {
      throw new Error("a page could not be read");
    };
    const copyGivesNoAnswer = () => {
      unreadable.add("old");
      checkFile = async (contents) => (contents === "old" ? noAnswer() : "intact");
    };
    const both = [
      [LIVE_DB, "made"],
      [REPLACED_DB, "old"],
    ];

    it.each([
      ["intact", async () => "intact" as const],
      ["damaged", async () => "damaged" as const],
      ["not to be checked", async () => noAnswer()],
    ])("comes back, whatever a check would say of the two: %s", async (_, check) => {
      checkFile = check;
      missed.push(REPLACED_DB);
      const history = await createDatabase();
      expect(history).toMatchObject({ db: { contents: "old" } });
      // Nothing that was restored was damaged.
      expect(history).not.toHaveProperty("restoreNotice");
      expect([...disk]).toEqual([[LIVE_DB, "old"]]);
    });

    it.each([
      ["its tables", badTables],
      ["the indexes of its ids", badIndexes],
    ])("comes back although a page of %s is damaged", async (_, damaged) => {
      damaged.add("old");
      checkFile = async (contents) => (contents === "old" ? "damaged" : "intact");
      expect(await createDatabase()).toMatchObject({ db: { contents: "old" } });
      expect([...disk]).toEqual([[LIVE_DB, "old"]]);
      // A connection to the copy that did not close may have come upon that page.
      expect(new Set(shared)).toEqual(new Set([LIVE_DB]));
    });

    it("stays with it while it gives no answer, and comes back at the first start that gets one, over the walks of the other", async () => {
      copyGivesNoAnswer();
      for (const _start of [1, 2]) {
        const history = await createDatabase();
        expect(history).toMatchObject({ provisional: true, db: { contents: "made" } });
        expect(history).not.toHaveProperty("restoreNotice");
        expect(header.get("made")).toBe(STANDS_IN);
        expect([...disk].sort()).toEqual(both);
        // A walk was stored in it.
        empty.delete("made");
      }
      unreadable.clear();
      const history = await createDatabase();
      expect(history).toMatchObject({ db: { contents: "old" } });
      expect(history).not.toHaveProperty("restoreNotice");
      expect(history).not.toHaveProperty("provisional");
      expect([...disk]).toEqual([[LIVE_DB, "old"]]);
    });

    it.each(["holds nothing", "is gone"])(
      "leaves its place to it for good once the copy %s",
      async (what) => {
        copyGivesNoAnswer();
        await createDatabase();
        empty.delete("made");
        unreadable.clear();
        empty.add("old");
        checkFile = async () => "intact";
        if (what === "is gone") disk.delete(REPLACED_DB);
        expect(await createDatabase()).not.toHaveProperty("provisional");
        expect(header.get("made")).toBe(0);
        expect([...disk]).toEqual([[LIVE_DB, "made"]]);
      },
    );

    it("keeps the walks of its place in the staging area while the last mark of that file cannot be written", async () => {
      copyGivesNoAnswer();
      await createDatabase();
      disk.delete(REPLACED_DB);
      markStays = true;
      expect(await createDatabase()).toMatchObject({ provisional: true, db: { contents: "made" } });
      markStays = false;
      expect(await createDatabase()).not.toHaveProperty("provisional");
    });

    // Not a double of `restoreStandIn.test.ts`, which comes upon this only with two faults, so not in the ordinary run.
    it("is not hidden by a file that cannot be marked: one failed write is made again, and after two nobody gets the file", async () => {
      copyGivesNoAnswer();
      markFails = 1;
      await createDatabase();
      expect(header.get("made")).toBe(STANDS_IN);
      header.clear();
      markFails = 2;
      await expect(createDatabase()).rejects.toThrow(RangeError);
      expect([...disk].sort()).toEqual(both);
      // The Try again of the history that did not open.
      expect(await openAgain()).toMatchObject({ provisional: true, db: { contents: "made" } });
      expect(header.get("made")).toBe(STANDS_IN);
      // On a phone that is full by now, the mark is there already.
      markStays = true;
      expect(await createDatabase()).toMatchObject({ provisional: true, db: { contents: "made" } });
    });

    it("comes back also when it does not close after it was asked", async () => {
      stayOpen.add("old");
      expect(await createDatabase()).toMatchObject({ db: { contents: "old" } });
      expect(warn).toHaveBeenCalledWith("crossfog: restore copy-close", "RangeError");
      expect(JSON.stringify(warn.mock.calls)).not.toContain("/data/x");
    });

    // The only test of this: no restore model has a copy that holds nothing and is damaged.
    it("is not deleted when it seems to hold nothing and is damaged", async () => {
      empty.add("old");
      checkFile = async () => "damaged";
      expect(await createDatabase()).toMatchObject({ provisional: true, db: { contents: "made" } });
      expect([...disk].sort()).toEqual(both);
      expect(warn.mock.calls).toEqual([["crossfog: restore stands-in", "unknown"]]);
    });

    it("gives nobody a file of which it could not see that it is empty", async () => {
      unreadable.add("made");
      await expect(createDatabase()).rejects.toThrow("SQL logic error");
      expect([...disk].sort()).toEqual(both);
      unreadable.clear();
      expect(await openAgain()).toMatchObject({ db: { contents: "old" } });
    });
  });

  describe("beside a damaged file that no restore has built", () => {
    beforeEach(() => {
      disk.set(LIVE_DB, "new walks");
    });
    const damaged = (...files: string[]) => {
      checkFile = async (contents) => (files.includes(contents) ? "damaged" : "intact");
    };
    const both = [
      [LIVE_DB, "new walks"],
      [REPLACED_DB, "old"],
    ];

    it("comes back when it is intact itself, and otherwise not, since the walks may be nowhere else", async () => {
      damaged("new walks", "old");
      expect(await createDatabase()).toMatchObject({ provisional: true });
      expect([...disk].sort()).toEqual(both);
      damaged("new walks");
      expect(await createDatabase()).toMatchObject({
        restoreNotice: "olderHistoryIsBack",
        db: { contents: "old" },
      });
    });

    it.each([
      ["its tables", badTables],
      ["the indexes of its ids", badIndexes],
    ])(
      "is not taken for a file that may be empty when a page of %s is damaged",
      async (_, pages) => {
        damaged("new walks", "old");
        pages.add("new walks");
        vi.resetModules();
        const { prepareRestore } = await import("../../../src/platform/database.js");
        expect(await prepareRestore()).toBe("copy");
      },
    );

    it("leaves the app a connection that works, although a look into it came upon the damage", async () => {
      damaged("new walks", "old");
      unreadable.add("new walks");
      const history = await createDatabase();
      if (history.kind !== "ready") throw new Error("the history did not open");
      expect(history).toMatchObject({ provisional: true, db: { contents: "new walks" } });
      await expect(history.db.all("PRAGMA application_id")).resolves.toBeDefined();
    });

    it("goes when it holds nothing, with a line in the log", async () => {
      damaged("new walks");
      empty.add("old");
      await createDatabase();
      expect([...disk]).toEqual([[LIVE_DB, "new walks"]]);
      expect(warn.mock.calls).toEqual([["crossfog: restore drop-empty-copy", "unknown"]]);
    });
  });

  it.each([
    ["a file with walks that no restore has built", "intact"],
    ["one that cannot be checked", "unknown"],
  ])("never deletes the copy for %s", async (_, verdict) => {
    disk.set(LIVE_DB, "new walks");
    checkFile = async () => {
      if (verdict === "unknown") throw new Error("a page could not be read");
      return "intact";
    };
    expect(await createDatabase()).toMatchObject({
      provisional: true,
      db: { contents: "new walks" },
    });
    expect([...disk].sort()).toEqual([
      [LIVE_DB, "new walks"],
      [REPLACED_DB, "old"],
    ]);
  });
});

describe("a restore whose first open after the swap reads the key as lost", () => {
  const answers = <T>(sql: string) =>
    (sql.includes("user_version") ? [{ user_version: 1 }] : [{ n: 0 }]) as T[];

  /**
   * Restores over the real `createDatabase`; the build opens "restored", the open after the swap fails once. With
   * `putBackFails` so does the open of the old file that the restore puts back.
   */
  async function restore(putBackFails = false) {
    let opens = 0;
    let oldFails = putBackFails;
    openFile = async (contents) => {
      if (contents === "restored" && ++opens === 2) throw wrongKey();
      if (contents === "old" && opens === 2 && oldFails) {
        oldFails = false;
        throw wrongKey();
      }
      return { ...driver(), all: async <T>(sql: string) => answers<T>(sql) };
    };
    const { replaceDatabase } = await import("../../../src/platform/replaceDatabase.js");
    const backup: AttachedBackup = {
      ...driver(),
      all: async <T>(sql: string) => answers<T>(sql),
      exportTo: async (name) => {
        disk.set(name, "restored");
      },
    };
    await expect(replaceDatabase(backup)).rejects.toThrow("history is unavailable");
    expect(opens).toBeGreaterThan(1);
    expect(oldFails).toBe(false);
  }

  it.each([
    ["", false],
    [", also when that one reads as lost once more", true],
  ])("has the old history open again without a restart%s", async (_, putBackFails) => {
    disk.set(LIVE_DB, "old");
    openFile = async () => driver();
    expect((await createDatabase()).kind).toBe("ready");
    await restore(putBackFails);
    expect(await openAgain()).toMatchObject({ kind: "ready", db: { contents: "old" } });
    expect([...disk]).toEqual([[LIVE_DB, "old"]]);
  });

  it("has the restored history open without a restart when its replacement key was kept", async () => {
    disk.set(LIVE_DB, "old");
    openFile = async () => driver();
    let lost = true;
    readState = async () => (lost ? "lost" : "existing");
    replaceKey = async () => {
      lost = false;
    };
    readKey = async () => {
      const { KeyLostError } = await import("../../../src/platform/platformModule.js");
      if (lost) throw new KeyLostError();
      return checkedKeyHex("cd".repeat(32));
    };
    expect(await createDatabase()).toEqual({ kind: "keyLost" });
    await restore();
    expect(await openAgain()).toMatchObject({ kind: "ready", db: { contents: "restored" } });
    expect([...disk]).toEqual([[LIVE_DB, "restored"]]);
  });
});
