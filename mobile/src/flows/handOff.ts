import { activityStats, type ParsedGpx } from "../history/gpx.js";
import type { Activity, ActivityStore } from "../history/types.js";
import type { WatchLink } from "../link/types.js";
import type { ReleaseFailures } from "./releaseFailures.js";
import { warnClass } from "./warn.js";

interface HandOffResult {
  /** Offers the store did not know yet. */
  stored: number;
  /** Staged copies cleared; includes offers whose activity was already in the store. */
  released: number;
  /**
   * Staged items that stay staged because they cannot be read: the native count, plus walks the
   * native side read but that fail the id check or `parseGpx` here. Null when this pass has no count
   * to give: listing or counting failed, or a restore's hold stopped it early.
   */
  unreadable: number | null;
  /**
   * Walks that are stored but whose staged copy could not be released in several passes. Absent without
   * `releaseFailures` or when the counts could not be read or kept.
   */
  stuck?: number;
}

/** Held for as long as a restore runs, by whichever screen: until then no offer starts and no staged copy is released. */
export interface RestoreHold {
  held(): boolean;
  /** `alone` is called when this was the last hold and no screen is there to hear of its end. */
  during<R>(fn: () => Promise<R>, alone?: () => void): Promise<R>;
  /** Tells a screen each time the last hold ends; returns what stops that. */
  onEnd(listener: () => void): () => void;
}

export function createRestoreHold(): RestoreHold {
  let holders = 0;
  const listeners = new Set<() => void>();
  return {
    held: () => holders > 0,
    async during(fn, alone) {
      holders++;
      try {
        return await fn();
      } finally {
        holders--;
        if (holders === 0) {
          if (listeners.size === 0) alone?.();
          for (const listener of listeners) listener();
        }
      }
    },
    onEnd(listener) {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
  };
}

export interface HandOffDeps {
  link: Pick<WatchLink, "pendingActivities" | "unreadableActivities" | "readActivity" | "release">;
  activities: Pick<ActivityStore, "add">;
  parseGpx(text: string): ParsedGpx;
  now(): number;
  /** Where failed releases are counted; without it a release that keeps failing is retried unseen. */
  releaseFailures?: ReleaseFailures;
  /** The one that the flows of all screens share; without it a restore holds this flow alone. */
  hold?: RestoreHold;
}

export interface HandOffFlow {
  /** Never rejects: an offer that cannot be handled stays staged for the next run. */
  run(): Promise<HandOffResult>;
  /**
   * Runs `fn` with the hand-off held: no offer starts, and an activity committed meanwhile keeps its
   * staged copy. Whoever hears of the hold's end runs the hand-off again.
   */
  hold: RestoreHold["during"];
}

const warn = (what: string, e: unknown) => warnClass("hand-off", what, e);

export function createHandOffFlow(deps: HandOffDeps): HandOffFlow {
  const { link, activities, hold = createRestoreHold() } = deps;

  // The count is bookkeeping for a line on the page; its failure must not undo or stop the hand-off.
  let countsOk = true;
  async function counted(what: string, fn: () => Promise<unknown> | undefined): Promise<void> {
    try {
      await fn();
    } catch (e) {
      countsOk = false;
      warn(`could not ${what} a release failure`, e);
    }
  }

  async function handle(
    activityId: string,
  ): Promise<{ stored: boolean; released: boolean } | "unreadable" | null> {
    let activity: Activity;
    try {
      const offer = await link.readActivity(activityId);
      // The record is filed under the offer's id but released under the staged id; they must be one.
      if (offer.activityId !== activityId) {
        warn("found an offer that does not match its staged id", null);
        return "unreadable";
      }
      let parsed: ParsedGpx;
      try {
        parsed = deps.parseGpx(offer.gpx);
      } catch (e) {
        warn("could not parse an offer", e);
        return "unreadable";
      }
      activity = {
        id: offer.activityId,
        startedAt: parsed.startedAt,
        endedAt: parsed.endedAt,
        ...(offer.routeId === undefined ? {} : { routeId: offer.routeId }),
        stats: activityStats(parsed),
        gpx: offer.gpx,
        track: parsed.points,
        receivedAt: new Date(deps.now()).toISOString(),
        encoderVersion: offer.encoderVersion,
      };
    } catch (e) {
      warn("could not read an offer", e);
      return null;
    }

    let stored: boolean;
    let provisional: boolean | undefined;
    try {
      ({ stored, provisional } = await activities.add(activity));
    } catch (e) {
      warn("could not store an activity", e);
      return null;
    }

    // A restore may have replaced the database this commit went to, or a start still can when a restore was left
    // unfinished; the staged copy stays, so a later run stores the activity wherever it is missing and releases it.
    if (hold.held() || provisional) return { stored, released: false };
    // Only after the commit: a crash from here on leaves the copy staged, and the next run finds the
    // activity known, stores nothing and releases.
    try {
      await link.release(activityId);
    } catch (e) {
      warn("could not release an activity", e);
      await counted("record", () => deps.releaseFailures?.record(activityId));
      return { stored, released: false };
    }
    await counted("forget", () => deps.releaseFailures?.forget(activityId));
    return { stored, released: true };
  }

  async function pass(): Promise<HandOffResult> {
    const result: HandOffResult = { stored: 0, released: 0, unreadable: null };
    countsOk = true;
    let pending: Awaited<ReturnType<typeof link.pendingActivities>>;
    try {
      pending = await link.pendingActivities();
    } catch (e) {
      warn("could not list the staged offers", e);
      return result;
    }
    let unreadable: number | null;
    try {
      unreadable = await link.unreadableActivities();
    } catch (e) {
      warn("could not count the unreadable staged items", e);
      unreadable = null;
    }
    for (const { activityId } of pending) {
      // A pass stopped early has no whole count, so `result.unreadable` stays null.
      if (hold.held()) return result;
      const outcome = await handle(activityId);
      if (outcome === "unreadable") {
        if (unreadable !== null) unreadable++;
        continue;
      }
      if (!outcome) continue;
      if (outcome.stored) result.stored++;
      if (outcome.released) result.released++;
    }
    result.unreadable = unreadable;
    const failures = deps.releaseFailures;
    if (failures) {
      let stuck: number | undefined;
      try {
        await failures.prune(new Set(pending.map((p) => p.activityId)));
        stuck = await failures.stuck();
      } catch (e) {
        countsOk = false;
        warn("could not read the release failures", e);
      }
      if (countsOk && stuck !== undefined) result.stuck = stuck;
    }
    return result;
  }

  // `run` fires at start and on every `activityStaged`; passes must not overlap, and an offer staged
  // during a pass needs a pass that starts after it, which the one waiting pass provides.
  let active: Promise<HandOffResult> | null = null;
  let waiting: Promise<HandOffResult> | null = null;
  function run(): Promise<HandOffResult> {
    if (!active) {
      active = pass().finally(() => {
        active = null;
      });
      return active;
    }
    waiting ??= active.then(() => {
      waiting = null;
      return run();
    });
    return waiting;
  }

  return { run, hold: hold.during };
}
