import { type Handlers, handlerFor } from "../src/bridge/handlers.js";
import type { SESSION_MESSAGES } from "../src/bridge/messages.js";
import type { NativeToWeb } from "../src/bridge/protocol.js";
import type { Send } from "./bridge.js";
import type { FogCache } from "./fogCache.js";
import type { LoadOutcome } from "./loader.js";
import { isPageMessage, type PageApi } from "./pageApi.js";
import { createReceiver, type ReceiveResult } from "./receive.js";
import type { PageSettings } from "./settings.js";
import type { Status, StatusActions } from "./status.js";

export type { StatusActions };

export interface SessionDeps {
  send: Send;
  cache: FogCache;
  status: Status;
  load(bytes: Uint8Array, name: string): Promise<LoadOutcome>;
  sha256Hex(bytes: Uint8Array): Promise<string>;
  handleBack(): boolean;
  pageApi: PageApi;
  settings: PageSettings;
}

const errorClass = (e: unknown) => (e instanceof Error ? e.name : typeof e);

export function createStatusActions(send: Send): StatusActions {
  return {
    update: () => send({ v: 1, type: "pickBackup" }),
    clear: () => send({ v: 1, type: "clearSavedFog" }),
    about: () => send({ v: 1, type: "openAbout" }),
    retry: () => send({ v: 1, type: "retryReload" }),
  };
}

export function createSession(deps: SessionDeps): { onMessage(msg: NativeToWeb): Promise<void> } {
  const { send, cache, status, load, sha256Hex, handleBack, pageApi, settings } = deps;

  type Copy = {
    fingerprint: string;
    name: string;
    savedAt: string;
    role: "current" | "pending";
    /** The phone has had this copy's verdict: it takes a second one for a leftover import and drops the pending copy. */
    answered: boolean;
  };
  type ActiveCopy = Copy & {
    size: number;
    receiver: ReturnType<typeof createReceiver>;
    mismatches: number;
  };

  let active: ActiveCopy | null = null;

  function answer(copy: Copy, outcome: LoadOutcome | { ok: false; reason: "checksum" }): void {
    copy.answered = true;
    const head = { v: 1, type: "loaded", fingerprint: copy.fingerprint } as const;
    if (!outcome.ok) {
      send({ ...head, ok: false, reason: outcome.reason });
      return;
    }
    const { tiles, corrupt } = outcome;
    send({ ...head, ok: true, tiles, ...(corrupt && { corrupt }) });
  }

  // The phone waits for a verdict with no time limit of its own, so a throw on the way to one still sends it.
  function fail(copy: Copy, e: unknown): void {
    // A throw after the verdict (while the copy is cached, or its status shown) does not undo it.
    const what = copy.answered ? "crossfog: failed after the verdict" : "crossfog: load failed";
    console.warn(what, errorClass(e));
    if (active === copy) active = null;
    if (copy.answered) return;
    answer(copy, { ok: false, reason: e instanceof RangeError ? "memory" : "unknown" });
    if (copy.role === "current") status.showRetry("failed");
  }

  async function afterLoad(
    copy: Copy,
    outcome: LoadOutcome,
    transferred: boolean,
    bytes: Uint8Array,
  ): Promise<void> {
    answer(copy, outcome);

    if (outcome.ok) {
      status.showSaved({ name: copy.name, savedAt: copy.savedAt });
      // The phone does not keep a damaged pending copy over a saved one, and the cache holds one entry: caching it
      // would drop the saved copy's.
      if (transferred && !(outcome.corrupt && copy.role === "pending")) {
        await cache.putOnly(copy.fingerprint, bytes);
      }
    } else if (copy.role === "current") {
      status.showRetry("failed");
    }
  }

  type SessionMessage = Extract<NativeToWeb, { type: keyof typeof SESSION_MESSAGES }>;

  // The messages the session answers itself, checked against the session half of the table: a session type with
  // no handler, or a handler for any other type, does not compile. Every other type is the page API's.
  const handlers = {
    none: async () => {
      await cache.clearAll();
      status.hide();
    },

    reload: async (msg) => {
      const copy: ActiveCopy = {
        fingerprint: msg.fingerprint,
        name: msg.name,
        savedAt: msg.savedAt,
        size: msg.size,
        role: msg.role,
        answered: false,
        receiver: createReceiver(msg.fingerprint, sha256Hex),
        mismatches: 0,
      };
      try {
        const cached = await cache.get(msg.fingerprint);
        if (cached != null) {
          const outcome = await load(cached, msg.name);
          await afterLoad(copy, outcome, false, cached);
        } else {
          active = copy;
          send({ v: 1, type: "needBytes", fingerprint: msg.fingerprint });
          status.showProgress(0, msg.size);
        }
      } catch (e) {
        fail(copy, e);
      }
    },

    chunk: async (msg) => {
      const copy = active;
      if (copy == null || msg.fingerprint !== copy.fingerprint) return;
      const { receiver } = copy;
      // The same last chunk handled twice, or a newer reload: whatever replaced this copy or its receiver answers.
      const replaced = () => active !== copy || copy.receiver !== receiver;
      let result: ReceiveResult;
      try {
        result = await receiver.accept(msg);
      } catch (e) {
        if (replaced()) console.warn("crossfog: load failed", errorClass(e));
        else fail(copy, e);
        return;
      }
      if (replaced()) return;
      try {
        if (result.kind === "partial") {
          status.showProgress(result.receivedBytes, copy.size);
        } else if (result.kind === "complete") {
          active = null;
          const outcome = await load(result.bytes, copy.name);
          await afterLoad(copy, outcome, true, result.bytes);
        } else {
          copy.mismatches++;
          if (copy.mismatches === 1) {
            copy.receiver = createReceiver(copy.fingerprint, sha256Hex);
            send({ v: 1, type: "needBytes", fingerprint: copy.fingerprint });
          } else {
            active = null;
            answer(copy, { ok: false, reason: "checksum" });
            if (copy.role === "current") status.showRetry("failed");
          }
        }
      } catch (e) {
        fail(copy, e);
      }
    },

    reloadSuspended: () => {
      status.showRetry("suspended");
    },

    notice: (msg) => {
      status.showNotice(msg.text);
    },

    back: () => {
      send({ v: 1, type: "back:result", handled: handleBack() });
    },

    needSettings: () => {
      send({ v: 1, type: "settings", json: settings.collect() });
    },

    applySettings: (msg) => {
      // The phone waits for this answer before it reloads the page, so the saved choices are in place when the page starts again.
      if (settings.apply(msg.json)) send({ v: 1, type: "settingsApplied" });
    },
  } satisfies Handlers<SessionMessage>;

  return {
    async onMessage(msg: NativeToWeb): Promise<void> {
      // index.ts does not wait for this, so a throw would be an unhandled rejection with nothing to say what broke
      try {
        const handle = handlerFor(handlers, msg);
        if (handle) await handle();
        else if (isPageMessage(msg)) pageApi.dispatch(msg);
      } catch (e) {
        console.warn("crossfog: message handler failed", errorClass(e));
      }
    },
  };
}
