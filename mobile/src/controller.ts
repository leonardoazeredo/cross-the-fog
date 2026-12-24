import { type Handlers, handlerFor } from "./bridge/handlers.js";
import { openLink } from "./bridge/openLink.js";
import type { NativeToWeb, WebToNative } from "./bridge/protocol.js";
import { COPY } from "./copy.js";
import { createImportFlow } from "./flows/importFlow.js";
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
  remount(): void;
  pickFile(): Promise<SourceFile | null>;
  confirmReplace(name: string): Promise<boolean>;
  confirmClear(): Promise<boolean>;
  notify(text: string): void;
  shareExport(file: { filename: string; mime: string; text: string }): Promise<void>;
  openExternal(url: string): Promise<void>;
  openAbout(): void;
  openPairing(): void;
  exitApp(): void;
  releaseSource(uri: string): Promise<void>;
  setBusy(on: boolean): void;
  now(): number;
  chunkBytes: number;
  flows: Flows;
  /** Wired only when `__DEV__` is true; the controller ignores `devAddActivity` without it. */
  devAddActivity?: () => Promise<void>;
}

export interface Controller {
  start(): Promise<void>;
  onWebMessage(msg: WebToNative): Promise<void>;
  onIncoming(file: SourceFile): Promise<void>;
  onProcessGone(): Promise<void>;
  onBackPressed(): void;
}

export function createController(deps: ControllerDeps): Controller {
  const { store, guard, fs } = deps;

  let started: Promise<void> | null = null;
  let startResolve!: () => void;
  let pageReady = false;
  const noticeQueue: string[] = [];

  let activeFingerprint: string | null = null;
  let activeAbort: AbortController | null = null;
  // The copy this page was served as the pending one. The saved copy can be the same file, so the fingerprint alone
  // does not say which of the two a verdict is on.
  let servedPending: string | null = null;
  // The guard counted this page's start and none of the copy has been sent, so a copy that cannot be read is taken back.
  let countedUnsent = false;

  let lastBackAt: number | null = null;
  // The restore stages and promotes the saved fog itself; an import or a clear meanwhile would overwrite it.
  let restoring = false;

  function sendMsg(msg: NativeToWeb): void {
    if (pageReady) deps.send(msg);
  }

  function queueNotice(text: string): void {
    noticeQueue.push(text);
  }

  // A page that died or is being reloaded cannot show them, so they wait for the next one's `ready`.
  function flushNotices(): void {
    if (!pageReady) return;
    for (const text of noticeQueue.splice(0)) {
      deps.send({ v: 1, type: "notice", text });
    }
  }

  // Also forgets the copy, so a `needBytes` that arrives afterwards starts nothing.
  function stopPageRequests(): void {
    activeAbort?.abort();
    activeAbort = null;
    activeFingerprint = null;
    countedUnsent = false;
  }

  // The guard is for a page that dies of its copy, which one that never got it cannot have done.
  async function takeBackAttempt(fingerprint: string): Promise<void> {
    if (!countedUnsent) return;
    countedUnsent = false;
    try {
      await guard.notSent(fingerprint);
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

  async function doRemount(): Promise<void> {
    stopPageRequests();
    servedPending = null;
    pageReady = false;
    deps.remount();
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
  async function storeReadFailed(what: string, e: unknown): Promise<void> {
    warnClass("controller", what, e);
    await importFlow.fail();
  }

  async function handleReady(): Promise<void> {
    // Asked before the store is: an import that stages its copy during the read is not one whose copy is gone.
    const waiting = importFlow.waiting();
    let staged = true;
    try {
      staged = await sendReload();
    } catch (e) {
      await storeReadFailed("could not read the saved fog on ready", e);
    }
    // Runs after a failed read too: the history, unreadable count and link status wait on it, and the page sends
    // no verdict to wait for (`none` would clear its cached fog, so none is sent).
    flushNotices();
    // Beside the flows, not before them: a share queued behind the import asks its question before `copyGone` ends.
    // While a restore runs the pending copy is the restore's, and the `ready` after it looks again.
    await Promise.all([
      waiting && !staged && !restoring ? importFlow.copyGone(waiting) : null,
      deps.flows.ready(),
    ]);
  }

  /** False when there is no pending copy to serve. */
  async function sendReload(): Promise<boolean> {
    const pending = await store.pending();
    if (pending) {
      activeFingerprint = pending.sha256;
      servedPending = pending.sha256;
      deps.send({
        v: 1,
        type: "reload",
        fingerprint: pending.sha256,
        name: pending.name,
        savedAt: pending.savedAt,
        size: pending.size,
        role: "pending",
      });
    } else {
      const current = await store.current();
      if (current) {
        const result = await guard.beforeReload(current.sha256);
        if (result === "suspended") {
          activeFingerprint = null;
          deps.send({ v: 1, type: "reloadSuspended", savedAt: current.savedAt });
        } else {
          activeFingerprint = current.sha256;
          countedUnsent = true;
          deps.send({
            v: 1,
            type: "reload",
            fingerprint: current.sha256,
            name: current.name,
            savedAt: current.savedAt,
            size: current.size,
            role: "current",
          });
        }
      } else {
        activeFingerprint = null;
        deps.send({ v: 1, type: "none" });
      }
    }
    return pending !== null;
  }

  async function handleNeedBytes(fingerprint: string): Promise<void> {
    if (fingerprint !== activeFingerprint) return;
    // One per page, made before the store is read: a remount, a dead page or a verdict on this copy then stops every
    // request of that page at any point.
    activeAbort ??= new AbortController();
    const abort = activeAbort;
    // Once stopped, the import is the new page's, the verdict's or `processGone`'s to end.
    const failed = async (what: string, e: unknown): Promise<void> => {
      if (abort.signal.aborted) warnClass("controller", what, e);
      else await Promise.all([storeReadFailed(what, e), takeBackAttempt(fingerprint)]);
    };
    let meta: CopyMeta | null;
    try {
      // Pending first: a promote writes the pointer before it removes pending.json, so one of the two reads has the copy.
      const pending = await store.pending();
      const current = await store.current();
      meta =
        pending?.sha256 === fingerprint
          ? pending
          : current?.sha256 === fingerprint
            ? current
            : null;
    } catch (e) {
      await failed("could not read the saved fog for the page", e);
      return;
    }
    if (abort.signal.aborted) return;
    if (!meta) {
      console.warn("crossfog: controller the page asked for a copy the store no longer has");
      // An import that waits on another copy is not over, and while a restore runs the pending copy is the restore's.
      const waiting = fingerprint === servedPending && !restoring ? importFlow.waiting() : null;
      await Promise.all([
        waiting ? importFlow.copyGone(waiting) : null,
        takeBackAttempt(fingerprint),
      ]);
      return;
    }
    try {
      await streamCopy({
        fs,
        zipName: zipName(meta),
        fingerprint,
        send: (msg) => {
          countedUnsent = false;
          deps.send(msg);
        },
        chunkBytes: deps.chunkBytes,
        signal: abort.signal,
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
    // The page has its verdict, so a stream still sending to it has nothing left to fail. Before the store is read:
    // a throw from it meanwhile would end the import a second time.
    if (msg.fingerprint === activeFingerprint) stopPageRequests();
    // Asked before the store is: the page can be reloaded and served the pending copy during the read.
    const onPending = msg.fingerprint === servedPending;
    try {
      const pending = await store.pending();
      if (!onPending || pending?.sha256 !== msg.fingerprint) {
        await clearAttempts(msg.fingerprint);
        return;
      }
    } catch (e) {
      await storeReadFailed("could not read the saved fog on loaded", e);
      return;
    }
    // The restore stages its copy and promotes it itself, with no import running meanwhile; a verdict on that copy
    // (the page died and was served it) must not drop it from under the restore.
    if (restoring) return;
    // The saved copy the page died on can be this same file, and it has loaded now. Beside the import's end, not
    // before it: the import must not wait undecided for longer.
    await Promise.all([importFlow.loaded(msg), msg.ok ? clearAttempts(msg.fingerprint) : null]);
  }

  const handlers = {
    ready: async () => {
      pageReady = true;
      await handleReady();
    },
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
      if (msg.handled) return;
      const now = deps.now();
      if (lastBackAt !== null && now - lastBackAt < 2000) {
        lastBackAt = null;
        deps.exitApp();
      } else {
        lastBackAt = now;
        deps.notify(COPY.pressBackAgain);
      }
    },
  } satisfies Handlers<WebToNative>;

  return {
    async start() {
      if (!started) {
        started = new Promise<void>((resolve) => {
          startResolve = resolve;
        });
        const result = await store.recover();
        if (result.discardedPending) queueNotice(COPY.importFailed);
        startResolve();
      }
      return started;
    },

    async onWebMessage(msg: WebToNative) {
      await started;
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

    async onProcessGone() {
      await started;
      // First: a stream failing while the import is being dropped would end it a second time.
      stopPageRequests();
      // Before the notice is queued: the dead page's `ready` may still be running, and would send it to nobody.
      pageReady = false;
      await importFlow.processGone(restoring);
      await doRemount();
    },

    onBackPressed() {
      sendMsg({ v: 1, type: "back" });
    },
  };
}
