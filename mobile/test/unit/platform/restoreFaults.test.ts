import { beforeAll, describe, expect, it, vi } from "vitest";
import { LIVE_DB, REPLACED_DB, RESTORING_DB } from "../../../src/backup/replace.js";
import type { HistoryDatabase } from "../../../src/db/openHistory.js";
import type { ParsedGpx } from "../../../src/history/gpx.js";
import {
  type Behaviour,
  type DbFile,
  type Fault,
  MemoryPhone,
  type PhoneState,
  type Plan,
  type Step,
} from "../../support/memoryPhone.js";

// Every step of a restore and of the start after it, over the shipped replace.ts, database.ts, replaceDatabase.ts,
// backupPlatform.ts, historyStores.ts and hand-off flow. Only what is native is stood in for: Expo's files, the
// SQLCipher driver and the keys.
const held = vi.hoisted(() => ({}) as { phone: MemoryPhone; notADatabase: () => Error });
vi.mock("expo-file-system", async () =>
  (await import("../../support/memoryPhone.js")).memoryFileSystem(() => held.phone),
);
vi.mock("expo-document-picker", () => ({}));
vi.mock("expo-crypto", () => ({ getRandomBytes: () => new Uint8Array(32) }));
vi.mock("../../../src/platform/platformModule.js", () => {
  class KeyLostError extends Error {}
  const state = async () => (held.phone.state.key === null ? "lost" : "existing");
  return {
    KeyLostError,
    keyPresence: state,
    keyState: state,
    getDatabaseKeyHex: async () => {
      if (held.phone.state.key === null) throw new KeyLostError();
      return held.phone.state.key;
    },
    resetKeys: async () => held.phone.resetKeys([LIVE_DB, REPLACED_DB]),
    replaceLostDatabaseKey: async (hex: string) => held.phone.replaceKey(hex),
    databaseFileIsShort: async () => null,
  };
});
vi.mock("../../../src/platform/expoSqliteDriver.js", () => {
  type Opts = { name: string; keyHex: string };
  return {
    createExpoSqliteDriver: async (o: Opts) => held.phone.open(o.name, o.keyHex, held.notADatabase),
    checkFileIntegrity: async (o: Opts) => held.phone.check(o.name, o.keyHex, held.notADatabase),
  };
});

const KEY = "ab".repeat(32);
const GONE = "11".repeat(32);
const WAL = (name: string) => `${name}-wal`;
const old = (over: Partial<DbFile> = {}): DbFile => ({
  of: "old",
  walks: ["an old walk"],
  mark: 0,
  key: KEY,
  ...over,
});
const oldLog = { log: "old", walks: ["a walk in the log"] };

interface Before {
  disk: PhoneState["disk"];
  /** The history was opened before the restore; without it the last start did not get that far. */
  opened: boolean;
  /** Also a start before the restore cannot open the old file. */
  oldFailsToOpen?: true;
  key?: null | undefined;
}

const BEFORE: Record<string, Before> = {
  "a history": { disk: { [LIVE_DB]: old() }, opened: true },
  "no history": { disk: {}, opened: true },
  "only the replaced copy": { disk: { [REPLACED_DB]: old() }, opened: false },
  "only the replaced copy, its log at the live name": {
    disk: { [REPLACED_DB]: old(), [WAL(LIVE_DB)]: oldLog },
    opened: false,
  },
  "only the replaced copy and its log": {
    disk: { [REPLACED_DB]: old(), [WAL(REPLACED_DB)]: oldLog },
    opened: false,
  },
  "a history with a log, which did not open": {
    disk: { [LIVE_DB]: old(), [WAL(LIVE_DB)]: oldLog },
    opened: false,
    oldFailsToOpen: true,
  },
  "an empty file that a start made beside the copy": {
    disk: { [LIVE_DB]: old({ of: "made", walks: [] }), [REPLACED_DB]: old() },
    opened: false,
  },
  "a file that never opens, and the history beside it": {
    disk: {
      [LIVE_DB]: old({ of: "stuck", walks: [] }),
      [REPLACED_DB]: old(),
      [WAL(REPLACED_DB)]: oldLog,
    },
    opened: true,
  },
  "a history whose key is lost": {
    disk: { [LIVE_DB]: old({ key: GONE }) },
    opened: true,
    key: null,
  },
};

const FINE: Behaviour = { opens: true, verdict: "intact" };
/** Nothing tells whether such a file will open one day. */
const STUCK: Behaviour = { opens: false, verdict: "unknown" };
/** The restored file, in the process of the restore and in the ones after it. */
const RESTORED: Record<string, { now: Behaviour; later: Behaviour }> = {
  "is fine": { now: FINE, later: FINE },
  "is damaged": {
    now: { opens: true, verdict: "damaged" },
    later: { opens: true, verdict: "damaged" },
  },
  "does not open at first": { now: { opens: false, verdict: "unknown" }, later: FINE },
  "never opens": {
    now: { opens: false, verdict: "damaged" },
    later: { opens: false, verdict: "damaged" },
  },
  "never opens, and cannot be checked": { now: STUCK, later: STUCK },
  "cannot be checked at first": { now: { opens: true, verdict: "unknown" }, later: FINE },
  "cannot be checked at first and is damaged": {
    now: { opens: true, verdict: "unknown" },
    later: { opens: true, verdict: "damaged" },
  },
};

interface Run {
  plan: Plan;
  steps: Step[];
  /** The phone after it, as JSON. */
  end: string;
  /** The history opened, in a start. */
  opens: boolean;
  /** What that start has to tell the owner. */
  notice?: string | undefined;
  /** It said that the key is lost, and not that the history did not open. */
  keyLost: boolean;
  touchedWhileOpen: string[];
}

/** What is kept of a run in which nothing failed. */
type Healthy = Pick<Run, "end" | "opens" | "notice" | "keyLost">;

const PARSED: ParsedGpx = {
  points: [],
  startedAt: "2026-03-01T08:00:00Z",
  endedAt: "2026-03-01T08:30:00Z",
  trackDistanceM: 1000,
  skippedPoints: 0,
};

/** The app's modules, loaded anew: a process starts with none of the state of the one before it. */
async function newProcess() {
  vi.resetModules();
  const { createDatabase } = await import("../../../src/platform/database.js");
  const { replaceDatabase } = await import("../../../src/platform/replaceDatabase.js");
  const { createHistoryStores } = await import("../../../src/platform/historyStores.js");
  const { createHandOffFlow } = await import("../../../src/flows/handOff.js");
  // Of the modules just loaded, or the code under test does not know the class.
  const { NotADatabaseError } = await import("../../../src/db/driver.js");
  held.notADatabase = () => new NotADatabaseError("file is not a database");
  const { phone } = held;
  const handOff = createHandOffFlow({
    link: {
      pendingActivities: async () =>
        phone.state.waiting.map((activityId) => ({ activityId, encoderVersion: "1" })),
      unreadableActivities: async () => 0,
      readActivity: async (activityId) => ({ activityId, encoderVersion: "1", gpx: "<gpx/>" }),
      release: async (id) => phone.release(id),
    },
    activities: createHistoryStores().activities,
    parseGpx: () => PARSED,
    now: () => 0,
  });
  return { createDatabase, replaceDatabase, handOff };
}

beforeAll(() => {
  vi.spyOn(console, "warn").mockImplementation(() => {});
});

function phoneWith(state: PhoneState, restored: Behaviour, oldFailsToOpen = false): MemoryPhone {
  const phone = new MemoryPhone(state);
  phone.behaviour = (of, name) => {
    // The build opens the restored file under another name, and closes it whole.
    if (of === "restored") return name === LIVE_DB ? restored : FINE;
    if (of === "stuck") return STUCK;
    return of === "old" && oldFailsToOpen ? { ...FINE, opens: false } : FINE;
  };
  held.phone = phone;
  return phone;
}

const ended = (phone: MemoryPhone, plan: Plan, history?: HistoryDatabase): Run => ({
  plan,
  opens: history?.kind === "ready",
  notice: history?.kind === "ready" ? history.restoreNotice : undefined,
  keyLost: history?.kind === "keyLost",
  steps: phone.steps,
  end: JSON.stringify(phone.state),
  touchedWhileOpen: phone.touchedWhileOpen,
});

/** A restore, with a walk that the watch hands over meanwhile, and the hand-off that follows it. */
async function restore(
  before: Before,
  restored: Behaviour,
  plan: Plan,
  of = "restored",
): Promise<Run> {
  const state: PhoneState = {
    disk: structuredClone(before.disk),
    arrived: ["a walk during the restore"],
    waiting: ["a walk during the restore"],
    told: "nothing",
    key: before.key === undefined ? KEY : before.key,
  };
  const phone = phoneWith(state, restored, before.oldFailsToOpen);
  const { createDatabase, replaceDatabase, handOff } = await newProcess();
  if (before.opened) await createDatabase().catch(() => undefined);
  phone.arm(plan);
  state.told = await handOff
    .hold(() => replaceDatabase(phone.backup(of)))
    .then(
      () => "done" as const,
      () => "failed" as const,
    );
  await handOff.run();
  return ended(phone, plan);
}

/** A start of the app on the phone that `left` describes, and a walk after it. */
async function start(left: string, restored: Behaviour, plan: Plan): Promise<Run> {
  const phone = phoneWith(JSON.parse(left), restored);
  const { createDatabase, handOff } = await newProcess();
  phone.arm(plan);
  const history = await createDatabase().catch(() => undefined);
  const { arrived, waiting } = phone.state;
  const walk = `a walk after start ${arrived.length}`;
  arrived.push(walk);
  waiting.push(walk);
  await handOff.run();
  return ended(phone, plan, history);
}

// Two faults at most. A look that throws ends the restore or the start as other faults do, so it is not paired with
// another: the grid would be more than twice as long.
const BUDGET = 2;
const LOOK_THROWS = BUDGET;
const costOf = (call: string, fault: Fault) =>
  fault === "throws" && call.startsWith("look") ? LOOK_THROWS : 1;

/**
 * Runs `run` with every plan that `budget` pays for, with two exceptions. A further fault is only tried where the ones
 * before it have led to something new: with the same phone, the same calls to come and the same end it would do what it
 * does without them. And a look that is made twice in a row is not wrong both times: the code can ask no more of it.
 */
async function everyPlan(
  run: (plan: Plan) => Promise<Run>,
  budget: number,
  each: (run: Run, budgetLeft: number) => Promise<void>,
): Promise<void> {
  const seen = new Set<string>();
  const ids = new Map<string, number>();
  const idOf = (what: string) => {
    const id = ids.get(what) ?? ids.size;
    ids.set(what, id);
    return id;
  };
  const todo: { plan: Plan; left: number }[] = [{ plan: [], left: budget }];
  for (const { plan, left } of todo) {
    const result = await run(plan);
    const { steps, end } = result;
    await each(result, left);
    if (left === 0) continue;
    // Each step with everything that comes after it, as one number.
    let after = idOf(end);
    const ahead = steps.map(() => 0);
    for (let at = steps.length - 1; at >= 0; at--) {
      after = idOf(`${steps[at]?.call} ${after} ${steps[at]?.before}`);
      ahead[at] = after;
    }
    const last = plan.at(-1) ?? { at: -1, fault: undefined };
    for (let at = last.at + 1; at < steps.length; at++) {
      const same = `${left} ${ahead[at]}`;
      if (seen.has(same)) break;
      seen.add(same);
      const { call, faults: possible } = steps[at] as Step;
      const again = last.fault === "wrong" && at === last.at + 1 && call === steps[last.at]?.call;
      for (const fault of possible) {
        const cost = costOf(call, fault);
        if (cost > left || (again && fault === "wrong")) continue;
        todo.push({ plan: [...plan, { at, fault }], left: left - cost });
      }
    }
  }
}

/** The phone as each kill during `run` leaves it, and as its end does, with the way there. */
function leftBy({ plan, steps, end }: Run): Map<string, string> {
  const how = plan.map(({ at, fault }) => `${fault} at ${steps[at]?.call}`).join(", ");
  const left = new Map<string, string>();
  for (const { before, call } of steps) {
    if (!left.has(before)) left.set(before, `${how}${how && ", "}kill at ${call}`);
  }
  if (!left.has(end)) left.set(end, how || "nothing");
  return left;
}

/** What is wrong with the phone after `end`, a start in which nothing failed; empty when nothing is. */
function problems(
  before: Before,
  restored: Behaviour,
  { end, opens, notice, keyLost }: Healthy,
): string[] {
  const phone = new MemoryPhone(JSON.parse(end));
  const { disk, waiting, arrived, told, key } = phone.state;
  const hadOld = Object.values(before.disk).some((f) => "of" in f && f.of === "old");
  const oldOpens = hadOld && before.key === undefined;
  const restoredIsGood = restored.opens && restored.verdict === "intact";
  const live = phone.read(LIVE_DB);
  const found: string[] = [];

  const whole = (of: string) =>
    Object.values(disk).some((f) => "of" in f && f.of === of && !f.part);
  if (hadOld && !whole("old") && !whole("restored")) found.push("both histories are lost");

  // A key that is gone opens no old file; only a restore that worked changes that.
  const keyGone = before.key === null && told !== "done" && key === null;
  // A new phone has nothing to go back to when the restored file cannot be opened.
  const nothingOpens = !oldOpens && !restored.opens && live?.of === "restored";
  // Both files stay then, for as long as nothing says which of them is the history.
  const undecided = live?.of === "stuck" || (live?.of === "restored" && restored === STUCK);
  if (!opens && !keyGone && !nothingOpens && !undecided) found.push("no history opens");
  if (keyLost && key !== null) found.push("the key is said to be lost");

  const allowed = new Set<string>();
  if (restoredIsGood || !oldOpens) allowed.add("restored");
  if (undecided && told !== "done") allowed.add(live.of);
  if (told !== "done" || !allowed.has("restored")) allowed.add(hadOld ? "old" : "made");
  if (!live || (live.part && oldOpens) || !allowed.has(live.of)) {
    found.push(`told ${told}, and ${live?.part ? "a part of " : ""}${live?.of} is live`);
  }
  const history = undecided && oldOpens ? phone.read(REPLACED_DB) : live;
  if (undecided && oldOpens && history?.of !== "old") found.push("the history beside it is gone");
  if (history?.of === "old") {
    if (!history.walks.includes("an old walk")) found.push("an old walk is lost");
    const hadLog = Object.values(before.disk).some((f) => "log" in f);
    if (hadLog && !history.walks.includes("a walk in the log"))
      found.push("the rows of the log are lost");
  }
  // Nobody has read a notice in any of these starts, so the last one has it whatever became of the ones before it.
  const due =
    live?.of === "restored" && !restoredIsGood
      ? "damagedFileKept"
      : live?.of === "old" && told === "done"
        ? "olderHistoryIsBack"
        : undefined;
  if (opens && due && notice !== due) found.push(`told ${told}, and nothing says ${due}`);
  if (notice && (restoredIsGood || live?.of === "made")) found.push(`${notice} is said wrongly`);
  for (const walk of arrived) {
    if (!live?.walks.includes(walk) && !waiting.includes(walk)) found.push("a new walk is lost");
  }
  return found;
}

interface Tally {
  runs: number;
  /** The phones that the restore can leave, as many as differ. */
  phones: number;
  /** What was wrong, by kind, with how often and the first way to get there. */
  wrong: Record<string, { times: number; first: string }>;
}

/** What one kind of restored file does to a phone does not depend on how the phone came to be as it is. */
interface Known {
  /** A start in which nothing fails, and a restore in which nothing fails. */
  healthy: Map<string, Healthy>;
  /** What a start can leave with faults for that budget. */
  starts: Map<string, { budget: number; left: Map<string, string> }>;
}
const known: Record<string, Known> = {};

/** Everything that can go wrong with one restore and the start after it, for one budget in all. */
async function grid(
  before: Before,
  restored: { now: Behaviour; later: Behaviour },
): Promise<Tally> {
  const tally: Tally = { runs: 0, phones: 0, wrong: {} };
  const note = (what: string, first: string) => {
    tally.wrong[what] ??= { times: 0, first };
    tally.wrong[what].times++;
  };
  const ran = (run: Run) => {
    tally.runs++;
    for (const name of run.touchedWhileOpen) {
      note(`${name} moved while open`, [...leftBy(run).values()].at(-1) ?? "");
    }
    return run;
  };
  const id = JSON.stringify(restored.later);
  known[id] ??= { healthy: new Map(), starts: new Map() };
  const { healthy, starts } = known[id];
  const once = async (what: string, run: () => Promise<Run>) => {
    let result = healthy.get(what);
    if (!result) {
      const { end, opens, notice, keyLost } = await run().then(ran);
      result = { end, opens, notice, keyLost };
      healthy.set(what, result);
    }
    return result;
  };

  async function judge(left: string, how: string) {
    const end = await once(`start ${left}`, () => start(left, restored.later, []));
    for (const problem of problems(before, restored.later, end)) note(problem, how);
    const { disk, key }: PhoneState = JSON.parse(end.end);
    // Whatever is left, a restore must be able to get the phone out of it.
    const next: Before = { disk, opened: true, key: key === null ? null : undefined };
    const again = await once(`again ${JSON.stringify([disk, key])}`, () =>
      restore(next, restored.later, [], "again"),
    );
    const phone = new MemoryPhone(JSON.parse(again.end));
    if (phone.state.told !== "done" || phone.read(LIVE_DB)?.of !== "again") {
      note("the next restore does not work", how);
    }
  }

  async function leftByStarts(from: string, budget: number) {
    const done = starts.get(from);
    if (done && done.budget >= budget) return done.left;
    const left = new Map<string, string>();
    await everyPlan(
      (plan) => start(from, restored.later, plan).then(ran),
      budget,
      async (then) => {
        for (const [phone, how] of leftBy(then)) if (!left.has(phone)) left.set(phone, how);
      },
    );
    starts.set(from, { budget, left });
    return left;
  }

  const explored = new Map<string, number>();
  const judged = new Set<string>();
  await everyPlan(
    (plan) => restore(before, restored.now, plan).then(ran),
    BUDGET,
    async (during, budgetLeft) => {
      const { told, waiting }: PhoneState = JSON.parse(during.end);
      if (budgetLeft === BUDGET && told === "done" && restored.now === FINE && waiting.length > 0) {
        note("a walk stays waiting after a restore that worked", "restore: nothing");
      }
      if (budgetLeft === BUDGET && told === "failed" && before.key === undefined) {
        const live = new MemoryPhone(JSON.parse(during.end)).read(LIVE_DB)?.of;
        const had = Object.keys(before.disk).length > 0 ? "old" : "made";
        if (live !== had) note(`a restore that failed leaves ${live} live`, "restore: nothing");
      }
      for (const [phone, how] of leftBy(during)) {
        if ((explored.get(phone) ?? -1) >= budgetLeft) continue;
        explored.set(phone, budgetLeft);
        for (const [later, howLater] of await leftByStarts(phone, budgetLeft)) {
          if (judged.has(later)) continue;
          judged.add(later);
          await judge(later, `restore: ${how}; start: ${howLater}`);
        }
      }
    },
  );
  tally.phones = explored.size;
  return tally;
}

describe.each(Object.keys(BEFORE))("a restore on a phone with %s", (phone) => {
  it.each(Object.keys(RESTORED))(
    "loses nothing, with a kill or up to two faults at any step, when the restored file %s",
    async (file) => {
      const { phones, wrong } = await grid(BEFORE[phone]!, RESTORED[file]!);
      expect(wrong).toEqual({});
      // Or the faults were not found, and nothing was tested.
      expect(phones).toBeGreaterThan(10);
    },
    60_000,
  );
});

describe("a start that finds what is left of a file that a restore was building", () => {
  const left = JSON.stringify({
    disk: {
      [LIVE_DB]: old(),
      [RESTORING_DB]: old({ of: "restored" }),
      [WAL(RESTORING_DB)]: { log: "restored", walks: [] },
    },
    arrived: [],
    waiting: [],
    told: "nothing",
    key: KEY,
  } satisfies PhoneState);
  const startWith = async (name: string, fault: Fault) => {
    const { steps } = await start(left, FINE, []);
    const at = steps.findIndex(({ call }) => call === `delete ${name}`);
    const { opens, end } = await start(left, FINE, [{ at, fault }]);
    return [opens, Object.keys((JSON.parse(end) as PhoneState).disk).includes(name)];
  };

  it.each([RESTORING_DB, WAL(RESTORING_DB)])(
    "opens the history although the delete of %s misses it once, and not when that is refused",
    async (name) => {
      expect(await startWith(name, "wrong")).toEqual([true, false]);
      expect(await startWith(name, "throws")).toEqual([false, true]);
    },
  );
});

it("tells of a damaged file until that was read, also when the list had come upon the damage before", async () => {
  const damaged: Behaviour = { opens: true, verdict: "damaged" };
  let left = JSON.stringify({
    disk: { [LIVE_DB]: old({ of: "restored", mark: 0x43665263 }) },
    arrived: [],
    waiting: [],
    told: "nothing",
    key: KEY,
  } satisfies PhoneState);
  const startAndList = async (press?: "OK") => {
    const phone = phoneWith(JSON.parse(left), damaged);
    await newProcess();
    const { createDatabase, restoreNoticeRead } = await import("../../../src/platform/database.js");
    const history = await createDatabase();
    if (history.kind !== "ready") throw new Error("the history did not open");
    const { restoreNotice, db } = history;
    await expect(db.all("SELECT * FROM activities")).rejects.toThrow("SQL logic error");
    if (press) await restoreNoticeRead();
    left = JSON.stringify(phone.state);
    return restoreNotice;
  };
  expect(await startAndList()).toBe("damagedFileKept");
  expect(await startAndList("OK")).toBe("damagedFileKept");
  expect(await startAndList()).toBeUndefined();
});
