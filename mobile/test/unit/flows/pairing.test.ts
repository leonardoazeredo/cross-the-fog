import { inspect, isDeepStrictEqual } from "node:util";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createPairingFlow, type PairingState } from "../../../src/flows/pairing";
import { PairError, type PairFailure } from "../../../src/link/types";

// Made up. Compared with booleans only: a failed toBe or toContain would print the text into the report.
const TEXT_A = "crossfog:1:made-up-watch-a:made-up-code-a:tcp:192.0.2.1:4000";
const TEXT_B = "crossfog:1:made-up-watch-b:made-up-code-b:tcp:192.0.2.2:4000";

const FAILURES: Record<PairFailure, PairFailure> = {
  "no-transport": "no-transport",
  "invalid-qr": "invalid-qr",
  busy: "failed",
  unreachable: "unreachable",
  refused: "refused",
  "wrong-watch": "wrong-watch",
  timeout: "timeout",
  cancelled: "cancelled",
  failed: "failed",
};

interface Call {
  settled: boolean;
  resolve(): void;
  reject(e: unknown): void;
  done: Promise<void>;
}

function call(): Call {
  const { promise, resolve, reject } = Promise.withResolvers<void>();
  const c: Call = {
    settled: false,
    done: promise,
    resolve() {
      c.settled = true;
      resolve();
    },
    reject(e) {
      c.settled = true;
      reject(e);
    },
  };
  return c;
}

/** The native side, whose every `pair` the test settles by hand, and every `cancelPair` when `holdCancels` is set. */
function harness() {
  const pairs: (Call & { text: string })[] = [];
  const cancels: Call[] = [];
  const h = {
    pairs,
    cancels,
    holdCancels: false,
    /** The kind of state whose listener throws. */
    throwOn: null as PairingState["kind"] | null,
    /** Calls of `pair` made while an earlier call of either kind had not settled. */
    overlaps: 0,
    texts: () =>
      pairs.map((p) => (p.text === TEXT_A ? "A" : p.text === TEXT_B ? "B" : "?")).join(""),
    states: [] as PairingState[],
    kinds: () => h.states.map((s) => (s.kind === "failed" ? s.reason : s.kind)),
    open: () =>
      flow.open((s) => {
        h.states.push(s);
        if (s.kind === h.throwOn) throw new TypeError(TEXT_A);
      }),
    /** Opens again, and forgets what the opening before was told. */
    reopen() {
      const screen = h.open();
      h.states = h.states.slice(-1);
      return screen;
    },
  };
  const flow = createPairingFlow({
    pair(text) {
      if ([...pairs, ...cancels].some((c) => !c.settled)) h.overlaps++;
      const c = Object.assign(call(), { text });
      pairs.push(c);
      return c.done;
    },
    cancelPair() {
      const c = call();
      cancels.push(c);
      if (!h.holdCancels) c.resolve();
      return c.done;
    },
  });
  return h;
}

const pass = (ms = 0) => vi.advanceTimersByTimeAsync(ms);
const last = <T>(list: T[]): T => list[list.length - 1] as T;

/** What every console method was called with, as `[method, ...arguments]`. */
let logged: unknown[][];

/** `inspect` and not `JSON.stringify`, which drops an error's message, stack and cause. */
const leaked = (h: ReturnType<typeof harness>) =>
  inspect([h.states, logged], {
    depth: null,
    maxArrayLength: null,
    maxStringLength: null,
  }).includes("made-up");

/** Whether exactly this was logged; a boolean, so that a failure does not print what else was. */
const loggedOnly = (...lines: unknown[][]) => isDeepStrictEqual(logged, lines);

beforeEach(() => {
  vi.useFakeTimers();
  logged = [];
  for (const [name, method] of Object.entries(console)) {
    if (typeof method !== "function") continue;
    vi.spyOn(console, name as "warn").mockImplementation((...args) => {
      logged.push([name, ...args]);
    });
  }
});

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe("one opening", () => {
  it("goes from scanning over pairing to paired", async () => {
    const h = harness();
    const screen = h.open();
    expect(h.kinds()).toEqual(["scanning"]);
    screen.scanned(TEXT_A);
    await pass();
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
    expect(h.texts()).toBe("A");
    last(h.pairs).resolve();
    await pass();
    expect(h.kinds()).toEqual(["scanning", "pairing", "paired"]);
    expect(h.cancels).toHaveLength(0);
  });

  it.each(Object.entries(FAILURES))("shows %s as %s", async (reason, shown) => {
    const h = harness();
    h.open().scanned(TEXT_A);
    await pass();
    // Only `busy` is answered more than once.
    for (let ms = 0; ms <= 12_000 && last(h.states).kind === "pairing"; ms += 500) {
      if (!last(h.pairs).settled) last(h.pairs).reject(new PairError(reason as PairFailure));
      await pass(500);
    }
    expect(h.kinds()).toEqual(["scanning", "pairing", shown]);
  });

  it("shows an error it does not know as failed, and logs its class only", async () => {
    const h = harness();
    h.open().scanned(TEXT_A);
    await pass();
    last(h.pairs).reject(new TypeError(TEXT_A));
    await pass();
    expect(h.kinds()).toEqual(["scanning", "pairing", "failed"]);
    expect(logged.length).toBe(1);
    expect(logged[0]?.[2] === "TypeError").toBe(true);
    expect(leaked(h)).toBe(false);
  });

  it("scans again after a failure only when asked", async () => {
    const h = harness();
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    last(h.pairs).reject(new PairError("refused"));
    await pass(60_000);
    screen.scanned(TEXT_A);
    await pass();
    expect(h.pairs.length).toBe(1);
    screen.scanAgain();
    screen.scanned(TEXT_B);
    await pass();
    expect(h.texts()).toBe("AB");
    expect(h.kinds()).toEqual(["scanning", "pairing", "refused", "scanning", "pairing"]);
  });

  it("ignores a second code and Scan again while it pairs and once it is paired", async () => {
    const h = harness();
    const screen = h.open();
    screen.scanned(TEXT_A);
    screen.scanned(TEXT_B);
    screen.scanAgain();
    await pass();
    last(h.pairs).resolve();
    await pass();
    screen.scanned(TEXT_B);
    screen.scanAgain();
    await pass();
    expect(h.texts()).toBe("A");
    expect(h.kinds()).toEqual(["scanning", "pairing", "paired"]);
  });
});

describe("a listener that throws", () => {
  it.each(["scanning", "pairing"] as const)("on %s: the code is paired with", async (kind) => {
    const h = harness();
    h.throwOn = kind;
    h.open().scanned(TEXT_A);
    await pass();
    last(h.pairs).resolve();
    await pass();
    expect(h.kinds()).toEqual(["scanning", "pairing", "paired"]);
    expect(loggedOnly(["warn", "crossfog: pairing state was not shown", "TypeError"])).toBe(true);
  });

  it("on a failure: Scan again works", async () => {
    const h = harness();
    h.throwOn = "failed";
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    last(h.pairs).reject(new PairError("refused"));
    await pass();
    screen.scanAgain();
    screen.scanned(TEXT_B);
    await pass();
    expect(h.texts()).toBe("AB");
    expect(leaked(h)).toBe(false);
  });
});

describe("leaving", () => {
  it("cancels nothing when no pairing runs", async () => {
    const h = harness();
    h.open().leave();
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    last(h.pairs).resolve();
    await pass();
    screen.leave();
    await pass(5000);
    expect(h.cancels).toHaveLength(0);
  });

  it("repeats the cancel every 500 ms until pair settles, so one that came before pair had begun is made good", async () => {
    const h = harness();
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    screen.leave();
    await pass();
    expect(h.cancels).toHaveLength(1);
    await pass(499);
    expect(h.cancels).toHaveLength(1);
    await pass(1);
    expect(h.cancels).toHaveLength(2);
    await pass(1000);
    expect(h.cancels).toHaveLength(4);
    last(h.pairs).reject(new PairError("cancelled"));
    await pass(5000);
    expect(h.cancels).toHaveLength(4);
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
  });

  it("goes on cancelling after a cancel that failed, and logs its class only", async () => {
    const h = harness();
    h.holdCancels = true;
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    screen.leave();
    last(h.cancels).reject(new RangeError(TEXT_A));
    await pass(500);
    expect(h.cancels).toHaveLength(2);
    expect(logged[0]?.[2] === "RangeError").toBe(true);
    expect(leaked(h)).toBe(false);
  });

  it("logs a cancel that keeps failing once for each leaving", async () => {
    const h = harness();
    h.holdCancels = true;
    for (let leavings = 1; leavings <= 2; leavings++) {
      const screen = h.open();
      screen.scanned(TEXT_A);
      await pass();
      screen.leave();
      for (let i = 0; i < 5; i++) {
        last(h.cancels).reject(new RangeError(TEXT_A));
        await pass(500);
      }
      expect(logged.length).toBe(leavings);
      last(h.pairs).reject(new PairError("cancelled"));
      last(h.cancels).resolve();
      await pass(500);
    }
    expect(h.cancels).toHaveLength(12);
  });

  it("in the same tick as the code: pair is not even called", async () => {
    const h = harness();
    const screen = h.open();
    screen.scanned(TEXT_A);
    screen.leave();
    await pass(5000);
    expect(h.pairs.length).toBe(0);
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
  });

  it("just as the pairing succeeds: the screen hears nothing and nothing is cancelled later", async () => {
    const h = harness();
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    last(h.pairs).resolve();
    screen.leave();
    await pass(5000);
    expect(h.cancels.length).toBeLessThanOrEqual(1);
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
  });

  it("makes every later call of that opening do nothing, also with a new one open", async () => {
    const h = harness();
    const old = h.open();
    old.leave();
    const screen = h.open();
    old.scanned(TEXT_A);
    old.scanAgain();
    old.leave();
    await pass();
    expect(h.pairs.length).toBe(0);
    screen.scanned(TEXT_B);
    await pass();
    expect(h.texts()).toBe("B");
  });

  it("happens by itself when another screen opens", async () => {
    const h = harness();
    h.open().scanned(TEXT_A);
    await pass();
    h.reopen();
    await pass();
    expect(h.cancels).toHaveLength(1);
    last(h.pairs).resolve();
    await pass();
    expect(h.kinds()).toEqual(["scanning"]);
  });
});

/** A pairing of text A whose screen was left, and the screen that was opened after it. */
async function openedAgain(h: ReturnType<typeof harness>) {
  const old = h.open();
  old.scanned(TEXT_A);
  await pass();
  old.leave();
  const screen = h.reopen();
  await pass();
  expect(h.kinds()).toEqual(["scanning"]);
  return screen;
}

describe("opened again before the old pairing has ended", () => {
  const ends: (PairFailure | null)[] = [null, ...(Object.keys(FAILURES) as PairFailure[])];
  const settle = (h: ReturnType<typeof harness>, end: PairFailure | null) =>
    end === null ? last(h.pairs).resolve() : last(h.pairs).reject(new PairError(end));

  it.each(ends)("with no code read, an old end of %s is not shown", async (end) => {
    const h = harness();
    const screen = await openedAgain(h);
    settle(h, end);
    await pass(20_000);
    expect(h.kinds()).toEqual(["scanning"]);
    expect(h.pairs.length).toBe(1);
    screen.scanned(TEXT_B);
    await pass();
    expect(h.texts()).toBe("AB");
  });

  it.each(ends)("a different code is paired with after an old end of %s", async (end) => {
    const h = harness();
    const screen = await openedAgain(h);
    screen.scanned(TEXT_B);
    await pass(3000);
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
    expect(h.texts()).toBe("A");
    const cancels = h.cancels.length;
    settle(h, end);
    await pass(5000);
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
    expect(h.texts()).toBe("AB");
    expect(h.cancels).toHaveLength(cancels);
    last(h.pairs).resolve();
    await pass();
    expect(h.kinds()).toEqual(["scanning", "pairing", "paired"]);
    expect(h.overlaps).toBe(0);
  });

  it("the same code is spent when the old pairing worked, and shows as paired", async () => {
    const h = harness();
    const screen = await openedAgain(h);
    screen.scanned(TEXT_A);
    await pass();
    settle(h, null);
    await pass(5000);
    expect(h.kinds()).toEqual(["scanning", "pairing", "paired"]);
    expect(h.pairs.length).toBe(1);
  });

  it.each(ends.filter((e) => e !== null))(
    "the same code is tried again after an old end of %s",
    async (end) => {
      const h = harness();
      const screen = await openedAgain(h);
      screen.scanned(TEXT_A);
      await pass();
      settle(h, end);
      await pass();
      expect(h.texts()).toBe("AA");
      expect(h.kinds()).toEqual(["scanning", "pairing"]);
    },
  );

  it("a code read once the old pairing has ended is paired with, the same one too", async () => {
    const h = harness();
    const screen = await openedAgain(h);
    settle(h, null);
    await pass();
    screen.scanned(TEXT_A);
    await pass();
    expect(h.texts()).toBe("AA");
  });

  it("a pairing that worked is not remembered past the code it was compared with", async () => {
    const h = harness();
    const second = await openedAgain(h);
    second.scanned(TEXT_B);
    settle(h, null);
    await pass();
    second.leave();
    last(h.pairs).reject(new PairError("cancelled"));
    const third = h.reopen();
    third.scanned(TEXT_A);
    await pass();
    expect(h.texts()).toBe("ABA");
  });

  it("waits for the last cancel too, so that it cannot end the new pairing", async () => {
    const h = harness();
    h.holdCancels = true;
    const screen = await openedAgain(h);
    screen.scanned(TEXT_B);
    settle(h, "cancelled");
    await pass(3000);
    expect(h.texts()).toBe("A");
    last(h.cancels).resolve();
    await pass();
    expect(h.texts()).toBe("AB");
    expect(h.overlaps).toBe(0);
    await pass(20_000);
    expect(h.cancels).toHaveLength(1);
  });

  it("a cancel that failed is over too: the next code is paired with", async () => {
    const h = harness();
    h.holdCancels = true;
    const screen = await openedAgain(h);
    screen.scanned(TEXT_B);
    settle(h, "cancelled");
    last(h.cancels).reject(new Error(TEXT_A));
    await pass();
    expect(h.texts()).toBe("AB");
    last(h.pairs).resolve();
    await pass();
    expect(h.kinds()).toEqual(["scanning", "pairing", "paired"]);
    expect(leaked(h)).toBe(false);
  });

  it("the same code shows as paired also when the last cancel returns after the pairing worked", async () => {
    const h = harness();
    h.holdCancels = true;
    const screen = await openedAgain(h);
    settle(h, null);
    await pass();
    screen.scanned(TEXT_A);
    await pass();
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
    last(h.cancels).resolve();
    await pass();
    expect(h.kinds()).toEqual(["scanning", "pairing", "paired"]);
    expect(h.pairs.length).toBe(1);
  });

  it("gives up after 10 s, and still waits for the old pairing when asked to scan again", async () => {
    const h = harness();
    const screen = await openedAgain(h);
    screen.scanned(TEXT_B);
    await pass(9999);
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
    expect(loggedOnly()).toBe(true);
    await pass(1);
    expect(h.kinds()).toEqual(["scanning", "pairing", "failed"]);
    expect(loggedOnly(["warn", "crossfog: pairing gave up, the one before it did not end"])).toBe(
      true,
    );
    screen.scanAgain();
    screen.scanned(TEXT_B);
    await pass(2000);
    expect(h.texts()).toBe("A");
    settle(h, "cancelled");
    await pass();
    expect(h.texts()).toBe("AB");
    expect(h.overlaps).toBe(0);
  });

  it("drops a waiting code whose screen is left", async () => {
    const h = harness();
    const screen = await openedAgain(h);
    screen.scanned(TEXT_B);
    await pass();
    screen.leave();
    await pass(20_000);
    settle(h, "cancelled");
    await pass();
    expect(h.texts()).toBe("A");
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
    expect(loggedOnly()).toBe(true);
  });
});

describe("busy with a pairing this flow does not know", () => {
  const busy = (h: ReturnType<typeof harness>) => last(h.pairs).reject(new PairError("busy"));

  it("cancels it and tries the same code every 500 ms until it is taken", async () => {
    const h = harness();
    h.open().scanned(TEXT_A);
    await pass();
    for (let tries = 1; tries <= 3; tries++) {
      busy(h);
      await pass(499);
      expect([h.cancels.length, h.pairs.length]).toEqual([tries, tries]);
      await pass(1);
      expect(h.pairs.length).toBe(tries + 1);
    }
    // Once taken it may last longer than the wait for its turn.
    await pass(30_000);
    last(h.pairs).resolve();
    await pass();
    expect(h.texts()).toBe("AAAA");
    expect(h.kinds()).toEqual(["scanning", "pairing", "paired"]);
    expect(h.overlaps).toBe(0);
  });

  it("gives up 10 s after the first busy", async () => {
    const h = harness();
    h.open().scanned(TEXT_A);
    await pass();
    for (let ms = 0; ms < 10_000; ms += 500) {
      expect(last(h.states).kind).toBe("pairing");
      busy(h);
      await pass(500);
    }
    expect(h.kinds()).toEqual(["scanning", "pairing", "failed"]);
    expect(loggedOnly(["warn", "crossfog: pairing gave up, the phone stayed busy"])).toBe(true);
    const tries = h.pairs.length;
    await pass(5000);
    expect(h.pairs.length).toBe(tries);
  });

  it("logs a cancel that keeps failing once for a code", async () => {
    const h = harness();
    h.holdCancels = true;
    h.open().scanned(TEXT_A);
    await pass();
    for (let tries = 1; tries <= 3; tries++) {
      busy(h);
      await pass();
      last(h.cancels).reject(new RangeError(TEXT_A));
      await pass(500);
    }
    expect(h.cancels).toHaveLength(3);
    expect(loggedOnly(["warn", "crossfog: pairing was not cancelled", "RangeError"])).toBe(true);
  });

  it("counts the 10 s anew for a code read after Scan again", async () => {
    const h = harness();
    const screen = h.open();
    for (let round = 0; round < 2; round++) {
      screen.scanned(TEXT_A);
      await pass();
      for (let ms = 0; ms < 10_000; ms += 500) {
        expect(last(h.states).kind).toBe("pairing");
        busy(h);
        await pass(500);
      }
      expect(last(h.kinds())).toBe("failed");
      screen.scanAgain();
    }
  });

  it("does not try again before the cancel has returned", async () => {
    const h = harness();
    h.holdCancels = true;
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    busy(h);
    await pass(3000);
    expect(h.pairs.length).toBe(1);
    last(h.cancels).resolve();
    await pass();
    expect(h.pairs.length).toBe(2);
    expect(h.overlaps).toBe(0);
  });

  it("gives up on a cancel that does not return, and the next code still waits for it", async () => {
    const h = harness();
    h.holdCancels = true;
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    busy(h);
    await pass(10_000);
    expect(h.kinds()).toEqual(["scanning", "pairing", "failed"]);
    screen.scanAgain();
    screen.scanned(TEXT_B);
    await pass();
    expect(h.texts()).toBe("A");
    last(h.cancels).resolve();
    await pass();
    expect(h.texts()).toBe("AB");
  });

  it("cancels a later try, once taken, until it ends when the screen is left", async () => {
    const h = harness();
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    busy(h);
    await pass(500);
    expect([h.pairs.length, h.cancels.length]).toEqual([2, 1]);
    screen.leave();
    await pass(1000);
    expect(h.cancels).toHaveLength(4);
    last(h.pairs).reject(new PairError("cancelled"));
    await pass(5000);
    expect([h.pairs.length, h.cancels.length]).toEqual([2, 4]);
  });

  it("stops trying when the screen is left", async () => {
    const h = harness();
    const screen = h.open();
    screen.scanned(TEXT_A);
    await pass();
    busy(h);
    await pass(100);
    screen.leave();
    await pass(20_000);
    expect([h.pairs.length, h.cancels.length]).toEqual([1, 1]);
    expect(h.kinds()).toEqual(["scanning", "pairing"]);
  });
});

it("holds the scanned text in no state and no log, whatever happens", async () => {
  const h = harness();
  for (const reason of [null, ...(Object.keys(FAILURES) as PairFailure[])]) {
    const screen = await openedAgain(h);
    last(h.pairs).reject(new Error(TEXT_A));
    screen.scanned(TEXT_B);
    await pass();
    if (reason) last(h.pairs).reject(Object.assign(new PairError(reason), { cause: TEXT_B }));
    else last(h.pairs).resolve();
    await pass();
    screen.leave();
    if (!last(h.pairs).settled) last(h.pairs).resolve();
    await pass(1000);
    expect(leaked(h)).toBe(false);
  }
});
