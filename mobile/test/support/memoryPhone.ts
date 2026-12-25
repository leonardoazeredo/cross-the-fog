import type { AttachedBackup, SqlDriver, SqlTx } from "../../src/db/driver.js";

/**
 * What can go wrong at one call. `wrong` is a look that finds nothing where a file is, also the one a delete begins with;
 * `part` and `copy` are moves that die in a fallback that copies and then deletes; `throws` is any call that fails; and
 * `lost` is a key that is there and is said to be gone.
 */
export type Fault = "wrong" | "throws" | "part" | "copy" | "lost";

/** One call that reached the phone. */
export interface Step {
  call: string;
  /** The faults that would make a difference here. */
  faults: Fault[];
  /** The phone before the call, as JSON: what is left of it when the process is killed there. */
  before: string;
}

export type Plan = ReadonlyArray<{ at: number; fault: Fault }>;

/** A database file: `of` says whose history it is, `mark` is its `application_id`. */
export interface DbFile {
  of: string;
  walks: string[];
  mark: number;
  key: string;
  /** Holds only a part of its pages, which the full check finds. */
  part?: true;
}

/** A `-wal`: rows that are not in the file yet. It is of use only to the file it was written for. */
export interface Log {
  log: string;
  walks: string[];
  mark?: number;
}

export interface PhoneState {
  disk: Record<string, DbFile | Log>;
  /** Walks the watch has handed over so far. */
  arrived: string[];
  /** Those of them that wait in the staging area. */
  waiting: string[];
  /** What the owner was told of each restore, by the history it brought; one that was killed told nothing. */
  told: Record<string, "nothing" | "done" | "failed">;
  /** The texts whose OK the owner has pressed, each with the last restore before that. */
  read?: Record<string, string | undefined>;
  /** The device key; null when the Keystore has none that works. */
  key: string | null;
}

/** How a history file behaves when it is opened and when it is checked in full. */
export interface Behaviour {
  /** False for an open that fails and says nothing of the file. */
  opens: boolean | "not a database";
  verdict: "intact" | "damaged" | "unknown";
  /** Where rows can still be read when the file is damaged; nowhere when this is left out. */
  rows?: "in its tables" | "in its indexes" | "in both";
}

const isLog = (f: DbFile | Log): f is Log => "log" in f;

/**
 * The SQLite folder, the waiting walks and the key of a phone, in memory. The file calls behave as Expo's Android code
 * does (`FileSystemPath.kt`, `CopyMoveStrategy.kt`): a look can answer "no" for a file that is there, or throw; `delete`
 * throws for a file it does not find; and a move looks at the target itself, so a wrong look there replaces it. Every
 * call is a numbered step, and `plan` says which one goes wrong and how.
 */
export class MemoryPhone {
  readonly steps: Step[] = [];
  /** Files that were moved or deleted while a connection had them open. */
  readonly touchedWhileOpen: string[] = [];
  behaviour: (of: string, name: string) => Behaviour = () => ({ opens: true, verdict: "intact" });
  private plan: Plan = [];
  private readonly connections = new Set<DbFile>();
  private readonly refused = new Set<string>();

  constructor(readonly state: PhoneState) {}

  /** Counts from here on: the steps before it are not part of the test. */
  arm(plan: Plan): void {
    this.steps.length = 0;
    this.plan = plan;
  }

  private step(call: string, faults: Fault[] = []): Fault | undefined {
    const at = this.steps.length;
    const now = JSON.stringify(this.state);
    const last = this.steps.at(-1)?.before;
    // One string for as long as nothing changes, since a test keeps the steps of many runs.
    this.steps.push({ call, faults, before: now === last ? last : now });
    return this.plan.find((p) => p.at === at)?.fault;
  }

  private notOpen(name: string): void {
    const file = this.state.disk[name];
    if (file && !isLog(file) && this.connections.has(file)) this.touchedWhileOpen.push(name);
  }

  exists(name: string): boolean {
    const there = name in this.state.disk;
    const fault = this.step(`look ${name}`, there ? ["wrong", "throws"] : ["throws"]);
    if (fault === "throws") throw new Error("the look failed");
    return there && fault !== "wrong";
  }

  delete(name: string): void {
    const there = name in this.state.disk;
    // Expo looks first. A wrong look there spoils one call; a delete that is refused is refused again.
    const fault = this.step(
      `delete ${name}`,
      there && !this.refused.has(name) ? ["wrong", "throws"] : [],
    );
    if (fault === "throws") this.refused.add(name);
    if (!there || fault || this.refused.has(name)) throw new Error("not deleted");
    this.notOpen(name);
    delete this.state.disk[name];
  }

  /** `copies` is a move that falls back to a copy and a delete where a rename does not work. */
  move(from: string, to: string, copies = false): void {
    const { disk } = this.state;
    const file = disk[from];
    const taken = to in disk;
    const fault = this.step(
      `move ${from} to ${to}`,
      file === undefined
        ? []
        : taken
          ? copies
            ? ["wrong"]
            : []
          : copies
            ? ["throws", "part", "copy"]
            : ["throws"],
    );
    if (taken && fault !== "wrong") throw new Error("the destination already exists");
    if (file === undefined || fault === "throws") throw new Error("not moved");
    this.notOpen(from);
    if (fault === "part" || fault === "copy") {
      const copy = structuredClone(file);
      if (fault === "part") {
        copy.walks = [];
        if (!isLog(copy)) copy.part = true;
      }
      disk[to] = copy;
      throw new Error("not moved");
    }
    this.notOpen(to);
    disk[to] = file;
    delete disk[from];
  }

  /** The history in a file, with the rows of its own log. */
  read(name: string): DbFile | undefined {
    const file = this.state.disk[name];
    if (!file || isLog(file)) return undefined;
    const log = this.state.disk[`${name}-wal`];
    if (!log || !isLog(log) || log.log !== file.of) return file;
    return {
      ...file,
      walks: [...new Set([...file.walks, ...log.walks])],
      mark: log.mark ?? file.mark,
    };
  }

  /** What the key and the log say of a file, before anything is read from it. */
  private opensWith(name: string, key: string): boolean {
    const file = this.state.disk[name];
    const log = this.state.disk[`${name}-wal`];
    if (!file || isLog(file) || file.key !== key) return false;
    // SQLCipher finds that the pages of another file's log do not belong here.
    return !log || !isLog(log) || log.log === file.of;
  }

  open(name: string, key: string, notADatabase: () => Error): SqlDriver {
    const { disk } = this.state;
    const wal = `${name}-wal`;
    if (this.step(`open ${name}`, ["throws"])) throw new Error("Error code 14: unable to open");
    if (!(name in disk)) {
      // SQLite drops a log it finds beside an empty file.
      delete disk[wal];
      disk[name] = { of: "made", walks: [], mark: 0, key };
    }
    if (!this.opensWith(name, key)) throw notADatabase();
    const file = disk[name] as DbFile;
    const { opens } = this.behaviour(file.of, name);
    if (opens === "not a database") throw notADatabase();
    if (!opens) throw new Error("Error code 1: SQL logic error");
    Object.assign(file, this.read(name));
    delete disk[wal];
    this.connections.add(file);

    const commit = (change: { walk?: string; mark?: number }) => {
      if (this.step(`write ${name}`, ["throws"])) throw new Error("Error code 13: disk is full");
      const before = disk[wal] as Log | undefined;
      const mark = change.mark ?? before?.mark;
      disk[wal] = {
        log: file.of,
        walks: [...(before?.walks ?? []), ...(change.walk === undefined ? [] : [change.walk])],
        ...(mark === undefined ? {} : { mark }),
      };
    };
    const seen = (): DbFile => this.read(name) ?? file;
    // SQLCipher gives a connection up for good once a page that it reads does not verify; another one still works.
    const connection = (): SqlTx => {
      let givenUp = false;
      const usable = () => {
        if (givenUp) throw new Error("Error code 1: SQL logic error");
      };
      return {
        exec: async (sql) => {
          usable();
          const mark = /^PRAGMA application_id = (\d+)$/.exec(sql)?.[1];
          commit(mark === undefined ? {} : { mark: Number(mark) });
        },
        run: async (sql, params = []) => {
          usable();
          const walk = /^INSERT INTO activities/.test(sql) ? String(params[0]) : undefined;
          if (walk !== undefined && seen().walks.includes(walk)) return { changes: 0 };
          commit(walk === undefined ? {} : { walk });
          return { changes: 1 };
        },
        all: async <T>(sql: string) => {
          usable();
          const header = /user_version|application_id/.exec(sql)?.[0];
          const from = /NOT INDEXED/.test(sql)
            ? "in its tables"
            : /ORDER BY id/.test(sql)
              ? "in its indexes"
              : "of it all";
          if (this.step(`read ${header ?? from} in ${name}`, ["throws"])) {
            throw new Error("Error code 10: disk I/O error");
          }
          if (header) return [{ user_version: 3, application_id: seen().mark }] as T[];
          const { verdict, rows } = this.behaviour(file.of, name);
          givenUp = verdict === "damaged" && rows !== "in both" && rows !== from;
          usable();
          const n = /activities/.test(sql) ? seen().walks.length : 0;
          return (/count/.test(sql) ? [{ n }] : Array(Math.min(n, 1)).fill({})) as T[];
        },
      };
    };
    return {
      ...connection(),
      transaction: (fn) => fn(connection()),
      exportTo: async () => {},
      close: async () => {
        if (!this.connections.has(file)) throw new Error("closed already");
        const fault = this.step(`close ${name}`, ["throws"]);
        this.connections.delete(file);
        // What the log holds goes into the file at a close, and stays in the log when that fails.
        if (fault) throw new Error("Error code 5: database is locked");
        Object.assign(file, seen());
        delete disk[wal];
      },
    };
  }

  /** The full check; it opens the file as SQLite does, with none of the looks above. */
  check(name: string, key: string, notADatabase: () => Error): "intact" | "damaged" {
    if (this.step(`check ${name}`, ["throws"])) throw new Error("a page could not be read");
    if (!this.opensWith(name, key)) throw notADatabase();
    const file = this.state.disk[name] as DbFile;
    const { verdict, opens } = this.behaviour(file.of, name);
    if (opens === "not a database") throw notADatabase();
    if (file.part) return "damaged";
    if (verdict === "unknown") throw new Error("a page could not be read");
    return verdict;
  }

  /** A backup with one walk, `in the backup of <of>`. */
  backup(of: string): AttachedBackup {
    const answers = (sql: string) => (/user_version/.test(sql) ? { user_version: 3 } : { n: 1 });
    return {
      exec: async () => {},
      run: async () => ({ changes: 0 }),
      all: async <T>(sql: string) => [(/routes/.test(sql) ? { n: 0 } : answers(sql)) as T],
      exportTo: async (path, key) => {
        const name = path.slice(path.lastIndexOf("/") + 1);
        const fault = this.step(`export ${name}`, ["throws"]);
        this.state.disk[name] = {
          of,
          walks: fault ? [] : [`in the backup of ${of}`],
          mark: 0,
          key: String(key).slice(2, -1),
          ...(fault ? { part: true } : {}),
        };
        if (fault) throw new Error("Error code 13: disk is full");
      },
      close: async () => {},
    };
  }

  release(walk: string): void {
    this.step("release a walk");
    this.state.waiting = this.state.waiting.filter((w) => w !== walk);
  }

  keyState(): "lost" | "existing" {
    if (this.step("look for the key", ["throws"])) throw new Error("the Keystore did not answer");
    return this.state.key === null ? "lost" : "existing";
  }

  /** The key, or why it was not read. */
  readKey(): { key: string } | "lost" | "unavailable" {
    const { key } = this.state;
    const fault = this.step("read the key", key === null ? ["throws"] : ["throws", "lost"]);
    if (fault === "throws") return "unavailable";
    return fault === "lost" || key === null ? "lost" : { key };
  }

  replaceKey(hex: string): void {
    if (this.step("replace the key", ["throws"])) throw new Error("the Keystore refused");
    this.state.key = hex;
  }

  /** As the native side: it refuses while a database file is there, by its own look. */
  resetKeys(names: string[]): void {
    if (this.step("reset the key", ["throws"])) throw new Error("the Keystore did not answer");
    if (names.some((n) => n in this.state.disk)) throw new Error("a database file exists");
    this.state.key = "ef".repeat(32);
  }
}

/** `expo-file-system` over the phone that `phone()` answers. */
export function memoryFileSystem(phone: () => MemoryPhone) {
  class Directory {
    readonly name: string;
    constructor(...parts: unknown[]) {
      this.name = String(parts.at(-1));
    }
  }
  class File {
    readonly name: string;
    constructor(...parts: unknown[]) {
      this.name = String(parts.at(-1));
    }
    get uri() {
      return `file:///SQLite/${this.name}`;
    }
    get exists() {
      return phone().exists(this.name);
    }
    delete() {
      phone().delete(this.name);
    }
    moveSync(to: File) {
      phone().move(this.name, to.name, true);
    }
    rename(to: string) {
      phone().move(this.name, to);
    }
  }
  return { Directory, File, Paths: { document: "doc", cache: "cache" } };
}
