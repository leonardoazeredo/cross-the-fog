import type { SettingsChannel } from "../backup/settings.js";
import type { NativeToWeb } from "../bridge/protocol.js";
import { parseGpx } from "../history/gpx.js";
import type { ActivityStore, RouteStore } from "../history/types.js";
import type { WatchLink } from "../link/types.js";
import type { BackupFlows } from "./backup.js";
import type { ExportFlow } from "./exportFlow.js";
import { createHandOffFlow, createRestoreHold, type RestoreHold } from "./handOff.js";
import { createHistoryFlow } from "./history.js";
import type { ReleaseFailures } from "./releaseFailures.js";
import { createSendFlow } from "./send.js";
import type { Flows } from "./types.js";
import { warnClass } from "./warn.js";

export interface ComposedFlows extends Flows {
  /** Runs the hand-off now, on every staged activity and after a restore; returns the function that stops listening. */
  start(): () => void;
  /** Resolves once a hand-off pass that began after this call has finished, publishing the history if that pass stored an activity; `start` runs the same path. */
  handOffNow(): Promise<void>;
}

export interface ComposeDeps {
  link: WatchLink;
  activities: ActivityStore;
  routes: RouteStore;
  send(msg: NativeToWeb): void;
  /** Backup and restore; absent where the platform has none. */
  backup?: BackupFlows;
  settings?: SettingsChannel;
  /** The Fog of World export; absent where the platform has none. */
  exportFlow?: ExportFlow;
  /** Counts failed releases of staged walks across restarts; absent, a release that keeps failing is not reported. */
  releaseFailures?: ReleaseFailures;
  /** The hold of a restore that the flows of all screens share; absent, a restore holds only the hand-off of these flows. */
  hold?: RestoreHold;
  /** `gpxRevision` where there is a native digest. */
  revisionOf(gpx: string): Promise<string>;
  now(): number;
}

export function createFlows(deps: ComposeDeps): ComposedFlows {
  // The page shows one "could not be read" count: walks still staged on the phone (`unreadable`) plus stored
  // walks whose row does not read (`corrupt`).
  let unreadable = 0;
  let corrupt = 0;
  let running: (() => void) | undefined;
  const history = createHistoryFlow({
    activities: deps.activities,
    routes: deps.routes,
    send: deps.send,
    onUnreadable(count) {
      if (count === corrupt) return;
      corrupt = count;
      sendUnreadable();
    },
  });
  const sendFlow = createSendFlow({
    link: deps.link,
    routes: deps.routes,
    send: deps.send,
    revisionOf: deps.revisionOf,
  });
  const hold = deps.hold ?? createRestoreHold();
  const handOff = createHandOffFlow({
    link: deps.link,
    activities: deps.activities,
    parseGpx,
    now: deps.now,
    ...(deps.releaseFailures && { releaseFailures: deps.releaseFailures }),
    hold,
  });
  // Only a change is sent, since the page keeps the last count it was told; `ready` sends a count
  // above zero again because a reloaded page starts at zero. A pass with no count to give leaves
  // the last one standing.
  function sendUnreadable(): void {
    try {
      deps.send({ v: 1, type: "unreadableActivities", count: unreadable + corrupt });
    } catch (e) {
      warnClass("hand-off", "could not send the unreadable count", e);
    }
  }

  // Without this the user never learns the phone keeps retrying a copy it cannot clear. Sent like the
  // unreadable count (on change, and again in `ready`) so a reloaded page hears it too.
  let stuck = 0;
  function sendStuck(): void {
    try {
      deps.send({ v: 1, type: "stuckReleases", count: stuck });
    } catch (e) {
      warnClass("hand-off", "could not send the stuck release count", e);
    }
  }

  // The page shows what the store holds, so it hears about every activity the hand-off adds.
  async function handOffAndPublish(afterRestore = false): Promise<void> {
    const result = await handOff.run();
    // The counts go before the wait for the list, or a later pass could send its own first and this one an old one after it.
    if (result.unreadable !== null && result.unreadable !== unreadable) {
      unreadable = result.unreadable;
      sendUnreadable();
    }
    if (result.stuck !== undefined && result.stuck !== stuck) {
      stuck = result.stuck;
      sendStuck();
    }
    if (afterRestore || result.stored > 0) await history.publish();
  }

  // The pass does not reject; the catch only keeps a future throw from going unhandled.
  function runHandOff(afterRestore = false): void {
    handOffAndPublish(afterRestore).catch((e: unknown) => warnClass("hand-off", "failed", e));
  }

  // A restore swaps the database file, so an activity committed to the old one during it would be
  // lost; the hand-off is held for the whole restore and runs again after it, taking what the watch
  // sent meanwhile. Every screen that is there runs it, since the restore of another one may have
  // replaced the history that its page shows; with none there this screen still takes the walks.
  const restoreHoldingHandOff = (restore: () => Promise<boolean>): Promise<boolean> =>
    handOff.hold(restore, runHandOff);

  const { backup } = deps;
  return {
    async ready() {
      history.pageLoaded();
      await history.publish();
      if (unreadable + corrupt > 0) sendUnreadable();
      if (stuck > 0) sendStuck();
      await sendFlow.sendStatus();
    },
    handOffNow: () => handOffAndPublish(),
    async retryHistory() {
      // The next store call opens the database again; the list then says whether it did, and the hand-off
      // takes what the watch kept staged meanwhile.
      await history.publish();
      runHandOff();
    },
    sendRoute: sendFlow.sendRoute,
    needTrack: history.needTrack,
    deleteActivity: history.deleteActivity,
    ...(deps.exportFlow && { exportBinary: deps.exportFlow.onChunk }),
    ...(backup && {
      backup: backup.backup,
      restore: () => restoreHoldingHandOff(backup.restore),
    }),
    ...(deps.settings && {
      settings: async (json: string) => deps.settings?.onSettings(json),
      settingsApplied: async () => deps.settings?.onApplied(),
    }),
    start() {
      // A second call while running would listen twice; it hands back the stop of the run that is going.
      if (running) return running;
      const offSend = sendFlow.start();
      const offStaged = deps.link.on("activityStaged", () => runHandOff());
      const offHold = hold.onEnd(() => runHandOff(true));
      runHandOff();
      const stopRun = () => {
        if (running !== stopRun) return;
        running = undefined;
        offSend();
        offStaged();
        offHold();
      };
      running = stopRun;
      return stopRun;
    },
  };
}
