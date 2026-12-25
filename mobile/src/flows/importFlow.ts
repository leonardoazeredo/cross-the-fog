import type { WebToNative } from "../bridge/protocol.js";
import { COPY } from "../copy.js";
import type { CopyMeta, FogStore, SourceFile } from "../fog/store.js";
import { acceptIncoming } from "../import/incoming.js";
import { isSavedCopy } from "./savedCopy.js";
import { warnClass } from "./warn.js";

type Verdict = Extract<WebToNative, { type: "loaded" }>;

// Keyed by the bridge's reasons, so a new one does not compile until it is worded. Only a file the page
// read and found wanting is blamed; a transfer, memory or timeout failure says nothing about the file.
const LOAD_FAILURE_COPY: Record<Extract<Verdict, { ok: false }>["reason"], string> = {
  unzip: COPY.notABackup,
  noTiles: COPY.notABackup,
  // tiles that were there but unreadable are not "not a backup": the person would look for another file
  corrupt: COPY.damagedBackup,
  checksum: COPY.importFailed,
  memory: COPY.importFailed,
  unknown: COPY.importFailed,
};

/**
 * One import, from the pick or the share that starts it to its end. It is `waiting` once its copy is staged and the page is
 * reloaded for it, and `ending` once something is ending it, so nothing else does.
 */
export interface RunningImport {
  step: "choosing" | "copying" | "waiting" | "ending";
}

/** `notify`, `queueNotice` and `setBusy` must not throw: the import's own failure handling calls them. */
export interface ImportFlowDeps {
  store: FogStore;
  pickFile(): Promise<SourceFile | null>;
  confirmReplace(name: string): Promise<boolean>;
  notify(text: string): void;
  /** The flow is done with the file: a copy the app made of it can go, and any other file stays. */
  releaseSource(file: SourceFile): Promise<void>;
  setBusy(on: boolean): void;
  /** Shown to the page the next time it is ready, so the flow queues only when a `ready` will follow. */
  queueNotice(text: string): void;
  /** Reloads the page; the controller owns the page's life. */
  remount(): Promise<void>;
}

/**
 * Never rejects on a store, picker or remount failure: it ends any import it started and tells the user, so
 * busy is never left on; a share that fails before it takes the import leaves a running one alone.
 */
export interface ImportFlow {
  /** An import is running (from the pick or the share to the page's verdict). */
  active(): boolean;
  pick(): Promise<void>;
  incoming(file: SourceFile): Promise<void>;
  /** A share the caller turned away: it is released like any dropped share, so a copy that another file still holds stays. */
  refuse(file: SourceFile): Promise<void>;
  /**
   * The page's verdict on the pending copy; the caller has checked that the copy is the pending one. `judged` is the import
   * that waited when the page was served the copy, null for a leftover's; left out, it is the running one. Any other import
   * is left alone, and so is one that is already ending.
   */
  loaded(
    msg: Extract<WebToNative, { type: "loaded" }>,
    judged?: RunningImport | null,
  ): Promise<void>;
  /**
   * The page died: an import that waits for its verdict is abandoned, and a share queued behind it is dropped. One whose
   * file is still being picked or copied goes on, since the page never had its copy, and so does one that is already
   * ending; the share queued behind either is taken when it ends. While a restore runs, a pending copy that seems to be
   * missing may be the one it is staging. `dying` is the import that waited when the page died; left out, the one that
   * waits now.
   */
  processGone(restoring: boolean, dying?: RunningImport | null): Promise<void>;
  /**
   * A store read failed while the page was being served this import's copy (null: some other copy, or none): if it still
   * waits for the verdict it is ended and the user told. Another import is left alone.
   */
  fail(served: RunningImport | null): Promise<void>;
  /** The import that waits for the page's verdict; null when there is none or it is already ending. */
  waiting(): RunningImport | null;
  /**
   * The store no longer gives this import's staged copy, so no verdict can come: it is ended and the user told.
   * Another import, or one already ending, is left alone. Not while a restore runs: this clears the pending copy,
   * which may be the restore's.
   */
  copyGone(lost: RunningImport): Promise<void>;
}

export function createImportFlow(deps: ImportFlowDeps): ImportFlow {
  const { store } = deps;

  let running: RunningImport | null = null;
  let pendingShare: SourceFile | null = null;
  // Two files the flow has taken in can have one address, and one release would delete the copy the other still needs
  // (a queued share's, or the one a running import is still reading). Each holds its uri until the flow is done with it,
  // and the copy goes with the last holder. `own` is the holder the app made the copy for, since another can be the last.
  const holders = new Map<string, { files: Set<SourceFile>; own: SourceFile | null }>();

  function clearRunning(): void {
    running = null;
    deps.setBusy(false);
  }

  const waiting = () => (running?.step === "waiting" ? running : null);

  async function endImport(): Promise<void> {
    clearRunning();
    const queued = pendingShare;
    pendingShare = null;
    if (queued) {
      await handleIncoming(queued);
    }
  }

  // For a notice about a dropped copy, once the page is reloaded. A queued notice waits for the next `ready`; a
  // waiting share is taken before that and reloads the page again, so the notice would land on the share's page.
  function tellAfterRemount(text: string): void {
    if (pendingShare) deps.notify(text);
    else deps.queueNotice(text);
  }

  // A promote that failed without saving the new fog leaves the copy pending and the page showing it, and the next
  // start's recover would drop it and tell the user a second time. So the copy goes now and the previous fog comes back, with one notice.
  async function dropUnkeptCopy(): Promise<void> {
    try {
      await store.discardPending();
    } catch (e) {
      // The copy stays, and a remount would serve it as the pending copy again and let the page's next verdict keep
      // it after the user was told it failed. The page is left alone and the next start drops the copy.
      warnClass("import", "could not drop an import it could not keep", e);
      deps.notify(COPY.importFailed);
      await endImport();
      return;
    }
    // The previous fog comes back before a queued share is taken, or the page keeps showing the dropped copy for as
    // long as that share's question is open and the share's own remount is followed by a second one.
    try {
      await deps.remount();
      tellAfterRemount(COPY.importFailed);
    } catch (e) {
      warnClass("import", "could not reload after an import it could not keep", e);
      deps.notify(COPY.importFailed);
    }
    await endImport();
  }

  // Asked before a shared file, or a copy with damaged tiles, replaces anything. A store that cannot answer may hold a
  // saved copy.
  async function mayHaveSavedCopy(): Promise<boolean> {
    try {
      return (await store.current()) !== null;
    } catch (e) {
      warnClass("import", "could not ask for the saved fog", e);
      return true;
    }
  }

  // The import took effect, so it ends as one that did: nothing is dropped from the page and nothing is said.
  // pending.json and the zips no pointer keeps are cleared if they can be. An old pointer a failed promote left is
  // removed by the next start's recover (the highest pointer is the current one meanwhile), which also drops a
  // pending.json that stayed (the removal failed twice) and, seeing that copy is the saved one, does not say the import failed.
  async function settleKeptImport(): Promise<void> {
    try {
      await store.discardPending();
    } catch (e) {
      warnClass("import", "could not clear what a kept import left behind", e);
    }
    await endImport();
  }

  function hold(file: SourceFile): void {
    const held = holders.get(file.uri) ?? { files: new Set<SourceFile>(), own: null };
    held.files.add(file);
    if (file.ownCopy) held.own = file;
    holders.set(file.uri, held);
  }

  // A copy the app made of the user's location history must not stay in the cache; a failed release leaves only that
  // copy behind, so it is logged and the outcome the user was told stands.
  async function release(file: SourceFile): Promise<void> {
    const held = holders.get(file.uri);
    if (held) {
      held.files.delete(file);
      if (held.files.size > 0) return;
      holders.delete(file.uri);
    }
    try {
      await deps.releaseSource(held?.own ?? file);
    } catch (e) {
      warnClass("import", "could not release a source file", e);
    }
  }

  // A failure is a toast (`notify`): a queued notice would wait for some later `ready` and show a stale failure then.
  async function doImport(
    mine: RunningImport,
    file: SourceFile,
    source: "picker" | "share",
  ): Promise<boolean> {
    mine.step = "copying";
    deps.setBusy(true);
    try {
      await store.beginImport(file, source);
    } catch (e) {
      warnClass("import", "could not begin an import", e);
      await release(file);
      deps.notify(COPY.importFailed);
      return false;
    }
    await release(file);
    // In one step with the reload: the page there is until then was never served the copy, so its death ends nothing.
    mine.step = "waiting";
    try {
      await deps.remount();
      return true;
    } catch (e) {
      warnClass("import", "could not show an import", e);
      // The native remount is a state bump that does not throw today; should one fail, the copy goes, or the
      // next `ready` would load the import the user was just told had failed.
      try {
        await store.discardPending();
      } catch (e2) {
        warnClass("import", "could not drop an import it could not show", e2);
      }
      deps.notify(COPY.importFailed);
      return false;
    }
  }

  // Only the share that reached the queue last is kept (an older share whose question was confirmed later replaces a
  // newer one); the one it replaces will never run, so it is released now.
  async function queueShare(file: SourceFile): Promise<void> {
    const replaced = pendingShare;
    pendingShare = file;
    if (replaced && replaced !== file) await release(replaced);
  }

  async function handleIncoming(file: SourceFile): Promise<void> {
    hold(file);
    try {
      await incoming(file);
    } catch (e) {
      warnClass("import", "could not take a shared file", e);
      // Nothing is cleared: a throw comes before this share takes the import (`doImport` catches its own),
      // so any import active now belongs to a pick or an earlier share.
      await release(file);
      deps.notify(COPY.importFailed);
    }
  }

  async function incoming(file: SourceFile): Promise<void> {
    if (!acceptIncoming(file.name)) {
      deps.notify(COPY.zipOnly);
      await release(file);
      return;
    }
    if (running) {
      await queueShare(file);
      return;
    }
    if (await mayHaveSavedCopy()) {
      const confirmed = await deps.confirmReplace(file.name);
      if (!confirmed) {
        await release(file);
        return;
      }
    }
    // A pick or another share can have started while the store read and the question were open: two imports must
    // never run at once, so this one waits its turn (`endImport` takes it and asks again).
    if (running) {
      await queueShare(file);
      return;
    }
    running = { step: "copying" };
    const ok = await doImport(running, file, "share");
    if (!ok) await endImport();
  }

  return {
    active: () => running !== null,

    async pick() {
      if (running) return;
      const mine: RunningImport = { step: "choosing" };
      running = mine;
      // Every exit that ends the import without a verdict hands over a share that queued meanwhile, or it would wait
      // for an unrelated import to finish.
      try {
        const file = await deps.pickFile();
        if (!file) {
          await endImport();
          return;
        }
        hold(file);
        if (!acceptIncoming(file.name)) {
          deps.notify(COPY.zipOnly);
          await release(file);
          await endImport();
          return;
        }
        const ok = await doImport(mine, file, "picker");
        if (!ok) await endImport();
      } catch (e) {
        warnClass("import", "could not pick a file", e);
        deps.notify(COPY.importFailed);
        await endImport();
      }
    },

    incoming: handleIncoming,

    async refuse(file) {
      hold(file);
      await release(file);
    },

    async loaded(msg, judged = running) {
      // The page's death or a missing copy can have claimed the import while the controller was still reading the store.
      // One that copies its file is about to put it in the place of a leftover, and a drop now would take that instead.
      if (running?.step === "ending" || running?.step === "copying") return;
      const mine = waiting();
      if (!mine) {
        // A pending copy served while no import is waiting for a verdict is one the user was told had failed (a discard
        // that failed, a restore whose promote failed, a store read that ended an import), or one that an earlier start
        // left and this one could not tell of; an import still choosing its file has staged nothing. A verdict on it must
        // not keep it.
        let dropped: "untold" | undefined;
        try {
          dropped = await store.discardPending();
        } catch (e) {
          // No remount: it would serve the same copy again.
          warnClass("import", "could not drop a leftover import", e);
          return;
        }
        // The page is showing the copy that was just dropped.
        try {
          await deps.remount();
          if (dropped === "untold") tellAfterRemount(COPY.importFailed);
        } catch (e) {
          warnClass("import", "could not reload after dropping a leftover import", e);
          if (dropped === "untold") deps.notify(COPY.importFailed);
        }
        return;
      }
      if (judged !== mine) return;
      mine.step = "ending";
      // A copy with tiles that could not be read would drop their fog from the saved one, so it only stands where
      // nothing is saved.
      const damaged = msg.ok ? (msg.corrupt ?? 0) : 0;
      const keep = msg.ok && !(damaged > 0 && (await mayHaveSavedCopy()));
      // What the copy is before the promote, to tell afterwards whether the saved fog became it.
      let staged: CopyMeta | null = null;
      try {
        if (keep) {
          staged = await store.pending();
          await store.promotePending();
        } else await store.discardPending();
      } catch (e) {
        if (keep) {
          warnClass("import", "could not keep an import", e);
          if (await isSavedCopy(store, staged, "import")) {
            await settleKeptImport();
            return;
          }
          await dropUnkeptCopy();
          return;
        }
        // No remount: after a failed discard the page would be handed the same bad copy again.
        warnClass("import", "could not drop a bad import", e);
        deps.notify(COPY.importFailed);
        await endImport();
        return;
      }
      if (keep) {
        await endImport();
        return;
      }
      // The page goes back to the saved fog before a queued share is taken, or the share's question would sit over
      // the dropped copy. With a share waiting the person is told by toast, at once (`tellAfterRemount`).
      const why = msg.ok ? COPY.damagedTiles(damaged) : LOAD_FAILURE_COPY[msg.reason];
      try {
        await deps.remount();
        tellAfterRemount(why);
      } catch (e) {
        warnClass("import", "could not reload after a bad import", e);
        deps.notify(why);
      }
      await endImport();
    },

    async fail(served) {
      if (!served || waiting() !== served) return;
      deps.notify(COPY.importFailed);
      await endImport();
    },

    waiting,

    async copyGone(lost) {
      if (waiting() !== lost) return;
      lost.step = "ending";
      console.warn("crossfog: import the staged copy is missing or cannot be read");
      deps.notify(COPY.importFailed);
      // A pending.json that does not parse would make the next start say again that the import failed. Before the
      // import ends, since a queued share stages its own.
      try {
        await store.discardPending();
      } catch (e) {
        warnClass("import", "could not clear a copy that cannot be read", e);
      }
      await endImport();
    },

    async processGone(restoring, dying = waiting()) {
      if (!dying) return;
      // While a restore runs a missing copy may be its own, staged after this look. One that cannot be read may still be
      // on disk, and the next `ready` would serve it with no import running, so it is dropped unread.
      let missing = false;
      try {
        missing = (await store.pending()) === null;
      } catch (e) {
        warnClass("import", "could not read an interrupted import", e);
      }
      // Looked at after the read, with no await before the claim. An import that a verdict or `copyGone` has claimed is
      // theirs to end, its queued share and its busy state included; and what is pending after one that ended during the
      // read may be the next import's. (One that `fail()` ended leaves its pending.json.)
      if (waiting() !== dying) return;
      dying.step = "ending";
      try {
        if (!(missing && restoring)) await store.discardPending();
      } catch (e) {
        warnClass("import", "could not drop an interrupted import", e);
      }
      // Said once whether or not the copy could be dropped: the import has failed either way.
      deps.queueNotice(COPY.importFailed);
      clearRunning();
      // The queued share will never run, so it is released like every other dropped share (`release` logs a failure by
      // class and carries on).
      const queued = pendingShare;
      pendingShare = null;
      if (queued) await release(queued);
    },
  };
}
