import { type Handlers, handlerFor } from "./bridge/handlers.js";
import { openLink } from "./bridge/openLink.js";
import type { NativeToWeb, WebToNative } from "./bridge/protocol.js";
import { COPY } from "./copy.js";
import { createImportFlow, type RunningImport } from "./flows/importFlow.js";
import type { Flows } from "./flows/types.js";
import { warnClass } from "./flows/warn.js";
import type { FileStore } from "./fog/fileStore.js";
import type { ReloadGuard } from "./fog/reloadGuard.js";
import type { CopyMeta, FogStore, SourceFile } from "./fog/store.js";
import { zipName } from "./fog/store.js";
import { streamCopy } from "./fog/transfer.js";

export interface ControllerDeps {
  store: FogStore;
  guard: ReloadGuard;
  fs: FileStore;
  send(msg: NativeToWeb): void;
  /** Loads the page anew. Each message and death of it is reported with this number; the page at the start is number 0. */
  remount(load: number): void;
  pickFile(): Promise<SourceFile | null>;
  confirmReplace(name: string): Promise<boolean>;
  confirmClear(): Promise<boolean>;
  notify(text: string): void;
  shareExport(file: { filename: string; mime: string; text: string }): Promise<void>;
  openExternal(url: string): Promise<void>;
  openAbout(): void;
  openPairing(): void;
  exitApp(): void;
  releaseSource(file: SourceFile): Promise<void>;
  setBusy(on: boolean): void;
  now(): number;
  chunkBytes: number;
  flows: Flows;
  /** Wired only when `__DEV__` is true; the controller ignores `devAddActivity` without it. */
  devAddActivity?: () => Promise<void>;
}

export interface Controller {
  start(): Promise<void>;
  /** `load` is the number of the page that posted it; left out, the page there is now. */
  onWebMessage(msg: WebToNative, load?: number): Promise<void>;
  onIncoming(file: SourceFile): Promise<void>;
  /** `load` is the number of the page that died; left out, the page there is now. */
  onProcessGone(load?: number): Promise<void>;
  onBackPressed(): void;
}

/** A copy the page was told to load. */
interface ServedCopy {
  fingerprint: string;
  /**
   * The import that waited when the page was served its pending copy; null for the saved copy, which can be the same file, so
   * the fingerprint alone does not say which of the two a verdict is on.
   */
  waiting: RunningImport | null;
  /** The guard counted this start and none of the copy has been sent, so a copy that cannot be read is taken back. */
  countedUnsent: boolean;
  /** It could not be sent, so the page gives no verdict on it. */
  unsendable: boolean;
  /** Aborted when the page dies, is reloaded or gives its verdict: every request for the copy stops, at any point. */
  requests: AbortController;
}

/**
 * One load of the page. A handler takes it when it starts, and once it is `over` (dead or replaced) sends nothing and notes
 * nothing more: what it was reading is then for the next page to ask again.
 */
interface Page {
  load: number;
  ready: boolean;
  over: boolean;
  copy: ServedCopy | null;
  /** How many of the waiting notices it was sent, from the first on, and when. They stay in the queue until it showed them. */
  told: number;
  toldAt: number;
}

const newPage = (load: number): Page => ({
  load,
  ready: false,
  over: false,
  copy: null,
  told: 0,
  toldAt: 0,
});

// A page can be dead for a moment before the phone hears of it, so one that ends without a verdict has shown a notice only
// if it was there for a while after it.
const SHOWN_MS = 3_000;

// The messages that say something of the page itself or of what it was served. The others are what the user asked for, and
// hold whichever page posted them.
const OF_ONE_PAGE: ReadonlySet<WebToNative["type"]> = new Set(["ready", "needBytes", "loaded"]);

export function createController(deps: ControllerDeps): Controller {
  const { store, guard, fs } = deps;

  let started: Promise<void> | null = null;
  let page = newPage(0);
  const noticeQueue: string[] = [];

  let lastBackAt: number | null = null;
  // The restore stages and promotes the saved fog itself; an import or a clear meanwhile would overwrite it.
  let restoring = false;

  function leaveOnSecondBack(): void {
    const now = deps.now();
    if (lastBackAt !== null && now - lastBackAt < 2000) {
      lastBackAt = null;
      deps.exitApp();
    } else {
      lastBackAt = now;
      deps.notify(COPY.pressBackAgain);
    }
  }

  function queueNotice(text: string): void {
    noticeQueue.push(text);
  }

  function flushNotices(p: Page): void {
    const untold = noticeQueue.slice(p.told);
    if (!untold.length) return;
    for (const text of untold) deps.send({ v: 1, type: "notice", text });
    p.told = noticeQueue.length;
    p.toldAt = deps.now();
  }

  function noticesShown(p: Page): void {
    noticeQueue.splice(0, p.told);
    p.told = 0;
  }

  // The guard is for a page that dies of its copy, which one that never got it cannot have done.
  async function notSent(copy: ServedCopy): Promise<void> {
    copy.unsendable = true;
    if (!copy.countedUnsent) return;
    copy.countedUnsent = false;
    try {
      await guard.notSent(copy.fingerprint);
    } catch (e) {
      warnClass("controller", "could not take back a reload attempt", e);
    }
  }

  // Not a reason to end an import: at worst the next starts count from an attempt too many.
  async function clearAttempts(fingerprint: string): Promise<void> {
    try {
      await guard.onLoaded(fingerprint);
    } catch (e) {
      warnClass("controller", "could not clear the reload attempts", e);
    }
  }

  function endPage(): void {
    page.over = true;
    page.copy?.requests.abort();
  }

  async function doRemount(): Promise<void> {
    // One that died before its verdict may have died of its copy at once, however late the phone heard of it. One that died
    // after it passes too, but `handleLoaded` has counted its notices as shown by then.
    const diedLoading = page.over && page.copy && !page.copy.unsendable;
    if (!diedLoading && deps.now() - page.toldAt >= SHOWN_MS) noticesShown(page);
    endPage();
    page = newPage(page.load + 1);
    deps.remount(page.load);
  }

  const importFlow = createImportFlow({
    store,
    pickFile: deps.pickFile,
    confirmReplace: deps.confirmReplace,
    notify: deps.notify,
    releaseSource: deps.releaseSource,
    setBusy: deps.setBusy,
    queueNotice,
    remount: doRemount,
  });

  // WebShell does not await onWebMessage: a store read that rejects here would be unhandled and leave the
  // import busy until the app restarts.
  async function storeReadFailed(
    p: Page,
    what: string,
    e: unknown,
    served: RunningImport | null,
  ): Promise<void> {
    warnClass("controller", what, e);
    if (!p.over) await importFlow.fail(served);
  }

  async function handleReady(): Promise<void> {
    const p = page;
    p.ready = true;
    // One that is being ended decides which copy is the saved one.
    await importFlow.ended();
    // Asked before the store is: an import that stages its copy during the read is not one whose copy is gone.
    const waiting = importFlow.waiting();
    let staged = true;
    try {
      staged = await sendReload(p, waiting);
    } catch (e) {
      await storeReadFailed(p, "could not read the saved fog on ready", e, waiting);
    }
    if (p.over) return;
    // Runs after a failed read too: the history, unreadable count and link status wait on it, and the page sends
    // no verdict to wait for (`none` would clear its cached fog, so none is sent).
    flushNotices(p);
    // Beside the flows, not before them: a share queued behind the import asks its question before `copyGone` ends.
    // While a restore runs the pending copy is the restore's, and the `ready` after it looks again.
    await Promise.all([
      waiting && !staged && !restoring ? importFlow.copyGone(waiting) : null,
      deps.flows.ready(),
    ]);
  }

  /**
   * False when there is no pending copy to serve. It is served only to the page that an import waits for: any other one was
   * told as failed, or is for a start to tell of, and must neither stand for the saved fog nor be kept.
   */
  async function sendReload(p: Page, waiting: RunningImport | null): Promise<boolean> {
    const pending = waiting ? await store.pending() : null;
    const current = pending ? null : await store.current();
    const meta = pending ?? current;
    const suspended =
      current !== null && !p.over && (await guard.beforeReload(current.sha256)) === "suspended";
    if (p.over) return true;
    if (meta && !suspended) {
      p.copy = {
        fingerprint: meta.sha256,
        waiting: pending ? waiting : null,
        countedUnsent: pending === null,
        unsendable: false,
        requests: new AbortController(),
      };
      deps.send({
        v: 1,
        type: "reload",
        fingerprint: meta.sha256,
        name: meta.name,
        savedAt: meta.savedAt,
        size: meta.size,
        role: pending ? "pending" : "current",
      });
    } else {
      p.copy = null;
      deps.send(
        meta ? { v: 1, type: "reloadSuspended", savedAt: meta.savedAt } : { v: 1, type: "none" },
      );
    }
    return pending !== null;
  }

  async function handleNeedBytes(fingerprint: string): Promise<void> {
    const p = page;
    const { copy } = p;
    if (copy?.fingerprint !== fingerprint || copy.requests.signal.aborted) {
      console.warn("crossfog: controller the page asked for a copy it is not being served");
      return;
    }
    const { signal } = copy.requests;
    // Once stopped, the import is the new page's, the verdict's or `processGone`'s to end.
    const failed = async (what: string, e: unknown): Promise<void> => {
      if (signal.aborted) warnClass("controller", what, e);
      else await Promise.all([storeReadFailed(p, what, e, copy.waiting), notSent(copy)]);
    };
    let meta: CopyMeta | null;
    try {
      // An import's copy is looked for as the pending one first: a promote writes the pointer before it removes
      // pending.json, so one of the two reads has it. The saved copy needs no pending.json, which may not be readable.
      meta = copy.waiting ? await store.pending() : null;
      if (meta?.sha256 !== fingerprint) meta = await store.current();
      if (meta?.sha256 !== fingerprint) meta = null;
    } catch (e) {
      await failed("could not read the saved fog for the page", e);
      return;
    }
    if (signal.aborted) return;
    if (!meta) {
      console.warn("crossfog: controller the page asked for a copy the store no longer has");
      // An import that waits on another copy is not over, and while a restore runs the pending copy is the restore's.
      await Promise.all([
        copy.waiting && !restoring ? importFlow.copyGone(copy.waiting) : null,
        notSent(copy),
      ]);
      return;
    }
    try {
      await streamCopy({
        fs,
        zipName: zipName(meta),
        fingerprint,
        send: (msg) => {
          copy.countedUnsent = false;
          deps.send(msg);
        },
        chunkBytes: deps.chunkBytes,
        signal,
      });
    } catch (e) {
      await failed("could not send the saved fog to the page", e);
    }
  }

  async function handleLoaded(msg: Extract<WebToNative, { type: "loaded" }>): Promise<void> {
    // Several reasons are worded alike for the user. Before the pending copy is looked up, so a saved copy that
    // fails is logged too; the reason is one of the bridge's fixed set.
    if (!msg.ok)
      console.warn("crossfog: controller the page could not load the saved fog", msg.reason);
    // Taken before the store is read: the page can be reloaded and served another copy meanwhile.
    const p = page;
    const copy = p.copy?.fingerprint === msg.fingerprint ? p.copy : null;
    // The page has its verdict, so a stream still sending to it has nothing left to fail. Before the store is read too:
    // a throw from it meanwhile would end the import a second time.
    copy?.requests.abort();
    if (copy) noticesShown(p);
    if (!copy?.waiting) {
      await clearAttempts(msg.fingerprint);
      return;
    }
    try {
      const pending = await store.pending();
      if (pending?.sha256 !== msg.fingerprint) {
        await clearAttempts(msg.fingerprint);
        return;
      }
    } catch (e) {
      await storeReadFailed(p, "could not read the saved fog on loaded", e, copy.waiting);
      return;
    }
    // The pending copy can be the restore's, when a share's import began beside it: a verdict must not take it from under
    // the restore, which promotes it itself.
    if (restoring) return;
    // The saved copy the page died on can be this same file, and it has loaded now. Beside the import's end, not
    // before it: the import must not wait undecided for longer.
    await Promise.all([
      importFlow.loaded(msg, copy.waiting),
      msg.ok ? clearAttempts(msg.fingerprint) : null,
    ]);
  }

  const handlers = {
    ready: () => handleReady(),
    needBytes: (msg) => handleNeedBytes(msg.fingerprint),
    loaded: (msg) => handleLoaded(msg),
    pickBackup: async () => {
      if (restoring) {
        deps.notify(COPY.restoreRunning);
        return;
      }
      await importFlow.pick();
    },
    clearSavedFog: async () => {
      if (importFlow.active()) return;
      if (restoring) {
        deps.notify(COPY.restoreRunning);
        return;
      }
      if (await deps.confirmClear()) {
        await store.clear();
        await guard.reset();
        await doRemount();
      }
    },
    retryReload: async () => {
      await guard.reset();
      await doRemount();
    },
    export: async (msg) => {
      try {
        await deps.shareExport({ filename: msg.filename, mime: msg.mime, text: msg.text });
      } catch {
        deps.notify(COPY.exportFailed);
      }
    },
    openExternal: (msg) => openLink(msg.url, deps.openExternal, deps.notify),
    openAbout: () => {
      deps.openAbout();
    },
    openPairing: () => {
      deps.openPairing();
    },
    sendRoute: (msg) => deps.flows.sendRoute(msg.route),
    needTrack: (msg) => deps.flows.needTrack(msg.activityId),
    deleteActivity: (msg) => deps.flows.deleteActivity(msg.activityId),
    retryHistory: () => deps.flows.retryHistory(),
    exportBinary: async (msg) => {
      const { v: _v, type: _type, ...exportChunk } = msg;
      await deps.flows.exportBinary?.(exportChunk);
    },
    backup: () => deps.flows.backup?.(),
    restore: async () => {
      // Only the call that set `restoring` may clear it, so a second one must not reach the `finally` below.
      if (restoring) {
        deps.notify(COPY.restoreRunning);
        return;
      }
      if (importFlow.active()) {
        deps.notify(COPY.restoreBusy);
        return;
      }
      restoring = true;
      try {
        if (await deps.flows.restore?.()) {
          await guard.reset();
          await doRemount();
        }
      } finally {
        restoring = false;
      }
    },
    settings: (msg) => deps.flows.settings?.(msg.json),
    settingsApplied: () => deps.flows.settingsApplied?.(),
    devAddActivity: async () => {
      if (__DEV__) await deps.devAddActivity?.();
    },
    "back:result": (msg) => {
      if (!msg.handled) leaveOnSecondBack();
    },
  } satisfies Handlers<WebToNative>;

  // Every message, share and death of the page waits for it, so it settles whatever happens to the files.
  async function cleanUp(): Promise<void> {
    try {
      const { discardedPending } = await store.recover();
      if (!discardedPending) return;
      console.warn("crossfog: controller dropped an import that was not finished");
      queueNotice(COPY.importFailed);
    } catch (e) {
      warnClass("controller", "could not clean up the fog folder", e);
    }
  }

  return {
    start() {
      started ??= cleanUp();
      return started;
    },

    async onWebMessage(msg: WebToNative, load = page.load) {
      await started;
      if (load !== page.load && OF_ONE_PAGE.has(msg.type)) {
        console.warn(
          "crossfog: controller a message came late, of a page that was replaced",
          msg.type,
        );
        // The reload count is the file's, whichever page loaded it.
        if (msg.type === "loaded") await clearAttempts(msg.fingerprint);
        return;
      }
      // A parsed message always has a handler (the map is checked against the union); the lookup tolerates one
      // that was not parsed, which is ignored.
      await handlerFor(handlers, msg)?.();
    },

    async onIncoming(file: SourceFile) {
      await started;
      if (restoring) {
        deps.notify(COPY.restoreRunning);
        // Through the flow, not `deps.releaseSource`: a share of the same file may be waiting on its replace question.
        await importFlow.refuse(file);
        return;
      }
      await importFlow.incoming(file);
    },

    async onProcessGone(load = page.load) {
      // Every WebView of a renderer that died says so, one that has just been replaced too.
      if (load !== page.load || page.over) return;
      // First: a request that fails while the import is being dropped would end it a second time, and a `ready` still
      // running would send the notice of it to nobody.
      endPage();
      // Taken before the wait: an import that stages its copy during it is one this page never had.
      const dying = importFlow.waiting();
      await started;
      await importFlow.processGone(restoring, dying);
      await doRemount();
    },

    onBackPressed() {
      // A page that cannot answer has nothing open that Back could close.
      if (page.ready && !page.over) deps.send({ v: 1, type: "back" });
      else leaveOnSecondBack();
    },
  };
}
