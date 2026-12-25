import { readdirSync } from "node:fs";
import { createRequire } from "node:module";
import { beforeAll, expect, it, vi } from "vitest";

vi.mock("expo-share-intent", () => ({ getShareExtensionKey: () => "crossfogShareKey" }));
const nativeIntent = await import("../../app/+native-intent.js");

// What a link does to the open screens, over the installed expo-router: its route tree, its link handling and its
// stack's reducer. Only the native packages are stand-ins. A map that is mounted twice runs a second controller.

interface State {
  key: string;
  routeNames: string[];
  index: number;
  routes: { key: string; name: string; state?: State }[];
}
interface Linking {
  getInitialURL(): Promise<string | null>;
  subscribe(listener: (url: string) => void): () => void;
  getStateFromPath(path: string, config: unknown): unknown;
  config: unknown;
}

const CODE = "crossfog:1:made-up-watch:made-up-code:tcp:192.0.2.1:4000";
const fromRouter = createRequire(
  createRequire(import.meta.url).resolve("expo-router/package.json"),
);
const router = (path: string) => fromRouter(`./build/${path}`);

let launchedBy: string | null;
let onUrl: (event: { url: string }) => Promise<void>;

beforeAll(() => {
  // `getInitialURL` takes a missing window for a server.
  vi.stubGlobal("window", {});
  const reactNative = {
    Platform: { OS: "android", select: (by: { default: unknown }) => by.default },
    Linking: { getInitialURL: async () => launchedBy },
  };
  for (const [name, exports] of Object.entries({
    "react-native": reactNative,
    expo: reactNative,
    "expo-constants": { default: {} },
    "expo-linking": {
      createURL: (path: string) => `crossfog://${path}`,
      unwrapDevLaunchURL: (url: string) => url,
      addEventListener: (_: "url", listener: typeof onUrl) => {
        onUrl = listener;
      },
    },
  })) {
    const id = fromRouter.resolve(name);
    fromRouter.cache[id] = { id, exports, loaded: true } as NodeJS.Module;
  }
});

/** The app as [url] launched it, or as the launcher did. */
async function launched(url: string | null) {
  launchedBy = url;
  const files = readdirSync(new URL("../../app/", import.meta.url)).map((file) => `./${file}`);
  const context = Object.assign(
    (file: string) =>
      file.startsWith("./+native-intent") ? nativeIntent : { default: () => null },
    { keys: () => files, resolve: (file: string) => file, id: "app" },
  );
  const routeNode = router("getRoutes").getRoutes(context, { skipGenerated: true });
  const linking: Linking = router("getLinkingConfig").getLinkingConfig(routeNode, context, {
    skipGenerated: true,
  });
  const { extractExpoPathFromURL } = router("fork/extractPathFromURL");
  const pathOf = (link: string) => `/${extractExpoPathFromURL([], link)}`;
  const first = await linking.getInitialURL();
  const seeded = router("global-state/createSeededNavigationState");
  let state: State = seeded.createSeededRootState(
    first === null ? undefined : linking.getStateFromPath(pathOf(first), linking.config),
    routeNode,
  );

  /** What `router.navigate` does, and a link in a running app. */
  function navigate(link: string): void {
    const { StackRouter } = router("layouts/stack-router");
    const { indexNavigationTree, reduceNavigationTree, resolveOrigin } = router(
      "global-state/reduceNavigationTree",
    );
    const tree = indexNavigationTree(state);
    const registry = new Map(
      [...(tree.nodes as Map<string, { state: State }>)].map(([key, node]) => {
        const { routeNames } = node.state;
        const stack = StackRouter({});
        return [
          key,
          {
            reduce: (from: State, action: unknown) =>
              stack.getStateForAction(from, action, { routeNames, routeGetIdList: {} }),
            shouldActionChangeFocus: stack.shouldActionChangeFocus,
            getStateForRouteFocus: stack.getStateForRouteFocus,
          },
        ];
      }),
    );
    const { action } = router("global-state/getNavigationAction").getNavigateAction(
      pathOf(link),
      { event: "NAVIGATE" },
      { registry, routeNode, linking },
      "NAVIGATE",
      undefined,
      undefined,
      undefined,
      state,
    );
    const origin = resolveOrigin(tree.rootNode, tree.nodes, registry);
    const reduced = reduceNavigationTree(action, registry, { origin, tree });
    expect(reduced.handled).toBe(true);
    state = seeded.completeNavigationState(reduced.nextState, routeNode);
  }

  linking.subscribe(navigate);
  const open = () => state.routes[0]?.state?.routes ?? [];
  return {
    open: (link: string) => onUrl({ url: link }),
    tap: (href: string) => navigate(href),
    screens: () => open().map((route) => route.name),
    keys: () => open().map((route) => route.key),
  };
}

it("a link opens its screen once over the map", async () => {
  const app = await launched(null);
  expect(app.screens()).toEqual(["index"]);
  await app.open("crossfog://pair");
  await app.open("crossfog://pair");
  expect(app.screens()).toEqual(["index", "pair"]);
});

it.each(["/about", "/pair"])(
  "a second quick tap on the button of %s opens nothing",
  async (href) => {
    const app = await launched(null);
    app.tap(href);
    const keys = app.keys();
    app.tap(href);
    expect(app.screens()).toEqual(["index", href.slice(1)]);
    expect(app.keys()).toEqual(keys);
  },
);

it("no link moves a screen that is open", async () => {
  const app = await launched(null);
  for (const link of ["crossfog://pair", "crossfog://about", "crossfog://pair"]) {
    const keys = app.keys();
    await app.open(link);
    expect(app.keys().slice(0, keys.length)).toEqual(keys);
  }
});

it.each([
  { open: null, screens: ["index"] },
  { open: "crossfog://pair", screens: ["index", "pair"] },
  { open: "crossfog://about", screens: ["index", "about"] },
])("a pairing code's link leaves $screens as they are", async ({ open, screens }) => {
  const app = await launched(null);
  if (open !== null) await app.open(open);
  await app.open(CODE);
  expect(app.screens()).toEqual(screens);
});

it("a pairing code's link that launches the app opens the map alone", async () => {
  const app = await launched(CODE);
  expect(app.screens()).toEqual(["index"]);
});
