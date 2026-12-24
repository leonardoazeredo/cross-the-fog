import { readdirSync } from "node:fs";
import { createRequire } from "node:module";
import type { ReactElement } from "react";
import { beforeAll, describe, expect, it, vi } from "vitest";
import appConfig from "../../app.config.js";

vi.mock("expo-share-intent", () => ({
  getShareExtensionKey: () => "crossfogShareKey",
  ShareIntentProvider: "ShareIntentProvider",
}));
vi.mock("expo-router", () => ({ Stack: Object.assign(() => null, { Screen: "Screen" }) }));
vi.mock("../../src/ShareIntentBridge.js", () => ({ ShareIntentBridge: "ShareIntentBridge" }));
vi.mock("../../src/platform/crashLog.js", () => ({ logCrash: async () => {} }));
const nativeIntent = await import("../../app/+native-intent.js");
const { default: RootLayout } = await import("../../app/_layout.js");

// What a link does to the open screens, over the installed expo-router: its route tree, its link handling and its
// stack's reducer, with the options that app.config.ts and _layout.tsx give it. Only the native packages are stand-ins.
// A map that is mounted twice runs a second controller, and one with another key loads its page anew.

interface Route {
  key: string;
  name: string;
  state?: State;
}
interface State {
  key: string;
  routeNames: string[];
  index: number;
  routes: Route[];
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
let options: { sitemap?: boolean; notFound?: boolean; skipGenerated?: boolean };

beforeAll(() => {
  // `getInitialURL` takes a missing window for a server.
  vi.stubGlobal("window", {});
  const expoConfig = appConfig({ config: {} } as never);
  const plugin = expoConfig.plugins
    ?.map((p) => (Array.isArray(p) ? p : [p]))
    .find(([name]) => name === "expo-router");
  options = fromRouter("./app.plugin.js").default(expoConfig, plugin?.[1]).extra.router;
  const reactNative = {
    Platform: { OS: "android", select: (by: { default: unknown }) => by.default },
    Linking: { getInitialURL: async () => launchedBy },
  };
  for (const [name, exports] of Object.entries({
    "react-native": reactNative,
    expo: reactNative,
    "expo-constants": { default: { expoConfig: { extra: { router: options } } } },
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

interface Props {
  name?: string;
  dangerouslySingular?: boolean;
  children?: ReactElement<Props> | ReactElement<Props>[];
}

function screensIn({ type, props }: ReactElement<Props>): Props[] {
  return type === "Screen" ? [props] : [props.children ?? []].flat().flatMap(screensIn);
}

/** The ids of the layout's screens, as the router's `useScreens` makes them. */
function layoutIds() {
  const { getSingularId } = router("utils/getSingularId");
  const singular = screensIn(RootLayout()).filter((screen) => screen.dangerouslySingular);
  return Object.fromEntries(
    singular.map(({ name }) => [name, (options: unknown) => getSingularId(name, options)]),
  );
}

/** The app as [url] launched it, or as the launcher did. */
async function launched(url: string | null) {
  launchedBy = url;
  const files = readdirSync(new URL("../../app/", import.meta.url)).map((file) => `./${file}`);
  const context = Object.assign(
    (file: string) =>
      file.startsWith("./+native-intent") ? nativeIntent : { default: () => null },
    { keys: () => files, resolve: (file: string) => file, id: "app" },
  );
  // As the router's `useStore` calls them.
  const routeNode = router("getRoutes").getRoutes(context, {
    ...options,
    skipGenerated: true,
    ignoreEntryPoints: true,
    platform: "android",
    preserveRedirectAndRewrites: true,
  });
  const { skipGenerated = false, sitemap = true, notFound = true } = options;
  const linking: Linking = router("getLinkingConfig").getLinkingConfig(routeNode, context, {
    skipGenerated,
    sitemap,
    notFound,
  });
  const { extractExpoPathFromURL } = router("fork/extractPathFromURL");
  const pathOf = (link: string) => `/${extractExpoPathFromURL([], link)}`;
  const first = await linking.getInitialURL();
  const seeded = router("global-state/createSeededNavigationState");
  let state: State = seeded.createSeededRootState(
    first === null ? undefined : linking.getStateFromPath(pathOf(first), linking.config),
    routeNode,
  );
  const { StackRouter } = router("layouts/stack-router");
  const { StackRouter: RootRouter } = router("react-navigation/native");
  const ids = layoutIds();

  function dispatch(actionFor: (registry: Map<string, unknown>) => unknown): boolean {
    const { indexNavigationTree, reduceNavigationTree, resolveOrigin } = router(
      "global-state/reduceNavigationTree",
    );
    const tree = indexNavigationTree(state);
    // The root shows its topmost route only, so what lies beneath is not mounted.
    const mounted = [state, state.routes[state.index]?.state].filter((s) => s !== undefined);
    const registry = new Map(
      mounted.map((node) => {
        const stack = node === state ? RootRouter({}) : StackRouter({});
        return [
          node.key,
          {
            reduce: (from: State, action: unknown) =>
              stack.getStateForAction(from, action, {
                routeNames: node.routeNames,
                routeGetIdList: node === state ? {} : ids,
              }),
            shouldActionChangeFocus: stack.shouldActionChangeFocus,
            getStateForRouteFocus: stack.getStateForRouteFocus,
          },
        ];
      }),
    );
    const origin = resolveOrigin(tree.rootNode, tree.nodes, registry);
    const reduced = reduceNavigationTree(actionFor(registry), registry, { origin, tree });
    if (reduced.handled) state = seeded.completeNavigationState(reduced.nextState, routeNode);
    return reduced.handled;
  }

  function go(href: string, type: "NAVIGATE" | "PUSH" | "REPLACE"): void {
    const { getNavigateAction } = router("global-state/getNavigationAction");
    const handled = dispatch((registry) => {
      const config = { registry, routeNode, linking };
      return getNavigateAction(href, {}, config, type, undefined, undefined, undefined, state)
        .action;
    });
    expect(handled).toBe(true);
  }

  // As the router's `useLinking` hears it.
  linking.subscribe((link) => {
    const target = linking.getStateFromPath(pathOf(link), linking.config) as State | undefined;
    if (target?.routes.every((route) => state.routeNames.includes(route.name))) {
      go(pathOf(link), "NAVIGATE");
    }
  });
  const open = () => state.routes.flatMap((route) => route.state?.routes ?? [route]);
  return {
    open: (link: string) => onUrl({ url: link }),
    go,
    /** Back on a screen that does not take it itself; false when there is no screen beneath. */
    back: () => dispatch(() => ({ type: "GO_BACK" })),
    screens: () => open().map((route) => route.name),
    map: () => open().find((route) => route.name === "index")?.key,
  };
}

const MAP = ["crossfog:///", "crossfog://", "crossfog:", "crossfog:///?a=1", "crossfog:///#a"];
// Taken in and answered with the map's path.
const HANDED_IN = ["file:///made-up.zip", "crossfog://dataUrl=crossfogShareKey"];
const NO_SCREEN = [
  "crossfog://index",
  "crossfog:///nowhere",
  "crossfog://nowhere/deep/?a=1#b",
  "crossfog://About",
  "crossfog://PAIR/",
  "crossfog://about/more",
  "crossfog://(group)",
  "crossfog://(group)/about",
  "crossfog://_layout",
  "crossfog://+native-intent",
  "crossfog://+not-found",
  "crossfog://_sitemap",
  "crossfog://__root",
  "crossfog://[id]",
  "crossfog://%E0%A4%A",
];

/** The app from the launcher, with [names] opened over the map by its own buttons. */
async function withOpen(names: string[]) {
  const app = await launched(null);
  for (const name of names) app.go(`/${name}`, "PUSH");
  expect(app.screens()).toEqual(["index", ...names]);
  return app;
}

describe.each([
  { names: [] },
  { names: ["about"] },
  { names: ["pair"] },
  { names: ["about", "pair"] },
])("over the map and $names", ({ names }) => {
  it.each([...MAP, ...HANDED_IN])("%s brings the one map to the front", async (link) => {
    const app = await withOpen(names);
    const map = app.map();
    await app.open(link);
    expect(app.screens()).toEqual([...names, "index"]);
    expect(app.map()).toBe(map);
  });

  it.each([...NO_SCREEN, CODE])("%s changes nothing", async (link) => {
    const app = await withOpen(names);
    const map = app.map();
    await app.open(link);
    expect(app.screens()).toEqual(["index", ...names]);
    expect(app.map()).toBe(map);
  });
});

it.each([...MAP, ...HANDED_IN, ...NO_SCREEN, CODE])(
  "%s opens the map alone when it launches the app",
  async (link) => {
    expect((await launched(link)).screens()).toEqual(["index"]);
  },
);

describe.each(["about", "pair"])("a link to %s", (name) => {
  it.each([`crossfog://${name}`, `crossfog:///${name}/`, `crossfog://${name}?a=1#b`])(
    "%s opens it over the map, once",
    async (link) => {
      const app = await launched(null);
      await app.open(link);
      await app.open(link);
      expect(app.screens()).toEqual(["index", name]);
      expect(app.back()).toBe(true);
      expect(app.screens()).toEqual(["index"]);
    },
  );

  it("launches the app with it alone, and a link to the map then opens the one map", async () => {
    const app = await launched(`crossfog://${name}`);
    expect(app.screens()).toEqual([name]);
    await app.open("crossfog:///");
    expect(app.screens()).toEqual([name, "index"]);
  });
});

it("the way out of a scan screen that launched the app leads to the one map", async () => {
  const app = await launched("crossfog://pair");
  expect(app.back()).toBe(false);
  app.go("/", "REPLACE");
  expect(app.screens()).toEqual(["index"]);
});

it("no order of links opens a screen twice, and Back closes one at a time", async () => {
  const links = ["crossfog:///", "crossfog://about", "crossfog://pair", "crossfog://nowhere"];
  let orders: string[][] = [[]];
  for (let i = 0; i < 4; i++) orders = orders.flatMap((order) => links.map((l) => [...order, l]));
  for (const first of [null, ...links]) {
    for (const order of orders) {
      const app = await launched(first);
      for (const link of order) await app.open(link);
      const screens = app.screens();
      expect(new Set(screens).size, `${first} ${order}`).toBe(screens.length);
      // The map takes Back itself: twice ends the app.
      while (app.screens().at(-1) !== "index" && app.back()) {
        screens.pop();
        expect(app.screens()).toEqual(screens);
      }
    }
  }
});

it("About opens from a map that a link brought to the front, and Back leads to that map", async () => {
  const app = await withOpen(["about"]);
  const map = app.map();
  for (let i = 0; i < 2; i++) {
    await app.open("crossfog:///");
    app.go("/about", "PUSH");
    expect(app.screens()).toEqual(["index", "about"]);
  }
  app.back();
  expect(app.screens()).toEqual(["index"]);
  expect(app.map()).toBe(map);
});
