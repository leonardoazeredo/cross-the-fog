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

/** An import whose copy is staged and with the page. `ending` once something is ending it, so nothing else does. */
interface WaitingImport {
  ending: boolean;
}

/** `notify`, `queueNotice` and `setBusy` must not throw: the import's own failure handling calls them. */
export interface ImportFlowDeps {
  store: FogStore;
  pickFile(): Promise<SourceFile | null>;
  confirmReplace(name: string): Promise<boolean>;
  notify(text: string): void;
  releaseSource(uri: string): Promise<void>;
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
  /** A share the caller turned away: its cached copy is released like any dropped share's, so a file another share still holds stays. */
  refuse(file: SourceFile): Promise<void>;
  /**
   * The page's verdict on the pending copy; the caller has checked that the copy is the pending one. Nothing is done
   * for an import that is already ending.
   */
  loaded(msg: Extract<WebToNative, { type: "loaded" }>): Promise<void>;
  /**
   * The page died: an import in progress (picking, or waiting for the verdict) is abandoned, and a share queued behind
   * it is dropped. One that is already ending is left whole, so its queued share is taken when it ends. While a
   * restore runs, a pending copy that seems to be missing may be the one it is staging.
   */
  processGone(restoring: boolean): Promise<void>;
  /**
   * A store read failed while the page was being served: an import waiting for the page's verdict is ended
   * and the user told; one still picking or being taken is left alone, and with none running nothing is said.
   */
  fail(): Promise<void>;
  /** The import that waits for the page's verdict, for `copyGone`; null when there is none or it is already ending. */
  waiting(): WaitingImport | null;
  /**
   * The store no longer gives this import's staged copy, so no verdict can come: it is ended and the user told.
   * Another import, or one already ending, is left alone. Not while a restore runs: this clears the pending copy,
   * which may be the restore's.
   */
  copyGone(lost: WaitingImport): Promise<void>;
}

export function createImportFlow(deps: ImportFlowDeps): ImportFlow {
  const { store } = deps;

  let importActive = false;
  let pendingShare: SourceFile | null = null;
  // The share intent names its cache copy after the file, so two shares of one file are one path and one release
  // would delete the other's copy (a queued share's, or the one a running import is still reading). Every share the
  // flow has taken in holds its uri until it is done with it, and the file goes with the last holder.
  const holders = new Map<string, Set<SourceFile>>();
  // Set once the copy is staged and the page has it; only from here can the controller's store reads fail the import.
  let awaitingVerdict: WaitingImport | null = null;

  function clearImportActive(): void {
    importActive = false;
    awaitingVerdict = null;
    deps.setBusy(false);
  }

  async function endImport(): Promise<void> {
    clearImportActive();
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

  // Asked before a copy with damaged tiles replaces anything. A store that cannot answer may hold a saved copy.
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
    const set = holders.get(file.uri) ?? new Set<SourceFile>();
    set.add(file);
    holders.set(file.uri, set);
  }

  // The cached source is a copy of the user's location history; a failed release leaves only that copy behind,
  // so it is logged and the outcome the user was told stands.
  async function release(file: SourceFile): Promise<void> {
    const others = holders.get(file.uri);
    if (others) {
      others.delete(file);
      if (others.size > 0) return;
      holders.delete(file.uri);
    }
    try {
      await deps.releaseSource(file.uri);
    } catch (e) {
      warnClass("import", "could not release a source file", e);
    }
  }

  // A failure is a toast (`notify`): a queued notice would wait for some later `ready` and show a stale failure then.
  async function doImport(file: SourceFile, source: "picker" | "share"): Promise<boolean> {
    hold(file);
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
    awaitingVerdict = { ending: false };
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
  // newer one); the one it replaces will never run, so its cached copy goes now.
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
    if (importActive) {
      await queueShare(file);
      return;
    }
    const current = await store.current();
    if (current) {
      const confirmed = await deps.confirmReplace(file.name);
      if (!confirmed) {
        await release(file);
        return;
      }
    }
    // A pick or another share can have started while the store read and the question were open: two imports must
    // never run at once, so this one waits its turn (`endImport` takes it and asks again).
    if (importActive) {
      await queueShare(file);
      return;
    }
    importActive = true;
    const ok = await doImport(file, "share");
    if (!ok) await endImport();
  }

  return {
    active: () => importActive,

    async pick() {
      if (importActive) return;
      importActive = true;
      // Every exit that ends the import without a verdict hands over a share that queued meanwhile, or it would wait
      // for an unrelated import to finish.
      try {
        const file = await deps.pickFile();
        if (!file) {
          await endImport();
          return;
        }
        if (!acceptIncoming(file.name)) {
          deps.notify(COPY.zipOnly);
          await endImport();
          return;
        }
        const ok = await doImport(file, "picker");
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

    async loaded(msg) {
      if (!awaitingVerdict) {
        // A pending copy served while no import is waiting for a verdict is one the user was told had failed (a discard
        // that failed, a restore whose promote failed, a store read that ended an import); an import still choosing its
        // file has staged nothing. A verdict on it must not keep it.
        try {
          await store.discardPending();
        } catch (e) {
          // No remount: it would serve the same copy again.
          warnClass("import", "could not drop a leftover import", e);
          return;
        }
        // The page is showing the copy that was just dropped.
        try {
          await deps.remount();
        } catch (e) {
          warnClass("import", "could not reload after dropping a leftover import", e);
        }
        return;
      }
      // The page's death or a missing copy can have claimed it while the controller was still reading the store.
      if (awaitingVerdict.ending) return;
      awaitingVerdict.ending = true;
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

    async fail() {
      if (!awaitingVerdict || awaitingVerdict.ending) return;
      deps.notify(COPY.importFailed);
      await endImport();
    },

    waiting: () => (awaitingVerdict?.ending ? null : awaitingVerdict),

    async copyGone(lost) {
      if (awaitingVerdict !== lost || lost.ending) return;
      lost.ending = true;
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

    async processGone(restoring) {
      if (!importActive) return;
      const atDeath = awaitingVerdict;
      // A pending copy that cannot be read may still be on disk, and the next `ready` would serve it with no import
      // active, so it is dropped unread.
      let pending: CopyMeta | null = null;
      let unreadable = false;
      try {
        pending = await store.pending();
      } catch (e) {
        warnClass("import", "could not read an interrupted import", e);
        unreadable = true;
      }
      // Looked at after the read, with no await before the claim below. An import that a verdict or `copyGone` has
      // claimed is theirs to end, its queued share and its busy state included. One that ended during the read is left
      // alone too: what is pending now may be the next import's. (One that `fail()` ended leaves its pending.json.)
      if (awaitingVerdict?.ending || (atDeath && awaitingVerdict !== atDeath)) return;
      // Staged, not yet decided, and the store gives no copy: pending.json is missing or does not parse.
      const lost = !pending && !unreadable && awaitingVerdict !== null;
      if (pending || unreadable || lost) {
        if (awaitingVerdict) awaitingVerdict.ending = true;
        try {
          if (!(lost && restoring)) await store.discardPending();
        } catch (e) {
          warnClass("import", "could not drop an interrupted import", e);
        }
        // Said once whether or not the copy could be dropped: the import has failed either way.
        deps.queueNotice(COPY.importFailed);
      }
      clearImportActive();
      // The queued share will never run, and its cached source is a copy of the user's location history, so it
      // is released like every other dropped share (`release` logs a failure by class and carries on).
      const queued = pendingShare;
      pendingShare = null;
      if (queued) await release(queued);
    },
  };
}
