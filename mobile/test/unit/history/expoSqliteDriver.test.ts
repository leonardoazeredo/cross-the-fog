import { describe, expect, it, vi } from "vitest";
import { NotADatabaseError } from "../../../src/db/driver.js";
import { checkedKeyHex, type DatabaseKeyHex } from "../../../src/db/keyHex.js";
import {
  checkFileIntegrity,
  createExpoSqliteDriver,
  createOpenBackup,
  type ExpoDb,
} from "../../../src/platform/expoSqliteDriver.js";

const openDatabaseAsync = vi.hoisted(() => vi.fn());
vi.mock("expo-sqlite", () => ({ openDatabaseAsync }));

const KEY = checkedKeyHex("ab".repeat(32));
const PRAGMA = `PRAGMA key = "x'${KEY}'"`;

// Records each statement per connection, in order, so a test can see what each connection ran first.
function fakeDb(log: string[][], opts: { cipher?: boolean } = {}): ExpoDb {
  const conn: string[] = [];
  log.push(conn);
  const self: ExpoDb = {
    async execAsync(sql) {
      conn.push(sql);
    },
    async runAsync(sql) {
      conn.push(sql);
      return { changes: 1 };
    },
    async getAllAsync<T>(sql: string) {
      conn.push(sql);
      return (sql === "PRAGMA cipher_version" && opts.cipher === false ? [] : [{}]) as T[];
    },
    async closeAsync() {
      conn.push("close");
    },
    async withExclusiveTransactionAsync(task) {
      await task(fakeDb(log, opts));
    },
  };
  return self;
}

describe("expo sqlite driver", () => {
  it("keys the main connection before anything else", async () => {
    const log: string[][] = [];
    await createExpoSqliteDriver({ name: "x.db", keyHex: KEY, open: async () => fakeDb(log) });
    expect(log[0]?.[0]).toBe(PRAGMA);
    expect(log[0]).toContain("PRAGMA journal_mode = WAL");
  });

  it("takes the connection that Expo has for the file, or a new one when it is told so", async () => {
    openDatabaseAsync.mockImplementation(async () => fakeDb([]));
    await createExpoSqliteDriver({ name: "x.db", keyHex: KEY });
    await createExpoSqliteDriver({ name: "x.db", keyHex: KEY, newConnection: true });
    expect(openDatabaseAsync.mock.calls).toEqual([["x.db"], ["x.db", { useNewConnection: true }]]);
  });

  it("keys the exclusive transaction's own connection before the callback's first statement", async () => {
    const log: string[][] = [];
    const db = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => fakeDb(log),
    });
    await db.transaction(async (tx) => {
      await tx.run("INSERT INTO t VALUES (1)");
    });
    expect(log).toHaveLength(2);
    expect(log[1]).toEqual([PRAGMA, "INSERT INTO t VALUES (1)"]);
  });

  it("keys a fresh connection for every transaction", async () => {
    const log: string[][] = [];
    const db = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => fakeDb(log),
    });
    await db.transaction(async () => {});
    await db.transaction(async () => {});
    expect(log.slice(1).map((c) => c[0])).toEqual([PRAGMA, PRAGMA]);
  });

  it("rejects a key that is not 64 hex digits without opening anything", async () => {
    const log: string[][] = [];
    await expect(
      createExpoSqliteDriver({
        name: "x.db",
        // Only a cast gets an unchecked string past the type; the driver checks it again.
        keyHex: KEY.concat(`"; DROP`) as DatabaseKeyHex,
        open: async () => fakeDb(log),
      }),
    ).rejects.toThrow(/64 hex/);
    expect(log).toHaveLength(0);
  });

  it("refuses a build without SQLCipher and closes the connection", async () => {
    const log: string[][] = [];
    await expect(
      createExpoSqliteDriver({
        name: "x.db",
        keyHex: KEY,
        open: async () => fakeDb(log, { cipher: false }),
      }),
    ).rejects.toThrow(/SQLCipher/);
    expect(log[0]?.at(-1)).toBe("close");
  });

  it("throws when the exclusive transaction returns without running its task", async () => {
    const log: string[][] = [];
    const db = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => ({ ...fakeDb(log), withExclusiveTransactionAsync: async () => undefined }),
    });
    await expect(db.transaction(async () => 7)).rejects.toThrow("transaction did not run");
  });

  it("returns the callback's value and passes its error on", async () => {
    const log: string[][] = [];
    const db = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => fakeDb(log),
    });
    expect(await db.transaction(async () => 7)).toBe(7);
    await expect(
      db.transaction(async () => {
        throw new Error("boom");
      }),
    ).rejects.toThrow("boom");
  });

  it("runs overlapping transactions one after the other", async () => {
    const log: string[][] = [];
    const db = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => fakeDb(log),
    });
    const order: string[] = [];
    const slow = db.transaction(async () => {
      order.push("a start");
      await new Promise((r) => setTimeout(r, 10));
      order.push("a end");
    });
    const fast = db.transaction(async () => {
      order.push("b start");
    });
    await Promise.all([slow, fast]);
    expect(order).toEqual(["a start", "a end", "b start"]);
  });

  it("keeps running transactions after one fails", async () => {
    const log: string[][] = [];
    const db = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => fakeDb(log),
    });
    await expect(
      db.transaction(async () => {
        throw new Error("boom");
      }),
    ).rejects.toThrow("boom");
    expect(await db.transaction(async () => "next")).toBe("next");
  });

  it("closes the connection and passes the error on when the key is wrong", async () => {
    const log: string[][] = [];
    const wrongKey = async () => {
      const db = fakeDb(log);
      db.getAllAsync = async <T>(sql: string) => {
        if (sql.startsWith("SELECT")) throw new Error("file is not a database");
        return [{}] as T[];
      };
      return db;
    };
    const err = await createExpoSqliteDriver({ name: "x.db", keyHex: KEY, open: wrongKey }).catch(
      (e) => e,
    );
    expect(err).toBeInstanceOf(NotADatabaseError);
    expect(err.message).toBe("file is not a database");
    expect(err.cause.message).toBe("file is not a database");
    expect(log[0]?.at(-1)).toBe("close");
  });

  it("passes on as itself a failure that is not a wrong key", async () => {
    const log: string[][] = [];
    const busy = new Error("database is locked");
    const locked = async () => {
      const db = fakeDb(log);
      db.getAllAsync = async <T>(sql: string) => {
        if (sql.startsWith("SELECT")) throw busy;
        return [{}] as T[];
      };
      return db;
    };
    await expect(createExpoSqliteDriver({ name: "x.db", keyHex: KEY, open: locked })).rejects.toBe(
      busy,
    );
  });
});

describe("expo sqlite driver export", () => {
  // Records statements with their bound parameters on one connection.
  function exportDb(opts: { fails?: Record<string, Error>; versionRows?: object[] } = {}) {
    const calls: { sql: string; params?: unknown[] }[] = [];
    const db = fakeDb([]);
    // `fails` is keyed by how a statement starts.
    const record = (sql: string, params?: unknown[]) => {
      calls.push(params ? { sql, params } : { sql });
      const failure = Object.entries(opts.fails ?? {}).find(([start]) => sql.startsWith(start));
      if (failure) throw failure[1];
    };
    const wrapped: ExpoDb = {
      ...db,
      async execAsync(sql) {
        // A detach answers later, as the real one does, so one that is not awaited is seen.
        if (sql.startsWith("DETACH")) await new Promise((r) => setTimeout(r, 0));
        record(sql);
      },
      async runAsync(sql, params) {
        record(sql, params);
        return { changes: 0 };
      },
      async getAllAsync<T>(sql: string, params: unknown[]) {
        record(sql, params);
        if (!sql.includes("user_version")) return [{}] as T[];
        return (opts.versionRows ?? [{ user_version: 1 }]) as T[];
      },
    };
    return { calls, wrapped };
  }

  it("binds the path and the passphrase, so a quote in it cannot reach the statement", async () => {
    const { calls, wrapped } = exportDb();
    const driver = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => wrapped,
    });
    calls.length = 0;
    await driver.exportTo("/cache/b.db", "pa'ss");
    const attach = calls.find((c) => c.sql.startsWith("ATTACH"));
    expect(attach).toEqual({
      sql: "ATTACH DATABASE ? AS backup KEY ?",
      params: ["/cache/b.db", "pa'ss"],
    });
    expect(calls.map((c) => c.sql).join("\n")).not.toContain("pa'ss");
    expect(calls.map((c) => c.sql)).toContain("PRAGMA backup.user_version = 1");
  });

  it("writes an unencrypted copy with an empty key", async () => {
    const { calls, wrapped } = exportDb();
    const driver = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => wrapped,
    });
    calls.length = 0;
    await driver.exportTo("/cache/b.db", null);
    expect(calls.find((c) => c.sql.startsWith("ATTACH"))?.params).toEqual(["/cache/b.db", ""]);
  });

  type Opens = (db: ExpoDb) => Promise<{ exportTo(path: string, key: null): Promise<void> }>;

  // Both callers of the export: the live database, and an attached backup.
  const EXPORTERS = [
    [
      "the driver",
      "main",
      "backup",
      async (db: ExpoDb) =>
        createExpoSqliteDriver({ name: "x.db", keyHex: KEY, open: async () => db }),
    ],
    [
      "an opened backup",
      "backup",
      "out",
      async (db: ExpoDb) => createOpenBackup(async () => db)("/b", "k"),
    ],
  ] as const;

  const STAGES = [
    ["reading the version", "PRAGMA main.user_version", "PRAGMA backup.user_version"],
    ["copying", "SELECT sqlcipher_export", "SELECT sqlcipher_export"],
    ["writing the version", "PRAGMA backup.user_version =", "PRAGMA out.user_version ="],
  ] as const;

  async function exportError(opens: Opens, opts: Parameters<typeof exportDb>[0]) {
    const { calls, wrapped } = exportDb(opts);
    const source = await opens(wrapped);
    calls.length = 0;
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    try {
      const error = await source.exportTo("/cache/c.db", null).then(
        () => undefined,
        (e: unknown) => e,
      );
      return { error, sent: calls.map((c) => c.sql), warned: [...warn.mock.calls] };
    } finally {
      warn.mockRestore();
    }
  }

  const detachFails = () => ({ DETACH: new TypeError("cannot detach /data/x") });
  const DETACH_LOG = [["crossfog: database detach failed", "TypeError"]];

  describe.each(EXPORTERS)("by %s", (_, from, to, opens: Opens) => {
    const detach = `DETACH DATABASE ${to}`;
    const version = `PRAGMA ${from}.user_version`;

    it.each(STAGES)("hands on the error of %s and detaches", async (_, live, attached) => {
      const boom = new Error("boom");
      const statement = from === "main" ? live : attached;
      const { error, sent, warned } = await exportError(opens, { fails: { [statement]: boom } });
      expect(error).toBe(boom);
      expect(sent.at(-1)).toBe(detach);
      expect(warned).toEqual([]);
    });

    it.each(STAGES)(
      "hands on the error of %s when the detach fails too, and logs the detach by class",
      async (_, live, attached) => {
        const boom = new Error("boom");
        const statement = from === "main" ? live : attached;
        const { error, warned } = await exportError(opens, {
          fails: { [statement]: boom, ...detachFails() },
        });
        expect(error).toBe(boom);
        expect(warned).toEqual(DETACH_LOG);
      },
    );

    it("fails when only the detach fails", async () => {
      const fails = detachFails();
      const { error, sent, warned } = await exportError(opens, { fails });
      expect(error).toBe(fails.DETACH);
      expect(sent.at(-1)).toBe(detach);
      expect(warned).toEqual([]);
    });

    it("sends no detach when the attach fails", async () => {
      const boom = new Error("boom");
      // Opening a backup attaches too, so only the export's own attach fails.
      const statement = `ATTACH DATABASE ? AS ${to}`;
      const { calls, wrapped } = exportDb();
      const source = await opens({
        ...wrapped,
        async runAsync(sql, params) {
          if (sql.startsWith(statement)) throw boom;
          return wrapped.runAsync(sql, params);
        },
      });
      calls.length = 0;
      await expect(source.exportTo("/cache/c.db", null)).rejects.toBe(boom);
      expect(calls).toEqual([]);
    });

    it.each([
      ["a missing user_version row", []],
      ["a user_version row without a number", [{}]],
    ])("fails on %s, before it copies", async (_, versionRows) => {
      const { error, sent } = await exportError(opens, { versionRows });
      expect((error as Error).message).toBe("no user_version");
      expect(sent).toEqual([expect.stringMatching(/^ATTACH/), version, detach]);
    });

    it("says the row is missing when the detach fails too", async () => {
      const { error, warned } = await exportError(opens, {
        versionRows: [],
        fails: detachFails(),
      });
      expect((error as Error).message).toBe("no user_version");
      expect(warned).toEqual(DETACH_LOG);
    });
  });

  it.each([
    ["a wrong key", "Error code 26: file is not a database", "NotADatabaseError"],
    ["another failure", "disk I/O error", "Error"],
  ])(
    "keeps the error of %s when the close of a backup fails, and logs the close by class",
    async (_, message, name) => {
      const failure = new Error(message);
      const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
      try {
        const open = createOpenBackup(async () => ({
          ...fakeDb([]),
          async runAsync() {
            throw failure;
          },
          async closeAsync() {
            throw new RangeError("cannot close /data/x");
          },
        }));
        const error = await open("/cache/b.db", "k").catch((e: unknown) => e as Error);
        expect(error).toHaveProperty("name", name);
        // A wrong key is renamed, and the open's error is its cause.
        expect(name === "Error" ? error : (error as Error).cause).toBe(failure);
        expect(warn.mock.calls).toEqual([["crossfog: database close failed", "RangeError"]]);
      } finally {
        warn.mockRestore();
      }
    },
  );

  it("keeps the error of a failed open when the close fails too, and logs the close by class", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    const busy = new Error("database is locked");
    try {
      const open = async () => ({
        ...fakeDb([]),
        async execAsync() {
          throw busy;
        },
        async closeAsync() {
          throw new RangeError("cannot close /data/x");
        },
      });
      await expect(createExpoSqliteDriver({ name: "x.db", keyHex: KEY, open })).rejects.toBe(busy);
      expect(warn.mock.calls).toEqual([["crossfog: database close failed", "RangeError"]]);
    } finally {
      warn.mockRestore();
    }
  });

  it("maps SQLite's 'not a database' to NotADatabaseError and closes the connection", async () => {
    const closed: string[] = [];
    const open = createOpenBackup(async () => ({
      ...fakeDb([]),
      async runAsync() {
        return { changes: 0 };
      },
      async getAllAsync() {
        throw new Error("Error code 26: file is not a database");
      },
      async closeAsync() {
        closed.push("close");
      },
    }));
    await expect(open("/cache/b.db", "wrong")).rejects.toBeInstanceOf(NotADatabaseError);
    expect(closed).toEqual(["close"]);
  });

  it("lets any other failure through unchanged", async () => {
    const open = createOpenBackup(async () => ({
      ...fakeDb([]),
      async runAsync() {
        throw new Error("disk I/O error");
      },
    }));
    await expect(open("/cache/b.db", null)).rejects.toThrow("disk I/O error");
  });
});

// A main connection that refuses any call while an exclusive transaction is open, as the real
// one can ("database is locked"); the transaction's own connection never refuses.
function lockingDb(events: string[], gate: { open: boolean; closed?: boolean }): ExpoDb {
  const refuse = (what: string) => {
    if (gate.closed) throw new Error(`database is closed: ${what}`);
    if (gate.open) throw new Error(`database is locked: ${what}`);
    events.push(what);
  };
  return {
    async execAsync(sql) {
      refuse(sql);
    },
    async runAsync(sql) {
      // A slow statement, so a test can see the next one wait for it.
      if (sql === "SLOW") await new Promise((r) => setTimeout(r, 10));
      refuse(sql);
      return { changes: 1 };
    },
    async getAllAsync<T>(sql: string) {
      refuse(sql);
      return (sql.includes("user_version") ? [{ user_version: 1 }] : [{}]) as T[];
    },
    async closeAsync() {
      // Closing takes a moment, as the real one does; the connection is unusable once it ends.
      await new Promise((r) => setTimeout(r, 10));
      gate.closed = true;
      events.push("close");
    },
    async withExclusiveTransactionAsync(task) {
      gate.open = true;
      events.push("begin");
      try {
        await task({
          async execAsync(sql) {
            events.push(`tx ${sql}`);
          },
          async runAsync(sql) {
            events.push(`tx ${sql}`);
            return { changes: 1 };
          },
          async getAllAsync<T>(sql: string) {
            events.push(`tx ${sql}`);
            return [] as T[];
          },
          async closeAsync() {},
          async withExclusiveTransactionAsync() {},
        });
      } finally {
        gate.open = false;
        events.push("commit");
      }
    },
  };
}

describe("expo sqlite driver plain queries beside a transaction", () => {
  async function setup() {
    const events: string[] = [];
    const gate = { open: false };
    const db = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => lockingDb(events, gate),
    });
    events.length = 0;
    return { db, events };
  }

  it("holds run, all and exec issued mid-transaction until it has committed", async () => {
    const { db, events } = await setup();
    const waiting: Promise<unknown>[] = [];
    await db.transaction(async (t) => {
      await t.run("INSERT 1");
      // The transaction is open here: unqueued, each of these would hit the lock.
      waiting.push(db.run("RUN", [1]), db.all("ALL", [2]), db.exec("EXEC"));
      await new Promise((r) => setTimeout(r, 10));
      await t.run("INSERT 2");
    });
    await expect(Promise.all(waiting)).resolves.toEqual([{ changes: 1 }, [{}], undefined]);
    expect(events).toEqual([
      "begin",
      `tx ${PRAGMA}`,
      "tx INSERT 1",
      "tx INSERT 2",
      "commit",
      "RUN",
      "ALL",
      "EXEC",
    ]);
  });

  it("lets a plain query issued first finish before the transaction begins", async () => {
    const { db, events } = await setup();
    await Promise.all([db.run("SLOW"), db.transaction(async () => {})]);
    expect(events.slice(0, 2)).toEqual(["SLOW", "begin"]);
  });

  it("holds an export issued mid-transaction until it has committed", async () => {
    const { db, events } = await setup();
    let exported: Promise<void> | undefined;
    await db.transaction(async () => {
      exported = db.exportTo("/p", null);
      await new Promise((r) => setTimeout(r, 10));
    });
    await exported;
    expect(events.indexOf("commit")).toBeLessThan(
      events.indexOf("ATTACH DATABASE ? AS backup KEY ?"),
    );
  });

  it("rejects the caller of a failing plain query and serves the next one", async () => {
    const events: string[] = [];
    const db = await createExpoSqliteDriver({
      name: "x.db",
      keyHex: KEY,
      open: async () => {
        const inner = lockingDb(events, { open: false });
        return {
          ...inner,
          runAsync: async (sql, params) => {
            if (sql === "BAD") throw new Error("bad sql");
            return inner.runAsync(sql, params);
          },
        };
      },
    });
    await expect(db.run("BAD")).rejects.toThrow("bad sql");
    await expect(db.run("GOOD")).resolves.toEqual({ changes: 1 });
    await expect(db.transaction(async () => 7)).resolves.toBe(7);
  });

  it("keeps serving plain queries after a transaction fails", async () => {
    const { db, events } = await setup();
    const failing = db.transaction(async () => {
      throw new Error("boom");
    });
    const after = db.all("AFTER");
    await expect(failing).rejects.toThrow("boom");
    await after;
    expect(events.at(-1)).toBe("AFTER");
  });

  it("runs the callback's own queries on the transaction connection, not the queue", async () => {
    const { db, events } = await setup();
    await db.transaction(async (tx) => {
      await tx.exec("A");
      await tx.all("B");
      await tx.run("C");
    });
    expect(events).toEqual(["begin", `tx ${PRAGMA}`, "tx A", "tx B", "tx C", "commit"]);
  });

  it("waits for queued plain queries before closing", async () => {
    const { db, events } = await setup();
    const run = db.run("SLOW");
    await db.close();
    await run;
    expect(events).toEqual(["SLOW", "close"]);
  });

  it("waits for a running transaction before closing", async () => {
    const { db, events } = await setup();
    let closing: Promise<void> | undefined;
    await db.transaction(async (tx) => {
      closing = db.close();
      // Longer than the fake's close takes.
      await new Promise((r) => setTimeout(r, 30));
      await tx.run("INSERT");
    });
    await closing;
    expect(events).toEqual(["begin", `tx ${PRAGMA}`, "tx INSERT", "commit", "close"]);
  });

  it("rejects a query made after close instead of running it on the closing database", async () => {
    const { db, events } = await setup();
    const closing = db.close();
    const late = db.run("LATE");
    await expect(late).rejects.toThrow(/closed/);
    await closing;
    expect(events).toEqual(["close"]);
  });
});

// Answers each statement by its text; an Error value is thrown. A close that fails is `closeFails`.
function checkDb(
  answers: Record<string, unknown[] | Error>,
  log: string[] = [],
  closeFails?: Error,
): ExpoDb {
  const unused = async () => {
    throw new Error("not used by the check");
  };
  return {
    async execAsync(sql) {
      log.push(sql);
      const answer = answers[sql];
      if (answer instanceof Error) throw answer;
    },
    async getAllAsync<T>(sql: string) {
      log.push(sql);
      const answer = answers[sql] ?? [];
      if (answer instanceof Error) throw answer;
      return answer as T[];
    },
    async closeAsync() {
      log.push("close");
      if (closeFails) throw closeFails;
    },
    runAsync: unused,
    withExclusiveTransactionAsync: unused,
  };
}

describe("checkFileIntegrity", () => {
  const OK = [{ integrity_check: "ok" }];
  const CIC = "PRAGMA cipher_integrity_check";
  const page = (n: string) => ({ cipher_integrity_check: n });
  const check = (
    answers: Record<string, unknown[] | Error>,
    log: string[] = [],
    closeFails?: Error,
  ) =>
    checkFileIntegrity({
      name: "x.db",
      keyHex: KEY,
      open: async () => checkDb(answers, log, closeFails),
    });

  it("keys the connection first, asks nothing but the two checks and closes it", async () => {
    const log: string[] = [];
    await check({ "PRAGMA integrity_check": OK }, log);
    expect(log).toEqual([PRAGMA, CIC, "PRAGMA integrity_check", "close"]);
  });

  it("calls a file intact when no page fails and integrity_check says ok", async () => {
    await expect(check({ "PRAGMA integrity_check": OK })).resolves.toBe("intact");
  });

  it("calls a file damaged when SQLCipher names a page, without asking SQLite, and closes", async () => {
    const log: string[] = [];
    const rows = [page("HMAC verification failed for page 41")];
    await expect(check({ [CIC]: rows }, log)).resolves.toBe("damaged");
    expect(log).not.toContain("PRAGMA integrity_check");
    expect(log.at(-1)).toBe("close");
  });

  it("calls a file damaged when a page has the wrong size (a file cut inside a page)", async () => {
    const rows = [page("page 101 has an invalid size of 1000 bytes (expected 4096 bytes)")];
    await expect(check({ [CIC]: rows })).resolves.toBe("damaged");
  });

  it("calls a file damaged when it is shorter than its header says, without asking integrity_check", async () => {
    const log: string[] = [];
    await expect(
      checkFileIntegrity({
        name: "x.db",
        keyHex: KEY,
        open: async () => checkDb({}, log),
        isShort: async () => true,
      }),
    ).resolves.toBe("damaged");
    expect(log).not.toContain("PRAGMA integrity_check");
    expect(log.at(-1)).toBe("close");
  });

  it("goes on to integrity_check when the file is not short or its header cannot be read", async () => {
    for (const isShort of [async () => false, async () => null]) {
      await expect(
        checkFileIntegrity({
          name: "x.db",
          keyHex: KEY,
          open: async () => checkDb({ "PRAGMA integrity_check": OK }, []),
          isShort,
        }),
      ).resolves.toBe("intact");
    }
  });

  it("gives no verdict, and closes, when asking whether the file is short throws", async () => {
    const log: string[] = [];
    await expect(
      checkFileIntegrity({
        name: "x.db",
        keyHex: KEY,
        open: async () => checkDb({}, log),
        isShort: async () => {
          throw new Error("cannot read the file");
        },
      }),
    ).rejects.toThrow("cannot read the file");
    expect(log.at(-1)).toBe("close");
  });

  it("calls a file damaged when integrity_check reports a problem instead of ok", async () => {
    const report = [{ integrity_check: "*** in database main ***\nTree 2 page 201: bad" }];
    await expect(check({ "PRAGMA integrity_check": report })).resolves.toBe("damaged");
    await expect(check({ "PRAGMA integrity_check": [] })).resolves.toBe("damaged");
    await expect(
      check({ "PRAGMA integrity_check": [{ integrity_check: "ok" }, { integrity_check: "ok" }] }),
    ).resolves.toBe("damaged");
  });

  it("gives no verdict when page 1 fails, which a wrong key shows as every page failing", async () => {
    const everyPage = [
      page("HMAC verification failed for page 1"),
      page("HMAC verification failed for page 2"),
    ];
    const log: string[] = [];
    await expect(check({ [CIC]: everyPage }, log)).rejects.toBeInstanceOf(NotADatabaseError);
    expect(log).not.toContain("PRAGMA integrity_check");
    expect(log.at(-1)).toBe("close");
  });

  it.each([
    "error reading 4096 bytes from file page 7 at offset 24576",
    "unable to derive keys",
    "HMAC operation failed for page 7",
    "failed to determine file size",
    "(OOM)",
  ])(
    "gives no verdict when SQLCipher answers with a row that is not a page report (%s)",
    async (row) => {
      const log: string[] = [];
      await expect(check({ [CIC]: [page(row)] }, log)).rejects.toThrow("not a page report");
      expect(log.at(-1)).toBe("close");
    },
  );

  it.each([
    "Tree 2 page 7: unable to get the page. error code=10",
    "Tree 2 page 7: unable to get the page. error code=266",
    "Tree 2 page 7: unable to get the page. error code=522",
    "Failed to read ptrmap key=7",
  ])("gives no verdict when integrity_check reports a read fault (%s)", async (row) => {
    const log: string[] = [];
    await expect(
      check({ "PRAGMA integrity_check": [{ integrity_check: row }] }, log),
    ).rejects.toThrow("could not read a page");
    expect(log.at(-1)).toBe("close");
  });

  it("gives no verdict when the read fault sits inside one row of newline-joined messages", async () => {
    // SQLite returns integrity_check's messages as one row, prefixed, so a pattern anchored to the start or the end
    // of the row would miss a fault that has messages on both sides of it.
    const row = [
      "*** in database main ***",
      "Tree 2 page 5: btreeInitPage() returns error code 11",
      "Tree 2 page 7: unable to get the page. error code=266",
      "Page 9: never used",
    ].join("\n");
    const log: string[] = [];
    await expect(
      check({ "PRAGMA integrity_check": [{ integrity_check: row }] }, log),
    ).rejects.toThrow("could not read a page");
    expect(log.at(-1)).toBe("close");
  });

  it("still calls the file damaged when a newline-joined row has corruption (code 11) and no read fault", async () => {
    const row = [
      "*** in database main ***",
      "Tree 2 page 5: btreeInitPage() returns error code 11",
      "Tree 2 page 7: unable to get the page. error code=11",
      "Page 9: never used",
    ].join("\n");
    await expect(check({ "PRAGMA integrity_check": [{ integrity_check: row }] })).resolves.toBe(
      "damaged",
    );
  });

  it("still calls the file damaged when integrity_check cannot get a page because it is corrupt (code 11)", async () => {
    const row = "Tree 2 page 7: unable to get the page. error code=11";
    await expect(check({ "PRAGMA integrity_check": [{ integrity_check: row }] })).resolves.toBe(
      "damaged",
    );
  });

  it("gives no verdict, and closes, when integrity_check throws", async () => {
    const log: string[] = [];
    const cut = new Error("Error code 11: database disk image is malformed");
    await expect(check({ "PRAGMA integrity_check": cut }, log)).rejects.toThrow("malformed");
    expect(log.at(-1)).toBe("close");
  });

  it.each([
    ["cipher_integrity_check", CIC],
    ["the key statement", PRAGMA],
  ])("closes when %s throws", async (_, statement) => {
    const log: string[] = [];
    await expect(check({ [statement]: new Error("boom") }, log)).rejects.toThrow("boom");
    expect(log.at(-1)).toBe("close");
  });

  it.each(["10", "12", "100", "199"])(
    "calls a file damaged when only page %s fails its HMAC, not taking it for page 1",
    async (n) => {
      const rows = [page(`HMAC verification failed for page ${n}`)];
      await expect(check({ [CIC]: rows })).resolves.toBe("damaged");
    },
  );

  it("gives no verdict when a page report comes with a row that is not one", async () => {
    const rows = [
      page("HMAC verification failed for page 41"),
      page("error reading 4096 bytes from file page 7 at offset 24576"),
    ];
    await expect(check({ [CIC]: rows })).rejects.toThrow("not a page report");
  });

  it("keeps the verdict when the close fails, and logs only the error class", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    try {
      const rows = [page("HMAC verification failed for page 41")];
      const closeFails = new RangeError("cannot close /data/x");
      await expect(check({ [CIC]: rows }, [], closeFails)).resolves.toBe("damaged");
      expect(warn).toHaveBeenCalledWith("crossfog: database close failed", "RangeError");
      expect(JSON.stringify(warn.mock.calls)).not.toContain("/data/x");
    } finally {
      warn.mockRestore();
    }
  });

  it("opens a new connection of its own by default, not the cached one of a failed open", async () => {
    vi.resetModules();
    const calls: unknown[][] = [];
    vi.doMock("expo-sqlite", () => ({
      openDatabaseAsync: async (...args: unknown[]) => {
        calls.push(args);
        return checkDb({ "PRAGMA integrity_check": OK });
      },
    }));
    try {
      const fresh = await import("../../../src/platform/expoSqliteDriver.js");
      await fresh.checkFileIntegrity({ name: "x.db", keyHex: KEY });
      expect(calls).toEqual([["x.db", { useNewConnection: true }]]);
    } finally {
      vi.doUnmock("expo-sqlite");
    }
  });

  it("refuses a key that is not 64 hex digits before it opens anything", async () => {
    let opened = false;
    await expect(
      checkFileIntegrity({
        name: "x.db",
        keyHex: "zz" as DatabaseKeyHex,
        open: async () => {
          opened = true;
          return checkDb({});
        },
      }),
    ).rejects.toThrow("64 hex digits");
    expect(opened).toBe(false);
  });
});
