import { COPY } from "../copy.js";
import type { PairFailure } from "../link/types.js";
import type { PairingFlow, PairingState } from "./pairing.js";
import { warnClass } from "./warn.js";

/** What `PermissionsAndroid.request` answers. */
export type CameraPermission = "granted" | "denied" | "never_ask_again";

export interface PairScreenDeps {
  pairing: PairingFlow;
  checkCamera(): Promise<boolean>;
  requestCamera(): Promise<CameraPermission>;
  isPaired(): Promise<boolean>;
  openSettings(): Promise<void>;
  close(): void;
}

/**
 * One camera view. One that has told its end or was destroyed never scans again, so each scan has another. Its events
 * count only while it is shown.
 */
interface CameraView {
  id: number;
  /** The text holds the pairing code. */
  onScanned(text: string): void;
  onOtherQr(): void;
  onCameraFailed(): void;
}

export interface PairView {
  /** Null while there is nothing to say: Android has not answered yet, or the screen was left. */
  text: string | null;
  note: string | null;
  button: { label: string; press(): void } | null;
  camera: CameraView | null;
}

interface PairScreen {
  /** The app came back to the front, from the settings maybe. */
  returned(): void;
  leave(): void;
}

const FAILED: Record<Exclude<PairFailure, "busy">, string> = {
  "invalid-qr": COPY.pairOtherQr,
  unreachable: COPY.pairUnreachable,
  "no-transport": COPY.pairUnreachable,
  refused: COPY.pairRefused,
  "wrong-watch": COPY.pairWrongWatch,
  timeout: COPY.pairTimeout,
  cancelled: COPY.pairFailed,
  failed: COPY.pairFailed,
};

export const NOTHING_TO_SAY: PairView = { text: null, note: null, button: null, camera: null };

let cameras = 0;

/**
 * One opening of the pair screen, from its focus to the loss of it, told to `onView` at each change. The camera
 * permission is asked for once here and by its button, and nowhere else.
 */
export function openPairScreen(deps: PairScreenDeps, onView: (view: PairView) => void): PairScreen {
  let isOpen = true;
  let state: PairingState = { kind: "scanning" };
  let permission: CameraPermission | null = null;
  let isAsking = false;
  let replaces = false;
  let otherQr = false;
  let camera: CameraView | null = null;

  function mountCamera(): void {
    const mine: CameraView = {
      id: ++cameras,
      onScanned: (text) => {
        if (camera === mine) screen.scanned(text);
      },
      onOtherQr: () => {
        if (camera !== mine) return;
        otherQr = true;
        update();
      },
      onCameraFailed: () => {
        if (camera !== mine) return;
        camera = null;
        update();
      },
    };
    camera = mine;
    otherQr = false;
  }

  function view(): PairView {
    if (state.kind === "pairing") return { ...NOTHING_TO_SAY, text: COPY.pairing };
    if (state.kind === "paired") {
      return {
        ...NOTHING_TO_SAY,
        text: COPY.paired,
        button: { label: COPY.pairDone, press: deps.close },
      };
    }
    if (state.kind === "failed") {
      const button = { label: COPY.pairScanAgain, press: screen.scanAgain };
      return { ...NOTHING_TO_SAY, text: FAILED[state.reason], button };
    }
    if (permission === null) return NOTHING_TO_SAY;
    if (permission === "denied") {
      const button = { label: COPY.pairAllowCamera, press: () => void ask() };
      return { ...NOTHING_TO_SAY, text: COPY.pairCameraDenied, button };
    }
    if (permission === "never_ask_again") {
      const button = { label: COPY.pairOpenSettings, press: () => void openSettings() };
      return { ...NOTHING_TO_SAY, text: COPY.pairCameraBlocked, button };
    }
    if (camera === null) {
      const button = { label: COPY.pairTryAgain, press: tryCameraAgain };
      return { ...NOTHING_TO_SAY, text: COPY.pairCameraFailed, button };
    }
    return {
      text: otherQr ? COPY.pairOtherQr : COPY.pairScan,
      note: replaces ? COPY.pairReplaces : null,
      button: null,
      camera,
    };
  }

  function update(): void {
    if (isOpen) onView(view());
  }

  function tryCameraAgain(): void {
    mountCamera();
    update();
  }

  async function openSettings(): Promise<void> {
    try {
      await deps.openSettings();
    } catch (e) {
      warnClass("pair screen", "settings not opened", e);
    }
  }

  async function isAllowed(): Promise<boolean> {
    try {
      return await deps.checkCamera();
    } catch (e) {
      warnClass("pair screen", "camera permission not read", e);
      return false;
    }
  }

  async function ask(): Promise<void> {
    if (isAsking || !isOpen) return;
    isAsking = true;
    try {
      permission = await deps.requestCamera();
    } catch (e) {
      warnClass("pair screen", "camera not asked for", e);
      permission = "denied";
    }
    isAsking = false;
    update();
  }

  async function lookOnly(): Promise<void> {
    if (!(await isAllowed())) return;
    permission = "granted";
    update();
  }

  const screen = deps.pairing.open((next) => {
    state = next;
    if (next.kind === "scanning") mountCamera();
    else camera = null;
    update();
  });
  void lookOnly().then(() => (permission === null ? ask() : undefined));
  deps.isPaired().then(
    (paired) => {
      replaces = paired;
      update();
    },
    (e) => warnClass("pair screen", "link status not read", e),
  );

  return {
    // Never asks: the dialog itself takes the app from the front and back.
    returned: () => void lookOnly(),
    leave() {
      if (!isOpen) return;
      screen.leave();
      camera = null;
      onView(NOTHING_TO_SAY);
      isOpen = false;
    },
  };
}
