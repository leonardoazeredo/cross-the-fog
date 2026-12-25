import { PairError, type PairFailure, type WatchLink } from "../link/types.js";
import { warnClass } from "./warn.js";

/** `cancelPair`, and a pairing answered with `busy`, are tried again after this long. */
const RETRY_MS = 500;
/** How long a scanned code waits for an older pairing to end: more than the phone's 5 s close limit. */
const WAIT_MS = 10_000;

/** Never holds the scanned text, which carries the pairing code. */
export type PairingState =
  | { kind: "scanning" }
  | { kind: "pairing" }
  | { kind: "paired" }
  | { kind: "failed"; reason: Exclude<PairFailure, "busy"> };

/** One opening of the scan screen, from focus to the loss of it. After `leave` no call does anything. */
interface PairingScreen {
  /** A pairing code was read. Ignored unless the state is `scanning`. */
  scanned(text: string): void;
  /** Back to `scanning` after a failure; does nothing in any other state. */
  scanAgain(): void;
  /** Ends the pairing that runs, if any. `onState` is not called any more. */
  leave(): void;
}

export interface PairingFlow {
  /**
   * Calls `onState` with `scanning` before it returns, whatever became of an earlier opening. One that was not left
   * is left now.
   */
  open(onState: (state: PairingState) => void): PairingScreen;
}

const LATE = Symbol("late");

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

const inTime = <T>(result: Promise<T>, limit: Promise<void>): Promise<T | typeof LATE> =>
  Promise.race([result, limit.then((): typeof LATE => LATE)]);

/**
 * Pairs with the watch whose code is scanned. A pairing outlives the screen that began it for some seconds, so there
 * is one flow for the process (`nativePairing.ts`), which knows what is still under way.
 */
export function createPairingFlow(link: Pick<WatchLink, "pair" | "cancelPair">): PairingFlow {
  let current: PairingScreen | null = null;

  // Calls of `pair` and `cancelPair` that have not settled. No `pair` begins while there is one, because a cancel
  // that is still under way could end it.
  let underWay = 0;
  // The text of a pairing that worked while a call was under way: its code is spent and must not be tried again.
  let spent: string | null = null;
  let waiting: ((spent: string | null) => void)[] = [];

  /** Waits until no call is under way. Answers with the text that was paired by then, if one was waited for. */
  const quiet = (): Promise<string | null> =>
    underWay === 0 ? Promise.resolve(null) : new Promise((resolve) => waiting.push(resolve));

  function settled(): void {
    underWay--;
    if (underWay > 0) return;
    const text = spent;
    const waiters = waiting;
    spent = null;
    waiting = [];
    for (const resolve of waiters) resolve(text);
  }

  async function pair(text: string, attempt: { over: boolean }): Promise<PairFailure | null> {
    underWay++;
    try {
      await link.pair(text);
      spent = text;
      return null;
    } catch (e) {
      if (e instanceof PairError) return e.reason;
      warnClass("pairing", "failed", e);
      return "failed";
    } finally {
      attempt.over = true;
      settled();
    }
  }

  /** A cancel for one reason, which may be made many times: only its first failure is logged. */
  function canceller(): () => Promise<void> {
    let logged = false;
    return async () => {
      underWay++;
      try {
        await link.cancelPair();
      } catch (e) {
        if (!logged) warnClass("pairing", "was not cancelled", e);
        logged = true;
      } finally {
        settled();
      }
    };
  }

  /** More than once, because a cancel does nothing to a `pair` that has not begun on the native side. */
  async function cancelUntilOver(attempt: { over: boolean }): Promise<void> {
    const cancel = canceller();
    while (!attempt.over) {
      await cancel();
      await sleep(RETRY_MS);
    }
  }

  return {
    open(onState) {
      current?.leave();
      let state: PairingState = { kind: "scanning" };
      let attempt = { over: true };

      const isOpen = () => current === screen;
      function show(next: PairingState): void {
        if (!isOpen()) return;
        state = next;
        try {
          onState(next);
        } catch (e) {
          // The pairing goes on, or the screen would stay at this state.
          warnClass("pairing", "state was not shown", e);
        }
      }
      function giveUp(why: string): void {
        if (!isOpen()) return;
        console.warn(`crossfog: pairing gave up, ${why}`);
        show({ kind: "failed", reason: "failed" });
      }

      async function pairWith(text: string): Promise<void> {
        show({ kind: "pairing" });
        const before = await inTime(quiet(), sleep(WAIT_MS));
        if (before === LATE) return giveUp("the one before it did not end");
        if (before === text) return show({ kind: "paired" });

        const cancel = canceller();
        let limit: Promise<void> | undefined;
        while (isOpen()) {
          attempt = { over: false };
          const reason = await pair(text, attempt);
          if (reason === null) return show({ kind: "paired" });
          if (reason !== "busy") return show({ kind: "failed", reason });
          // The next screen's pairing may begin now, and a cancel from here would end it.
          if (!isOpen()) return;
          // Nothing of this flow was under way, so it is a pairing from before the app's JS was reloaded.
          limit ??= sleep(WAIT_MS);
          const next = Promise.all([cancel(), sleep(RETRY_MS)]);
          if ((await inTime(next, limit)) === LATE) return giveUp("the phone stayed busy");
        }
      }

      const screen: PairingScreen = {
        scanned(text) {
          if (state.kind === "scanning") void pairWith(text);
        },
        scanAgain() {
          if (state.kind === "failed") show({ kind: "scanning" });
        },
        leave() {
          if (!isOpen()) return;
          current = null;
          void cancelUntilOver(attempt);
        },
      };
      current = screen;
      show(state);
      return screen;
    },
  };
}
