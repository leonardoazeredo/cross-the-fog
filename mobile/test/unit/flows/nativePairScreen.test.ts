import { readdirSync, readFileSync } from "node:fs";
import { beforeEach, expect, it, vi } from "vitest";

const native = vi.hoisted(() => ({
  check: vi.fn(async (_permission: string) => false),
  request: vi.fn(async (_permission: string) => "never_ask_again"),
  openSettings: vi.fn(async () => {}),
  status: vi.fn(async () => ({ paired: true, reachable: false })),
  pair: vi.fn(async (_text: string) => {}),
  cancelPair: vi.fn(async () => {}),
  app: new Set<(state: string) => void>(),
  hardwareBack: new Set<() => boolean>(),
}));

function subscribe<T>(to: Set<T>, listener: T) {
  to.add(listener);
  return { remove: () => to.delete(listener) };
}

vi.mock("react-native", () => ({
  AppState: {
    addEventListener: (_type: string, listener: (state: string) => void) =>
      subscribe(native.app, listener),
  },
  BackHandler: {
    addEventListener: (_type: string, listener: () => boolean) =>
      subscribe(native.hardwareBack, listener),
  },
  Linking: { openSettings: native.openSettings },
  PermissionsAndroid: {
    PERMISSIONS: { CAMERA: "android.permission.CAMERA" },
    check: native.check,
    request: native.request,
  },
}));
vi.mock("../../../src/link/watchLink.js", () => ({
  createNativeWatchLink: () => ({
    pair: native.pair,
    cancelPair: native.cancelPair,
    status: native.status,
  }),
}));

const { openNativePairScreen } = await import("../../../src/flows/nativePairScreen.js");
const { COPY } = await import("../../../src/copy.js");
type View = Parameters<Parameters<typeof openNativePairScreen>[1]>[0];

const navigation = { canGoBack: vi.fn(() => true), goBack: vi.fn() };
const router = { replace: vi.fn() };
const ways = () => ({ navigation, router });

const settled = () => new Promise((resolve) => setTimeout(resolve));

beforeEach(() => {
  vi.clearAllMocks();
  native.check.mockResolvedValue(false);
  navigation.canGoBack.mockReturnValue(true);
});

it("asks for the camera alone, leads to the settings and looks again on the return", async () => {
  const views: View[] = [];
  const leave = openNativePairScreen(ways, (view) => views.push(view));
  await settled();
  expect(native.check.mock.calls).toEqual([["android.permission.CAMERA"]]);
  expect(native.request.mock.calls).toEqual([["android.permission.CAMERA"]]);
  views.at(-1)?.button?.press();
  expect(native.openSettings).toHaveBeenCalledTimes(1);

  native.check.mockResolvedValue(true);
  for (const state of ["inactive", "background"]) for (const tell of native.app) tell(state);
  await settled();
  expect(native.check).toHaveBeenCalledTimes(1);
  for (const tell of native.app) tell("active");
  await settled();
  expect(native.request).toHaveBeenCalledTimes(1);
  expect(views.at(-1)?.camera === null).toBe(false);
  expect(views.at(-1)?.note).toBe(COPY.pairReplaces);
  expect(native.status).toHaveBeenCalledTimes(1);

  leave();
  expect(native.app.size + native.hardwareBack.size).toBe(0);
  expect(views.at(-1)?.camera).toBeNull();
});

it("goes back when there is a screen beneath, and to the map when there is none", async () => {
  native.check.mockResolvedValue(true);
  let view: View | undefined;
  let latest: ReturnType<typeof ways> = {
    navigation: { canGoBack: vi.fn(() => true), goBack: vi.fn() },
    router: { replace: vi.fn() },
  };
  const leave = openNativePairScreen(
    () => latest,
    (next) => {
      view = next;
    },
  );
  await settled();
  // A later render brought other objects, and theirs is the way out.
  latest = ways();
  for (const [beneath, back, replaced] of [
    [true, 1, []],
    [false, 1, [["/"]]],
  ] as const) {
    navigation.canGoBack.mockReturnValue(beneath);
    expect([...native.hardwareBack].map((press) => press())).toEqual([true]);
    expect(navigation.goBack).toHaveBeenCalledTimes(back);
    expect(router.replace.mock.calls).toEqual(replaced);
  }
  view?.camera?.onScanned("made-up");
  await settled();
  view?.button?.press();
  expect(router.replace).toHaveBeenCalledTimes(2);
  leave();
});

it("a pairing goes on while the app is in the background", async () => {
  native.check.mockResolvedValue(true);
  const { promise, resolve } = Promise.withResolvers<void>();
  native.pair.mockReturnValueOnce(promise);
  let view: View | undefined;
  const leave = openNativePairScreen(ways, (next) => {
    view = next;
  });
  await settled();
  view?.camera?.onScanned("made-up");
  for (const state of ["inactive", "background", "active"]) {
    for (const tell of native.app) tell(state);
    await settled();
    expect(view?.text).toBe(COPY.pairing);
  }
  expect(native.cancelPair).not.toHaveBeenCalled();
  resolve();
  await settled();
  expect(view?.text).toBe(COPY.paired);
  leave();
});

const read = (path: string) => readFileSync(new URL(`../../../${path}`, import.meta.url), "utf8");

// No test here renders React Native, so these are pinned in the source.
it("the route reads no parameter, and gives each scan a view of its own", () => {
  const route = read("app/pair.tsx");
  expect(route).not.toMatch(/Params|usePathname|useSegments|useURL|Linking/);
  expect(route).toMatch(
    /\n {2}latest\.current = ways;\n {2}useFocusEffect\(useCallback\(\(\) => openNativePairScreen\(\(\) => latest\.current, setView\), \[\]\)\);/,
  );
  expect(route).toMatch(/<QrScanView\n[^<]*\bkey=\{camera\.id\}/);
  // The event holds the pairing code, so nothing else may be done with it.
  expect(route).toContain(
    "\n          onScanned={(event) => camera.onScanned(event.nativeEvent.text)}\n",
  );
  expect(route.match(/nativeEvent/g)).toHaveLength(1);
  expect(route).toContain("\n          onOtherQr={camera.onOtherQr}\n");
  expect(route).toContain("\n          onCameraFailed={camera.onCameraFailed}\n");
  expect(route).toContain("<Pressable onPress={button.press} ");
  expect(route).toContain('<View accessibilityLiveRegion="polite" collapsable={false}>');
});

// `navigate`, since a second quick tap on `push` opens a second screen, and a second camera with it.
it("the map's buttons open About and the pair screen", () => {
  const shell = read("src/WebShell.tsx");
  expect(shell).toContain('\n    openAbout() {\n      router.navigate("/about");\n    },\n');
  expect(shell).toContain('\n    openPairing() {\n      router.navigate("/pair");\n    },\n');
});

it("the layout holds its own root's router for the links", () => {
  expect(read("app/_layout.tsx")).toContain(
    "\n  const router = useRouter();\n  useEffect(() => holdLinkRouter(router), [router]);\n",
  );
});

it("no screen's options let the stack move it", () => {
  expect(read("app/_layout.tsx")).not.toMatch(/[sS]ingular|getId/);
});

// When Android rebuilds the activity (a new font size, say), the old root's end unbinds the shared `router` that the new
// root had just bound, and every call to it throws. The hooks' objects belong to their own root.
const SHARED = [
  // Anything but a list of names, or a list that has it.
  /(?:import|export)\s+(?!type\b)(?!\{)[^;"']*from\s*["']expo-router/,
  /(?:import|export)\s*\{[^}]*(?<!type )\brouter\b[^}]*\}\s*from\s*["']expo-router/,
  /(?:require|import)\(\s*["'`]expo-router/,
];
const takesShared = (source: string) => SHARED.some((way) => way.test(source));

it.each([
  ['import { router } from "expo-router";', true],
  ['import {\n  Stack,\n  router as nav,\n} from "expo-router";', true],
  ['import * as Router from "expo-router";', true],
  ['import Router, { Stack } from "expo-router";', true],
  ['export { router } from "expo-router";', true],
  ['export * from "expo-router";', true],
  ['const { router } = require("expo-router");', true],
  ['const { router } = await import("expo-router");', true],
  ['import { router } from "expo-router/build/exports";', true],
  ['import { useRouter } from "expo-router";', false],
  ['import { Stack, type router } from "expo-router";', false],
  ['import type * as Router from "expo-router";', false],
  ['import { router } from "./mine";\nimport { Stack } from "expo-router";', false],
])("the shared router is found in: %s", (source, isShared) => {
  expect(takesShared(source)).toBe(isShared);
});

it("no source navigates through expo-router's shared router", () => {
  const files = ["app", "src"].flatMap((dir) => {
    const base = new URL(`../../../${dir}/`, import.meta.url);
    return readdirSync(base, { recursive: true, encoding: "utf8" })
      .filter((file) => /\.tsx?$/.test(file))
      .map((file) => new URL(file, base));
  });
  expect(files.length).toBeGreaterThan(50);
  const users = files.filter((file) => takesShared(readFileSync(file, "utf8")));
  expect(users.map((file) => file.pathname)).toEqual([]);
});
