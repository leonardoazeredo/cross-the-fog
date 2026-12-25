import { readdirSync } from "node:fs";
import { createRequire } from "node:module";
import { beforeAll, describe, expect, it, vi } from "vitest";
import { holdLinkRouter } from "../../src/linkRouter.js";
import { bundleApp, startApp, turn } from "../support/mountedRouter.js";

const nativeIntent = await import("../../app/+native-intent.js");

// What a link does to the open screens, over the installed expo-router: its route tree, its link handling and its
// stack's reducer. Only the native packages are stand-ins. A map that is mounted twice runs a second controller, and one
// with another key loads its page anew.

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

it("runs over the expo-router whose insides these tests were written against", () => {
  // Another version may handle a link in another way than what is loaded here: look at its link handling again, and run
  // the links on a build, before the number is changed.
  expect(fromRouter("./package.json").version).toBe("58.0.20");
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
  // As the router's `useStore` calls them, so with its own not-found screen and sitemap.
  const routeNode = router("getRoutes").getRoutes(context, {
    skipGenerated: true,
    ignoreEntryPoints: true,
    platform: "android",
    preserveRedirectAndRewrites: true,
  });
  const linking: Linking = router("getLinkingConfig").getLinkingConfig(routeNode, context, {
    skipGenerated: false,
    sitemap: true,
    notFound: true,
  });
  const { extractExpoPathFromURL } = router("fork/extractPathFromURL");
  const pathOf = (link: string) => `/${extractExpoPathFromURL([], link)}`;
  const first = await linking.getInitialURL();
  const seeded = router("global-state/createSeededNavigationState");
  let state: State = seeded.createSeededRootState(
    first === null ? undefined : linking.getStateFromPath(pathOf(first), linking.config),
    routeNode,
  );

  /** What the router does with [link] for `navigate` and `dismissTo`. */
  function go(link: string, event: "NAVIGATE" | "POP_TO"): void {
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
      { event },
      { registry, routeNode, linking },
      event,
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

  // What the handler answers with a path, the router opens itself.
  linking.subscribe((link) => go(link, "NAVIGATE"));
  holdLinkRouter({
    dismissTo: (href) => go(String(href), "POP_TO"),
    navigate: (href) => go(String(href), "NAVIGATE"),
  });
  // A screen beside the layout, such as the router's own not-found screen, shows under its own name.
  const open = () => state.routes.flatMap((route) => route.state?.routes ?? [route]);
  return {
    open: (link: string) => onUrl({ url: link }),
    tap: (href: string) => go(href, "NAVIGATE"),
    screens: () => open().map((route) => route.name),
    keys: () => open().map((route) => route.key),
  };
}

const MAP = ["crossfog:///", "crossfog://", "crossfog:", "crossfog:///?a=1", "crossfog:///#a"];
const HANDED_IN = ["file:///made-up.zip", "crossfog://dataUrl=crossfogShareKey"];
const UNKNOWN = [
  "crossfog://index",
  "crossfog:///nowhere",
  "crossfog://nowhere/deep/?a=1#b",
  "crossfog://nowhere?to=/about",
  "crossfog://About",
  "crossfog://PAIR/",
  "crossfog://about/more",
  "crossfog://aboutmore",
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
const forms = (name: string) => [
  `crossfog://${name}`,
  `crossfog:///${name}`,
  `crossfog:${name}`,
  `crossfog:///${name}/`,
  `crossfog://${name}//`,
  `crossfog://${name}?a=1#b`,
  `crossfog://${name}/#b`,
];
const LINKS = [
  ...[...MAP, ...HANDED_IN, ...UNKNOWN].map((link) => ({ link, over: [] as string[] })),
  ...["about", "pair"].flatMap((name) => forms(name).map((link) => ({ link, over: [name] }))),
];

// The names that the handler takes are the router's own reading of a link.
it.each(LINKS)("the router reads no other screen in $link than $over", async ({ link, over }) => {
  const app = await launched(null);
  app.tap(link);
  const named = app.screens().filter((name) => name === "about" || name === "pair");
  expect(named).toEqual(over);
});

it.each(LINKS)("$link launches the app with $over or the map", async ({ link, over }) => {
  expect((await launched(link)).screens()).toEqual(over.length === 0 ? ["index"] : over);
});

describe.each([
  { start: null, taps: [] },
  { start: null, taps: ["/about"] },
  { start: null, taps: ["/pair"] },
  { start: null, taps: ["/about", "/pair"] },
  { start: "crossfog://about", taps: [] },
  { start: "crossfog://pair", taps: [] },
])("over $start and $taps", ({ start, taps }) => {
  async function running() {
    const app = await launched(start);
    for (const href of taps) app.tap(href);
    return app;
  }

  it.each(LINKS)("$link leads to the one map with $over on top", async ({ link, over }) => {
    const app = await running();
    const before = app.keys();
    await app.open(link);
    expect(app.screens()).toEqual(["index", ...over]);
    // The map that was there stays, and no other screen that stays has another place.
    if (start === null) expect(app.keys()[0]).toBe(before[0]);
    for (const [place, key] of app.keys().entries()) {
      if (before.includes(key)) expect(before[place]).toBe(key);
    }
  });

  it("a pairing code's link changes nothing", async () => {
    const app = await running();
    const before = app.keys();
    await app.open(CODE);
    expect(app.keys()).toEqual(before);
  });
});

it("a pairing code's link that launches the app opens the map alone", async () => {
  expect((await launched(CODE)).screens()).toEqual(["index"]);
});

it.each(["about", "pair"])("a link to %s over that screen opens a new one", async (name) => {
  const app = await launched(null);
  app.tap(`/${name}`);
  const before = app.keys();
  await app.open(`crossfog://${name}`);
  expect(app.keys()[1]).not.toBe(before[1]);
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

const THREE = ["crossfog:///", "crossfog://about", "crossfog://pair"];
/** The screens after [link], one of the three. */
const opened = (link: string) => ["index", ...(link.match(/\w+$/) ?? [])];
const STARTS = [null, "crossfog://about", "crossfog://pair"];

it.each(STARTS)(
  "any four links in a row in the app that %s launched leave one map",
  async (start) => {
    const orders = THREE.map((link) => [link]);
    for (const order of orders)
      if (order.length < 4) orders.push(...THREE.map((l) => [...order, l]));
    for (const order of orders.filter(({ length }) => length === 4)) {
      const app = await launched(start);
      for (const link of order) {
        await app.open(link);
        expect(app.screens(), order.join()).toEqual(opened(link));
      }
    }
  },
);

// What a link opens is there some turns after it, so a second link or Back can come before. All this ends in one map.
describe("mounted by React", () => {
  let bundle: string;
  beforeAll(async () => {
    bundle = await bundleApp();
  });
  const turns = async (count: number) => {
    for (let i = 0; i < count; i++) await turn();
  };

  it.each(STARTS)(
    "two links, at once or some turns apart, in the app that %s launched",
    async (start) => {
      const app = startApp(bundle);
      for (const first of THREE)
        for (const second of THREE)
          for (const apart of [0, 1, 3]) {
            const root = app.mount(start);
            expect(await root.settled()).toEqual(start === null ? ["index"] : [opened(start)[1]]);
            app.open(first);
            await turns(apart);
            app.open(second);
            expect(await root.settled(), `${first} ${second} ${apart}`).toEqual(opened(second));
            root.end();
          }
    },
  );

  it.each(STARTS)("Back on the scan screen in the app that %s launched", async (start) => {
    const app = startApp(bundle);
    const root = app.mount(start);
    await root.settled();
    if (start !== "crossfog://pair") app.open("crossfog://pair");
    expect((await root.settled()).at(-1)).toBe("pair");
    app.pressBack();
    expect(await root.settled()).toEqual(["index"]);
  });

  it.each(THREE)("Back on the scan screen 0 to 5 turns after %s", async (link) => {
    const app = startApp(bundle);
    for (const start of [null, "crossfog://pair"])
      for (let apart = 0; apart <= 5; apart++) {
        const root = app.mount(start);
        await root.settled();
        if (start === null) app.open("crossfog://pair");
        expect((await root.settled()).at(-1)).toBe("pair");
        app.open(link);
        await turns(apart);
        app.pressBack();
        expect(await root.settled(), `${start} ${apart}`).toEqual(["index"]);
        root.end();
      }
  });

  // Android rebuilds the activity for a new font size, and the new root can be there before the old one ends.
  it.each(["before the second mounts", "while it mounts", "once it is there"])(
    "links reach a second root when the first one ends %s",
    async (end) => {
      for (const open of THREE) {
        const app = startApp(bundle);
        const first = app.mount();
        await first.settled();
        app.open(open);
        await first.settled();
        if (end === "before the second mounts") first.end();
        const second = app.mount();
        // By then the new root holds the links, so the end of the old one must not take them away.
        await turns(5);
        if (end === "while it mounts") first.end();
        expect(await second.settled()).toEqual(["index"]);
        if (end === "once it is there") first.end();
        for (const link of [...THREE, ...THREE]) {
          app.open(link);
          expect(await second.settled(), `${open} ${link}`).toEqual(opened(link));
        }
      }
    },
  );
});
