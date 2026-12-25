import { vi } from "vitest";
import { LIVE_DB, REPLACED_DB, RESTORING_DB } from "../../src/backup/replace.js";
import type { HistoryDatabase } from "../../src/db/openHistory.js";
import type { ParsedGpx } from "../../src/history/gpx.js";
import {
  type Behaviour,
  type DbFile,
  type Fault,
  MemoryPhone,
  type PhoneState,
  type Plan,
  type Step,
} from "./memoryPhone.js";

// Processes of the app, one after the other on one phone, over the shipped replace.ts, database.ts, replaceDatabase.ts,
// backupPlatform.ts, historyStores.ts and hand-off flow. Only what is native is stood in for: Expo's files, the
// SQLCipher driver and the keys.
const held = vi.hoisted(() => ({}) as { phone: MemoryPhone; notADatabase: () => Error });
vi.mock("expo-file-system", async () =>
  (await import("./memoryPhone.js")).memoryFileSystem(() => held.phone),
);
vi.mock("expo-document-picker", () => ({}));
vi.mock("expo-crypto", () => ({ getRandomBytes: () => new Uint8Array(32) }));
vi.mock("../../src/platform/platformModule.js", () => {
  class KeyLostError extends Error {}
  class KeyUnavailableError extends Error {}
  const state = async () => held.phone.keyState();
  return {
    KeyLostError,
    KeyUnavailableError,
    keyPresence: state,
    keyState: state,
    getDatabaseKeyHex: async () => {
      const read = held.phone.readKey();
      if (read === "lost") throw new KeyLostError();
      if (read === "unavailable") throw new KeyUnavailableError();
      return read.key;
    },
    resetKeys: async () => held.phone.resetKeys([LIVE_DB, REPLACED_DB]),
    replaceLostDatabaseKey: async (hex: string) => held.phone.replaceKey(hex),
    databaseFileIsShort: async () => null,
  };
});
vi.mock("../../src/platform/expoSqliteDriver.js", () => {
  type Opts = { name: string; keyHex: string };
  return {
    createExpoSqliteDriver: async (o: Opts) => held.phone.open(o.name, o.keyHex, held.notADatabase),
    checkFileIntegrity: async (o: Opts) => held.phone.check(o.name, o.keyHex, held.notADatabase),
  };
});

export const KEY = "ab".repeat(32);
export const WAL = (name: string) => `${name}-wal`;
export const old = (over: Partial<DbFile> = {}): DbFile => ({
  of: "old",
  walks: ["an old walk"],
  mark: 0,
  key: KEY,
  ...over,
});
export const oldLog = { log: "old", walks: ["a walk in the log"] };

export const FINE: Behaviour = { opens: true, verdict: "intact" };
/** Nothing tells whether such a file will open one day. */
export const STUCK: Behaviour = { opens: false, verdict: "unknown" };
export const DAMAGED: Behaviour = { opens: true, verdict: "damaged" };
/** Damaged, and its walks can still be counted. */
export const COUNTS: Behaviour = { ...DAMAGED, counts: true };
export const UNCHECKED: Behaviour = { opens: true, verdict: "unknown" };
export const NO_DATABASE: Behaviour = { opens: "not a database", verdict: "damaged" };

/** How each file behaves, by whose history it holds; one that is not named is fine. */
export type Files = Record<string, Behaviour>;

/** Files that no restore of the test has made, and that this app cannot use. */
const USELESS: Files = { stuck: STUCK, strange: NO_DATABASE };

const behaviour = (files: Files, of: string): Behaviour => files[of] ?? USELESS[of] ?? FINE;

export interface Run {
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

const PARSED: ParsedGpx = {
  points: [],
  startedAt: "2026-03-01T08:00:00Z",
  endedAt: "2026-03-01T08:30:00Z",
  trackDistanceM: 1000,
  skippedPoints: 0,
};

/** A phone in the state that `from` describes, and the app's modules loaded anew, with none of the state of a process before. */
export async function newProcess(from: string, files: Files) {
  const phone = new MemoryPhone(JSON.parse(from));
  // A restore builds its file under another name, and closes it whole.
  phone.behaviour = (of, name) => (name === RESTORING_DB ? FINE : behaviour(files, of));
  held.phone = phone;
  vi.resetModules();
  const { createDatabase, restoreNoticeRead } = await import("../../src/platform/database.js");
  const { replaceDatabase } = await import("../../src/platform/replaceDatabase.js");
  const { createHistoryStores } = await import("../../src/platform/historyStores.js");
  const { createHandOffFlow } = await import("../../src/flows/handOff.js");
  // Of the modules just loaded, or the code under test does not know the class.
  const { NotADatabaseError } = await import("../../src/db/driver.js");
  held.notADatabase = () => new NotADatabaseError("file is not a database");
  const { state } = phone;
  const handOff = createHandOffFlow({
    link: {
      pendingActivities: async () =>
        state.waiting.map((activityId) => ({ activityId, encoderVersion: "1" })),
      unreadableActivities: async () => 0,
      readActivity: async (activityId) => ({ activityId, encoderVersion: "1", gpx: "<gpx/>" }),
      release: async (id) => phone.release(id),
    },
    activities: createHistoryStores().activities,
    parseGpx: () => PARSED,
    now: () => 0,
  });

  const walk = (when: string) => {
    const name = `walk ${state.arrived.length + 1}, ${when}`;
    state.arrived.push(name);
    state.waiting.push(name);
  };
  return {
    phone,
    restoreNoticeRead,
    open: createDatabase,
    /** Opens the history, and a walk comes in. */
    async start(): Promise<HistoryDatabase | undefined> {
      const history = await createDatabase().catch(() => undefined);
      walk("after a start");
      await handOff.run();
      return history;
    },
    /** A restore, with a walk that the watch hands over meanwhile, and the hand-off that follows it. */
    async restore(of: string): Promise<void> {
      walk("during a restore");
      state.told[of] = "nothing";
      state.told[of] = await handOff
        .hold(() => replaceDatabase(phone.backup(of)))
        .then(
          () => "done" as const,
          () => "failed" as const,
        );
      await handOff.run();
    },
    ended: (plan: Plan, history?: HistoryDatabase): Run => ({
      plan,
      opens: history?.kind === "ready",
      notice: history?.kind === "ready" ? history.restoreNotice : undefined,
      keyLost: history?.kind === "keyLost",
      steps: phone.steps,
      end: JSON.stringify(state),
      touchedWhileOpen: phone.touchedWhileOpen,
    }),
  };
}

/** What one process of the app does, on the phone that it finds. */
export interface Act {
  /** Two acts that differ in more than their files have two names. */
  name: string;
  files: Files;
  run(from: string, plan: Plan): Promise<Run>;
}

/** The app starts. */
export const start = (files: Files): Act => ({
  name: "start",
  files,
  async run(from, plan) {
    const app = await newProcess(from, files);
    app.phone.arm(plan);
    return app.ended(plan, await app.start());
  },
});

/** A restore. The start before it is a part of the test, or went well, or did not get as far as to open the history. */
export const restore = (
  of: string,
  files: Files,
  before: "in the test" | "went well" | "did not open" = "went well",
): Act => ({
  name: `restore of ${of}${before === "went well" ? "" : `, the start before it ${before}`}`,
  files,
  async run(from, plan) {
    const app = await newProcess(from, files);
    if (before === "went well") await app.open().catch(() => undefined);
    app.phone.arm(plan);
    if (before === "in the test") await app.start();
    await app.restore(of);
    return app.ended(plan);
  },
});

// A look that throws ends the restore or the start as other faults do, so where two faults are tried it is not paired with
// another one: the models would be more than twice as long.
const costOf = (call: string, fault: Fault, faults: number) =>
  fault === "throws" && call.startsWith("look") ? faults : 1;

/**
 * Runs `act` with every plan that `budget` pays for, out of `faults` in all, with two exceptions. A further fault is only
 * tried where the ones before it have led to something new: with the same phone, the same calls to come and the same end
 * it would do what it does without them. A call that is made once more is new, since the code may have no further try. And
 * a look that is made twice in a row is not wrong both times: the code can ask no more of it.
 */
async function everyPlan(
  act: (plan: Plan) => Promise<Run>,
  budget: number,
  faults: number,
  each: (run: Run, budgetLeft: number) => void,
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
    const result = await act(plan);
    const { steps, end } = result;
    each(result, left);
    if (left === 0) continue;
    // Each step with everything that comes after it, as one number.
    let after = idOf(end);
    const ahead = steps.map(() => 0);
    for (let at = steps.length - 1; at >= 0; at--) {
      after = idOf(`${steps[at]?.call} ${after} ${steps[at]?.before}`);
      ahead[at] = after;
    }
    const last = plan.at(-1) ?? { at: -1, fault: undefined };
    const times = new Map<string, number>();
    steps.forEach(({ call, faults: possible }, at) => {
      const time = times.get(call) ?? 0;
      times.set(call, time + 1);
      const same = `${left} ${ahead[at]} ${time}`;
      if (at <= last.at || seen.has(same)) return;
      seen.add(same);
      const again = last.fault === "wrong" && at === last.at + 1 && call === steps[last.at]?.call;
      for (const fault of possible) {
        const cost = costOf(call, fault, faults);
        if (cost > left || (again && fault === "wrong")) continue;
        todo.push({ plan: [...plan, { at, fault }], left: left - cost });
      }
    });
  }
}

/**
 * Whether two calls failed that can be both tries of one step: both for the key, or for one file, which is not opened
 * without the key. The code has no third try, so that can cost the file or the text that the step was for.
 */
function bothTriesFailed({ plan, steps }: Run): boolean {
  const failed = plan
    .filter(({ fault }) => fault === "throws" || fault === "lost")
    .map(({ at }) => steps[at]?.call ?? "")
    .filter((call) => /key$|^(open|write|close) /.test(call));
  const files = new Set(failed.filter((call) => !call.endsWith("key")).map((c) => c.split(" ")[1]));
  return failed.length > 1 && files.size < 2;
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

interface Left {
  budget: number;
  how: string;
  /** Every way there has two failures in it that are excused. */
  excused: boolean;
}

/** The way with the most faults to come is kept, and before that one without an excuse. */
const better = (a: Left, b: Left | undefined) =>
  !b || (a.excused === b.excused ? a.budget > b.budget : b.excused);

export interface Case {
  /** The phone at first; a key of null is a history that nothing opens. */
  before: { disk: PhoneState["disk"]; key?: null | undefined };
  acts: Act[];
  /** The files in every process after those. */
  later: Files;
  /** How many faults there can be in all the acts together. */
  faults: number;
}

export interface Tally {
  runs: number;
  /** The phones that the acts can leave, as many as differ. */
  phones: number;
  /** What was wrong, by kind, with how often and the first way to get there. */
  wrong: Record<string, { times: number; first: string }>;
}

/** What is kept of a start in which nothing failed. */
type Healthy = Pick<Run, "end" | "opens" | "notice" | "keyLost">;

// What an act does to a phone does not depend on how the phone came to be as it is.
const leftByAct = new Map<string, { budget: number; left: Map<string, Left> }>();
const healthy = new Map<string, Healthy>();

export const phoneBefore = ({ disk, key }: Case["before"]): string =>
  JSON.stringify({
    disk,
    arrived: [],
    waiting: [],
    told: {},
    key: key === undefined ? KEY : key,
  } satisfies PhoneState);

/** Everything that can go wrong in the acts of `test`, with a kill in each of them at any step as well. */
export async function everythingThatCanGoWrong(test: Case): Promise<Tally> {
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

  async function left(act: Act, from: string, budget: number): Promise<Map<string, Left>> {
    const id = JSON.stringify([act.name, act.files, from, test.faults]);
    const known = leftByAct.get(id);
    if (known && known.budget >= budget) return known.left;
    const phones = new Map<string, Left>();
    await everyPlan(
      (plan) => act.run(from, plan).then(ran),
      budget,
      test.faults,
      (run, unspent) => {
        const excused = bothTriesFailed(run);
        for (const [phone, how] of leftBy(run)) {
          const way = { budget: unspent, how, excused };
          if (better(way, phones.get(phone))) phones.set(phone, way);
        }
      },
    );
    leftByAct.set(id, { budget, left: phones });
    return phones;
  }

  async function once(act: Act, from: string): Promise<Healthy> {
    const id = JSON.stringify([act.name, act.files, from]);
    let result = healthy.get(id);
    if (!result) {
      const { end, opens, notice, keyLost } = await act.run(from, []).then(ran);
      result = { end, opens, notice, keyLost };
      healthy.set(id, result);
    }
    return result;
  }

  let phones = new Map<string, Left>([
    [phoneBefore(test.before), { budget: test.faults, how: "", excused: false }],
  ]);
  for (const act of test.acts) {
    const next = new Map<string, Left>();
    for (const [phone, { budget, how, excused }] of phones) {
      for (const [then, by] of await left(act, phone, budget)) {
        const way = {
          // What the budget of an earlier, larger one paid for is not to be had here.
          budget: Math.min(by.budget, budget),
          how: `${how}${how && "; "}${act.name}: ${by.how}`,
          excused: excused || by.excused,
        };
        if (better(way, next.get(then))) next.set(then, way);
      }
    }
    phones = next;
  }
  for (const [phone, { how, excused }] of phones) {
    const end = await once(start(test.later), phone);
    const { wrong, given } = problems(test, end);
    for (const problem of [...wrong, ...(excused ? [] : given)]) note(problem, how);
    const { disk, key }: PhoneState = JSON.parse(end.end);
    // Whatever is left, a restore must be able to get the phone out of it.
    const again = await once(
      restore("again", test.later),
      phoneBefore({ disk, key: key === null ? null : undefined }),
    );
    const last = new MemoryPhone(JSON.parse(again.end));
    if (last.state.told.again !== "done" || last.read(LIVE_DB)?.of !== "again") {
      note("the next restore does not work", how);
    }
  }
  tally.phones = phones.size;
  return tally;
}

/**
 * What is wrong with the phone after `end`, a start in which nothing failed. `given` is what has to be given up when both
 * tries of a step failed.
 */
function problems({ before, later }: Case, end: Healthy): { wrong: string[]; given: string[] } {
  const phone = new MemoryPhone(JSON.parse(end.end));
  const { disk, waiting, arrived, told, key } = phone.state;
  const is = (of: string) => behaviour(later, of);
  const opens = (of: string) => is(of).opens === true;
  const sound = (of: string) => opens(of) && is(of).verdict === "intact";
  const had = (of: string) => Object.values(before.disk).some((f) => "of" in f && f.of === of);
  // The history that must not be lost. Beside a file that a restore of today's app has left, the old one is no more than
  // what a restore puts aside.
  const mine = had("today") ? "today" : had("old") ? "old" : undefined;
  const whole = (of: string) =>
    Object.values(disk).some((f) => "of" in f && f.of === of && !f.part);
  const mineOpens = mine !== undefined && before.key === undefined && opens(mine);
  const live = phone.read(LIVE_DB);
  // The restores in their order, and those that came after the live file.
  const restores = Object.keys(told);
  const newer = restores.slice(restores.indexOf(live?.of ?? "") + 1);
  const wrong: string[] = [];
  const given: string[] = [];

  const other = restores.some((of) => whole(of) && (sound(of) || before.key === null));
  if (mine && !whole(mine) && !other) given.push(`${mine} is lost, for no sound one`);

  // A key that is gone opens no old file; only a restore that worked changes that.
  const keyGone = before.key === null && key === null;
  // Nothing to go back to when the file cannot be opened; and both stay while nothing says which is the history.
  const undecided = live !== undefined && live.of !== mine && is(live.of).verdict === "unknown";
  const nothingOpens = !mineOpens && live !== undefined && !opens(live.of);
  if (!end.opens && !keyGone && !undecided && !nothingOpens) given.push("no history opens");
  // SQLCipher cannot tell a wrong key from a file that is no database.
  const noDatabase = live !== undefined && is(live.of).opens === "not a database";
  if (end.keyLost && key !== null && !noDatabase) wrong.push("the key is said to be lost");

  let allowed = new Set([mine ?? "made"]);
  if (!mineOpens && had("made")) allowed.add("made");
  const useless = Object.keys(USELESS).filter(had);
  for (const of of useless) allowed.add(of);
  for (const of of restores) {
    const stays = sound(of) || !mineOpens;
    if (stays && told[of] === "done") allowed = new Set([of]);
    else if (stays || is(of).verdict === "unknown") allowed.add(of);
  }
  // A restored file that no check answered for makes room when the next restore fails, and the owner is told.
  if (restores.length > 1 && end.notice === "olderHistoryIsBack") allowed.add(mine ?? "made");
  if (!live || (live.part && mineOpens) || !allowed.has(live.of)) {
    const said = restores.map((of) => `${of} ${told[of]}`).join(", ");
    given.push(`told ${said}, and ${live?.part ? "a part of " : ""}${live?.of} is live`);
  }

  const history = undecided && mineOpens ? phone.read(REPLACED_DB) : live;
  if (undecided && mineOpens && history?.of !== mine) given.push("the history beside it is gone");
  if (history && history.of === mine) {
    // With the rows of its log.
    const walks = Object.values(before.disk).flatMap((f) =>
      ("of" in f ? f.of : f.log) === mine ? f.walks : [],
    );
    if (!walks.every((walk) => history.walks.includes(walk)))
      wrong.push("one of its walks is lost");
  }

  // Nobody has read a notice in any of these starts, so the last one has it whatever became of the ones before it.
  const liveIsDamaged =
    live !== undefined && restores.includes(live.of) && is(live.of).verdict === "damaged";
  // A copy that gives no answer may be sound, so nothing is said yet.
  const copy = phone.read(REPLACED_DB);
  const due =
    liveIsDamaged && copy && is(copy.of).verdict === "unknown"
      ? undefined
      : liveIsDamaged
        ? "damagedFileKept"
        : newer.some((of) => told[of] === "done")
          ? "olderHistoryIsBack"
          : undefined;
  if (end.opens && due && end.notice !== due) given.push(`nothing says ${due}`);
  const wrongly =
    end.notice === "damagedFileKept"
      ? !liveIsDamaged
      : end.notice !== undefined &&
        ((live?.of === "made" && live.walks.length === 0) ||
          (newer.every(sound) && useless.length === 0));
  if (wrongly) given.push(`${end.notice} is said wrongly`);

  for (const walk of arrived) {
    if (!live?.walks.includes(walk) && !waiting.includes(walk)) wrong.push("a new walk is lost");
  }
  return { wrong, given };
}
