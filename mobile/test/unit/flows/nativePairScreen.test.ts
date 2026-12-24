import { readdirSync, readFileSync } from "node:fs";
import { beforeEach, expect, it, vi } from "vitest";

const native = vi.hoisted(() => ({
  check: vi.fn(async (_permission: string) => false),
  request: vi.fn(async (_permission: string) => "never_ask_again"),
  openSettings: vi.fn(async () => {}),
  status: vi.fn(async () => ({ paired: true, reachable: false })),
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
    pair: async () => {},
    cancelPair: async () => {},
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

// No test here renders React Native, so these are pinned in the source.
it("the route reads no parameter, and gives each scan a view of its own", () => {
  const read = (path: string) =>
    readFileSync(new URL(`../../../app/${path}`, import.meta.url), "utf8");
  const route = read("pair.tsx");
  expect(route).not.toMatch(/Params|usePathname|useSegments|useURL|Linking/);
  expect(route).toMatch(
    /\n {2}latest\.current = ways;\n {2}useFocusEffect\(useCallback\(\(\) => openNativePairScreen\(\(\) => latest\.current, setView\), \[\]\)\);/,
  );
  expect(route).toMatch(/<QrScanView\n[^<]*\bkey=\{camera\.id\}/);
  expect(route.match(/nativeEvent/g)).toHaveLength(1);
  expect(route).toContain('<View accessibilityLiveRegion="polite" collapsable={false}>');
  expect(read("_layout.tsx")).toMatch(/name="pair"\n[^<]*\bdangerouslySingular\n/);
});

// When Android rebuilds the activity (a new font size, say), the old root's end unbinds the shared `router` that the new
// root had just bound, and every call to it throws. The hooks' objects belong to their own root.
it("no source navigates through expo-router's shared router", () => {
  const files = ["app", "src"].flatMap((dir) => {
    const base = new URL(`../../../${dir}/`, import.meta.url);
    return readdirSync(base, { recursive: true, encoding: "utf8" })
      .filter((file) => /\.tsx?$/.test(file))
      .map((file) => new URL(file, base));
  });
  expect(files.length).toBeGreaterThan(50);
  const shared = /import \{[^}]*(?<!type )\brouter\b[^}]*\} from "expo-router/;
  const users = files.filter((file) => shared.test(readFileSync(file, "utf8")));
  expect(users.map((file) => file.pathname)).toEqual([]);
});
