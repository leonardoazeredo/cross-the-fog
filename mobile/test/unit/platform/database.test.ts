import { afterEach, beforeEach, describe, expect, it, type MockInstance, vi } from "vitest";
import { LIVE_DB, REPLACED_DB } from "../../../src/backup/replace.js";
import type { AttachedBackup, NotADatabaseError, SqlDriver } from "../../../src/db/driver.js";
import { checkedKeyHex } from "../../../src/db/keyHex.js";

// File contents by name in the SQLite directory; a move carries the contents, so a test can tell
// which file was opened.
const disk = new Map<string, string>();
/** The number in the header of a file, and the files with no walk and no route in them, by their contents. */
const header = new Map<string, number>();
const empty = new Set<string>();
/** Looks that find nothing although the file is there; each answers once. */
const missed: string[] = [];
let moveFails: (from: string) => boolean;
let removeFails: boolean;
let markStays: boolean;
const opened: string[] = [];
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
  createExpoSqliteDriver: async ({ name }: { name: string }) => {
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
const driver = (): SqlDriver & { contents: string } => ({
  contents: "",
  async exec(sql) {
    const number = /^PRAGMA application_id = (\d+)$/.exec(sql)?.[1];
    if (number === undefined) return;
    if (markStays) throw new RangeError("disk full at /data/x");
    header.set(this.contents, Number(number));
  },
  exportTo: vi.fn(),
  run: vi.fn(),
  async all<T>(sql: string) {
    if (/application_id/.test(sql)) {
      return [{ application_id: header.get(this.contents) ?? 0 }] as T[];
    }
    return [{ n: empty.has(this.contents) ? 0 : 1 }] as T[];
  },
  async transaction(fn) {
    return fn(this);
  },
  close: vi.fn(async function (this: { contents: string }) {
    events.push(`close ${this.contents}`);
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
  missed.length = 0;
  moveFails = () => false;
  removeFails = false;
  markStays = false;
  opened.length = 0;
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
    expect(checked).toEqual(["old"]);
  });

  it("reports key-lost when the put-back copy does not open either", async () => {
    disk.set(LIVE_DB, "restored");
    disk.set(REPLACED_DB, "old");
    openFile = async () => {
      throw wrongKey();
    };
    await expect(createDatabase()).resolves.toEqual({ kind: "keyLost" });
    expect(opened).toEqual(["restored", "old"]);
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

  const oldFileWrongKey = (contents: string) =>
    contents === "old" ? Promise.reject(wrongKey()) : Promise.resolve("damaged" as const);

  it("keeps the restored file and drops a replaced copy the current key cannot open, when the check finds the restored file damaged", async () => {
    checkFile = oldFileWrongKey;
    expect((await createDatabase()).kind).toBe("ready");
    expect(opened).toEqual(["restored"]);
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.has(REPLACED_DB)).toBe(false);
  });

  it("keeps both files when the replaced copy's check gives no verdict", async () => {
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
    checkFile = oldFileWrongKey;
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
    // Only the copy is checked, to see that the key opens it; the restored file's own check is not run.
    expect(checked).toEqual(["old"]);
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
      expect(checked).toEqual(["restored", "old"]);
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
  const copyCheckGivesNoVerdict =
    (restoredVerdict: "damaged" | "intact") => async (contents: string) => {
      if (contents === "old") throw new Error("integrity_check could not read a page");
      return restoredVerdict;
    };

  it.each([
    ["a newer schema", "newer"],
    ["a failure the check finds damaged", "damaged"],
  ])(
    "keeps both files and rejects when the restored file's open fails with %s and the copy's check gives no verdict",
    async (_, why) => {
      checkFile = copyCheckGivesNoVerdict(why === "damaged" ? "damaged" : "intact");
      migrateFile = async (contents) => {
        if (contents !== "restored") return 1;
        throw why === "newer"
          ? new NewerSchemaError(9)
          : new Error("Error code 1: SQL logic error");
      };
      await expect(createDatabase()).rejects.toThrow(
        why === "newer" ? undefined : "SQL logic error",
      );
      expect(opened).toEqual(["restored"]);
      expect(disk.get(LIVE_DB)).toBe("restored");
      expect(disk.get(REPLACED_DB)).toBe("old");
    },
  );

  it("reports key-lost with both files in place when the key opens the restored file no better and the copy's check gives no verdict", async () => {
    checkFile = copyCheckGivesNoVerdict("intact");
    openFile = async (contents) => {
      if (contents === "restored") throw wrongKey();
      return driver();
    };
    await expect(createDatabase()).resolves.toEqual({ kind: "keyLost" });
    expect(opened).toEqual(["restored"]);
    expect(disk.get(LIVE_DB)).toBe("restored");
    expect(disk.get(REPLACED_DB)).toBe("old");
  });

  it("drops a replaced copy the key cannot open and rethrows when the restored file is from a newer app", async () => {
    checkFile = oldFileWrongKey;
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
        checkFile = oldFileWrongKey;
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
        checkFile = oldFileWrongKey;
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

    it("logs only the error class when the copy's check cannot run", async () => {
      await withWarn(async (warn) => {
        checkFile = async (contents) => {
          if (contents === "old") throw new RangeError("page unreadable at /data/x");
          return "damaged";
        };
        expect((await createDatabase()).kind).toBe("ready");
        expect(warn).toHaveBeenCalledWith("crossfog: restore copy-check", "RangeError");
      });
    });
  });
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

  it("asks again at the next start when the mark cannot be cleared", async () => {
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

  const read = async () => (await import("../../../src/platform/database.js")).restoreNoticeRead();

  it.each([
    ["the earlier history is back", "olderHistoryIsBack", OLDER_IS_BACK],
    ["the damaged file stays", "damagedFileKept", DAMAGED_KEPT],
  ])(
    "is there at every start until it was read, and never after: %s",
    async (_, notice, number) => {
      if (notice === "olderHistoryIsBack") disk.set(REPLACED_DB, "old");
      const live = notice === "olderHistoryIsBack" ? "old" : "restored";
      for (const _start of [1, 2, 3]) {
        expect(await createDatabase()).toMatchObject({
          restoreNotice: notice,
          db: { contents: live },
        });
        expect(header.get(live)).toBe(number);
      }
      await read();
      // Also for a screen that is built anew in the same process.
      expect(await openAgain()).not.toHaveProperty("restoreNotice");
      expect(await createDatabase()).not.toHaveProperty("restoreNotice");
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
    await read();
    expect(warn).toHaveBeenLastCalledWith("crossfog: restore notice", "RangeError");
    expect(JSON.stringify(warn.mock.calls)).not.toContain("/data/x");
    expect(await createDatabase()).toMatchObject({ restoreNotice: "damagedFileKept" });
    markStays = false;
    await read();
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

  it("leaves the mark of a file that a restore has put there since", async () => {
    await createDatabase();
    const { closeDatabase, createDatabase: openLater } = await import(
      "../../../src/platform/database.js"
    );
    await closeDatabase();
    disk.set(LIVE_DB, "restored again");
    header.set("restored again", RESTORED);
    await openLater("swappedIn");
    await read();
    expect(header.get("restored again")).toBe(RESTORED);
  });
});

describe("the file that makes room for the one a restore sets aside", () => {
  let warn: MockInstance;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    disk.set(LIVE_DB, "restored");
    openFile = async () => driver();
    checkFile = async (contents) => {
      if (contents === "restored") throw new Error("a page could not be read");
      return "intact";
    };
  });
  afterEach(() => {
    warn.mockRestore();
  });

  const doesNotOpen = () => {
    openFile = async (contents) => {
      if (contents === "restored") throw new Error("Error code 1: SQL logic error");
      return driver();
    };
  };
  async function prepareRestore() {
    vi.resetModules();
    ({ NotADatabaseError: NotADb } = await import("../../../src/db/driver.js"));
    const makesRoom = await (await import("../../../src/platform/database.js")).prepareRestore();
    return [makesRoom, disk.has(LIVE_DB), disk.has(REPLACED_DB)];
  }

  it("is none without a copy, whether the live file opens or not", async () => {
    expect(await prepareRestore()).toEqual(["nothing", true, false]);
    doesNotOpen();
    expect(await prepareRestore()).toEqual(["nothing", true, false]);
  });

  it("is the copy while the live file opens", async () => {
    disk.set(REPLACED_DB, "old");
    expect(await prepareRestore()).toEqual(["copy", true, true]);
  });

  it("is a live file that does not open, but only beside a copy that is a history", async () => {
    disk.set(REPLACED_DB, "old");
    doesNotOpen();
    expect(await prepareRestore()).toEqual(["live", true, true]);

    checkFile = async () => {
      throw new Error("a page could not be read");
    };
    expect(await prepareRestore()).toEqual(["copy", true, true]);
    checkFile = async (contents) => {
      if (contents === "old") throw wrongKey();
      throw new Error("a page could not be read");
    };
    expect(await prepareRestore()).toEqual(["copy", true, true]);
  });

  it("is a copy that holds no walk and no route", async () => {
    disk.set(REPLACED_DB, "nothing in it");
    empty.add("nothing in it");
    doesNotOpen();
    expect(await prepareRestore()).toEqual(["copy", true, true]);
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
    checkFile = async () => {
      moveFails = () => false;
      return "intact";
    };
    expect(await createDatabase()).toMatchObject({ kind: "ready", db: { contents: "old" } });
    expect(events).toEqual(["close old", "close made", `move ${REPLACED_DB}`]);
    expect([...disk]).toEqual([[LIVE_DB, "old"]]);
  });

  it("puts the copy back over an empty file of an earlier start", async () => {
    disk.set(LIVE_DB, "made");
    empty.add("made");
    missed.push(REPLACED_DB);
    const history = await createDatabase();
    expect(history).toMatchObject({ db: { contents: "old" } });
    // Nothing was damaged.
    expect(history).not.toHaveProperty("restoreNotice");
    expect([...disk]).toEqual([[LIVE_DB, "old"]]);
  });

  it("keeps the empty file, and the copy, when the copy cannot be judged", async () => {
    disk.set(LIVE_DB, "made");
    empty.add("made");
    checkFile = async (contents) => {
      if (contents === "old") throw new Error("a page could not be read");
      return "intact";
    };
    const history = await createDatabase();
    expect(history).toMatchObject({ provisional: true, db: { contents: "made" } });
    expect(history).not.toHaveProperty("restoreNotice");
    expect([...disk].sort()).toEqual([
      [LIVE_DB, "made"],
      [REPLACED_DB, "old"],
    ]);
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
