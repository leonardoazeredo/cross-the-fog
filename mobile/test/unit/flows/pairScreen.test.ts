import { inspect } from "node:util";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createPairingFlow } from "../../../src/flows/pairing";
import {
  type CameraPermission,
  openPairScreen,
  type PairScreenDeps,
  type PairView,
} from "../../../src/flows/pairScreen";
import { PairError, type PairFailure } from "../../../src/link/types";

// Made up. Compared with booleans only: a failed toBe would print the text into the report.
const TEXT = "crossfog:1:made-up-watch:made-up-code:tcp:192.0.2.1:4000";

const SCAN = "Open the pairing QR on your watch, then point the camera at it.";
const REPLACES = "A new pairing replaces the old one.";
const OTHER_QR = "This QR does not work here. Scan the pairing QR on your watch.";
const MAY_ASK = "The app needs the camera to scan the QR. It uses the camera only on this screen.";
const BLOCKED = "The app needs the camera to scan the QR. Allow it in the phone's settings.";
const NO_CAMERA =
  "The camera could not be opened. If another app is using it, close that app and try again.";
const UNREACHABLE =
  "Could not reach your watch. Connect the phone and the watch to the same Wi-Fi. Then show a new QR on your watch and scan it.";
const GENERAL = "Could not pair. Show a new QR on your watch and try again.";

const FAILURES: Record<Exclude<PairFailure, "busy">, string> = {
  "invalid-qr": OTHER_QR,
  unreachable: UNREACHABLE,
  "no-transport": UNREACHABLE,
  refused: "Your watch did not accept this QR. Show a new QR on your watch and scan it.",
  "wrong-watch": "A different device answered. Show a new QR on your watch and scan it.",
  timeout: "Your watch stopped answering. Show a new QR on your watch and scan it.",
  cancelled: GENERAL,
  failed: GENERAL,
};

const pass = (ms = 0) => vi.advanceTimersByTimeAsync(ms);

/** The phone, with a `pair` that the test ends by hand. */
function harness(over: Partial<PairScreenDeps> = {}) {
  const pairs: { text: string; resolve(): void; reject(e: unknown): void }[] = [];
  let answer: ((p: CameraPermission) => void) | undefined;
  const h = {
    pairs,
    views: [] as PairView[],
    view: () => h.views[h.views.length - 1] as PairView,
    camera: () => {
      const camera = h.view().camera;
      if (camera === null) throw new Error("no camera is mounted");
      return camera;
    },
    press: (label: string) => {
      const button = h.view().button;
      if (button?.label !== label) throw new Error(`the button is ${button?.label}, not ${label}`);
      button.press();
    },
    allowed: true,
    /** Answers the dialog that is open. */
    answer: (p: CameraPermission) => answer?.(p),
    cancelPair: vi.fn(async () => {}),
    checkCamera: vi.fn(async () => h.allowed),
    requestCamera: vi.fn(
      () =>
        new Promise<CameraPermission>((resolve) => {
          answer = resolve;
        }),
    ),
    openSettings: vi.fn(async () => {}),
    close: vi.fn(),
    open: () => openPairScreen(deps, (v) => h.views.push(v)),
  };
  const deps: PairScreenDeps = {
    pairing: createPairingFlow({
      pair: (text) =>
        new Promise((resolve, reject) => {
          pairs.push({ text, resolve, reject });
        }),
      cancelPair: h.cancelPair,
    }),
    checkCamera: h.checkCamera,
    requestCamera: h.requestCamera,
    isPaired: async () => false,
    openSettings: h.openSettings,
    close: h.close,
    ...over,
  };
  return h;
}

let logged: unknown[][];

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

describe("the camera permission", () => {
  it("mounts the camera when it is granted, and asks nothing", async () => {
    const h = harness();
    h.open();
    expect(h.view()).toMatchObject({ text: null, note: null, button: null, camera: null });
    await pass();
    expect(h.view()).toMatchObject({ text: SCAN, note: null, button: null });
    expect(h.camera()).not.toBeNull();
    expect(h.requestCamera).not.toHaveBeenCalled();
  });

  it("is asked for once on opening, and the camera waits for the answer", async () => {
    const h = harness();
    h.allowed = false;
    h.open();
    await pass();
    expect(h.requestCamera).toHaveBeenCalledTimes(1);
    expect(h.view()).toMatchObject({ text: null, camera: null });
    h.answer("granted");
    await pass();
    expect(h.view().text).toBe(SCAN);
    expect(h.camera()).not.toBeNull();
  });

  it("denied: says why it is needed, and the button asks again", async () => {
    const h = harness();
    h.allowed = false;
    h.open();
    await pass();
    h.answer("denied");
    await pass();
    expect(h.view()).toMatchObject({ text: MAY_ASK, camera: null });
    h.press("Allow camera");
    h.press("Allow camera");
    expect(h.requestCamera).toHaveBeenCalledTimes(2);
    h.answer("granted");
    await pass();
    expect(h.camera()).not.toBeNull();
  });

  it("denied for good: leads to the settings, and the return only looks", async () => {
    const h = harness();
    h.allowed = false;
    const screen = h.open();
    await pass();
    h.answer("never_ask_again");
    await pass();
    expect(h.view()).toMatchObject({ text: BLOCKED, camera: null });
    h.press("Open settings");
    expect(h.openSettings).toHaveBeenCalledTimes(1);

    screen.returned();
    await pass();
    expect(h.view().text).toBe(BLOCKED);
    h.allowed = true;
    screen.returned();
    await pass();
    expect(h.view().text).toBe(SCAN);
    expect(h.camera()).not.toBeNull();
    expect(h.requestCamera).toHaveBeenCalledTimes(1);
  });

  // The dialog covers the app, so its end is a return too.
  it("does not ask again because the dialog itself brought the app back", async () => {
    const h = harness();
    h.allowed = false;
    const screen = h.open();
    await pass();
    screen.returned();
    await pass();
    h.answer("denied");
    await pass();
    for (let i = 0; i < 3; i++) {
      screen.returned();
      await pass();
    }
    expect(h.requestCamera).toHaveBeenCalledTimes(1);
    expect(h.view().text).toBe(MAY_ASK);
  });

  it("is asked for again by each opening", async () => {
    const h = harness();
    h.allowed = false;
    for (let openings = 1; openings <= 2; openings++) {
      const screen = h.open();
      await pass();
      expect(h.requestCamera).toHaveBeenCalledTimes(openings);
      h.answer("never_ask_again");
      await pass();
      screen.leave();
    }
  });

  it("a request that throws reads as denied, and only its class is logged", async () => {
    const h = harness({ requestCamera: () => Promise.reject(new TypeError("made-up")) });
    h.allowed = false;
    h.open();
    await pass();
    expect(h.view()).toMatchObject({ text: MAY_ASK, button: { label: "Allow camera" } });
    expect(logged).toEqual([["warn", "crossfog: pair screen camera not asked for", "TypeError"]]);
  });

  it("a look that throws reads as not allowed, so it is asked for", async () => {
    const h = harness({ checkCamera: () => Promise.reject(new TypeError("made-up")) });
    h.open();
    await pass();
    expect(h.requestCamera).toHaveBeenCalledTimes(1);
    expect(logged).toEqual([
      ["warn", "crossfog: pair screen camera permission not read", "TypeError"],
    ]);
  });

  it("settings that do not open are logged by class", async () => {
    const h = harness({ openSettings: () => Promise.reject(new RangeError("made-up")) });
    h.allowed = false;
    h.open();
    await pass();
    h.answer("never_ask_again");
    await pass();
    h.press("Open settings");
    await pass();
    expect(logged).toEqual([["warn", "crossfog: pair screen settings not opened", "RangeError"]]);
  });

  it("is not asked for once the screen was left, and a late answer changes nothing", async () => {
    const h = harness();
    h.allowed = false;
    h.open().leave();
    await pass();
    expect(h.requestCamera).not.toHaveBeenCalled();
    const screen = h.open();
    await pass();
    screen.leave();
    const views = h.views.length;
    h.answer("granted");
    screen.returned();
    await pass();
    expect(h.views).toHaveLength(views);
  });
});

describe("what it says", () => {
  it.each(Object.entries(FAILURES))("%s, with Scan again and no camera", async (reason, text) => {
    const h = harness();
    h.open();
    await pass();
    const { id } = h.camera();
    h.camera().onScanned(TEXT);
    await pass();
    expect(h.view()).toMatchObject({ text: "Pairing…", note: null, button: null, camera: null });
    h.pairs[0]?.reject(new PairError(reason as PairFailure));
    await pass();
    expect(h.view()).toMatchObject({ text, note: null, camera: null });
    h.press("Scan again");
    expect(h.view()).toMatchObject({ text: SCAN, button: null });
    // A view that has told its end scans no more.
    expect(h.camera().id).not.toBe(id);
  });

  it("never busy: it says pairing until the 10 s are over, and then the general text", async () => {
    const h = harness();
    h.open();
    await pass();
    h.camera().onScanned(TEXT);
    await pass();
    for (let ms = 0; ms < 10_000; ms += 500) {
      expect(h.view().text).toBe("Pairing…");
      h.pairs[h.pairs.length - 1]?.reject(new PairError("busy"));
      await pass(500);
    }
    expect(h.view().text).toBe(GENERAL);
  });

  it("paired, and Done closes it", async () => {
    const h = harness();
    h.open();
    await pass();
    h.camera().onScanned(TEXT);
    await pass();
    h.pairs[0]?.resolve();
    await pass();
    expect(h.view()).toMatchObject({ text: "Your watch is paired.", note: null, camera: null });
    h.press("Done");
    expect(h.close).toHaveBeenCalledTimes(1);
  });

  it("another QR: says so without a button, and the same camera goes on", async () => {
    const h = harness();
    h.open();
    await pass();
    const camera = h.camera();
    camera.onOtherQr();
    expect(h.view()).toMatchObject({ text: OTHER_QR, button: null });
    expect(h.camera() === camera).toBe(true);
    camera.onScanned(TEXT);
    await pass();
    expect(h.pairs.length).toBe(1);
  });

  it("a camera that failed, and Try again mounts another one", async () => {
    const h = harness();
    h.open();
    await pass();
    const { id, onOtherQr } = h.camera();
    onOtherQr();
    h.camera().onCameraFailed();
    expect(h.view()).toMatchObject({ text: NO_CAMERA, note: null, camera: null });
    h.press("Try again");
    expect(h.view()).toMatchObject({ text: SCAN, button: null });
    expect(h.camera().id).not.toBe(id);
  });

  it("that a new pairing replaces the old one, beside the camera only", async () => {
    const isPaired = vi.fn(async () => true);
    const h = harness({ isPaired });
    h.open();
    await pass();
    expect(h.view()).toMatchObject({ text: SCAN, note: REPLACES });
    h.camera().onOtherQr();
    expect(h.view()).toMatchObject({ text: OTHER_QR, note: REPLACES });
    h.camera().onScanned(TEXT);
    expect(h.view().note).toBeNull();
    expect(isPaired).toHaveBeenCalledTimes(1);
  });

  it("nothing of an old pairing when the status cannot be read", async () => {
    const h = harness({ isPaired: () => Promise.reject(new TypeError("made-up")) });
    h.open();
    await pass();
    expect(h.view()).toMatchObject({ text: SCAN, note: null });
    expect(logged).toEqual([["warn", "crossfog: pair screen link status not read", "TypeError"]]);
  });
});

describe("leaving and opening again", () => {
  it("takes the camera away and ends the pairing", async () => {
    const h = harness();
    const first = h.open();
    await pass();
    first.leave();
    expect(h.view()).toMatchObject({ text: null, note: null, button: null, camera: null });

    const second = h.open();
    await pass();
    h.camera().onScanned(TEXT);
    await pass();
    second.leave();
    expect(h.view()).toMatchObject({ text: null, camera: null });
    expect(h.cancelPair).toHaveBeenCalledTimes(1);
  });

  it("mounts a camera of its own for each opening", async () => {
    const h = harness();
    const ids = new Set<number>();
    for (let openings = 1; openings <= 3; openings++) {
      const screen = h.open();
      await pass();
      ids.add(h.camera().id);
      expect(ids.size).toBe(openings);
      screen.leave();
    }
  });

  it.each([
    ["a code", (c: { onScanned(text: string): void }) => c.onScanned(TEXT)],
    ["another QR", (c: { onOtherQr(): void }) => c.onOtherQr()],
    ["a failed camera", (c: { onCameraFailed(): void }) => c.onCameraFailed()],
  ])("%s that an old view tells late does not reach the new opening", async (_what, late) => {
    const h = harness();
    const first = h.open();
    await pass();
    const old = h.camera();
    first.leave();
    late(old);
    h.open();
    await pass();
    const views = h.views.length;
    late(old);
    await pass();
    expect(h.pairs.length).toBe(0);
    expect(h.views).toHaveLength(views);
    expect(h.view().text).toBe(SCAN);
    h.camera().onScanned(TEXT);
    await pass();
    expect(h.pairs.length).toBe(1);
  });

  it("nor does one of a view that was replaced within an opening", async () => {
    const h = harness();
    h.open();
    await pass();
    const old = h.camera();
    old.onCameraFailed();
    h.press("Try again");
    old.onScanned(TEXT);
    old.onOtherQr();
    old.onCameraFailed();
    await pass();
    expect(h.pairs.length).toBe(0);
    expect(h.view().text).toBe(SCAN);
  });
});

it("holds the scanned text in no view and no log", async () => {
  const h = harness();
  h.open();
  await pass();
  h.camera().onScanned(TEXT);
  await pass();
  h.pairs[0]?.reject(new Error(TEXT));
  await pass();
  h.press("Scan again");
  const all = { depth: null, maxArrayLength: null, maxStringLength: null, showHidden: true };
  expect(inspect([h.views, logged], all).includes("made-up")).toBe(false);
});
