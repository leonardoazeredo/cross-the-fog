import { createRequire } from "node:module";
import { dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { build } from "esbuild";
import { createContext } from "react";

// The app's layout, link handler and scan screen over the installed expo-router and mounted by React, for what depends on
// when React has a link's screens ready. The native packages are stand-ins, and the map and About say only their name.
// expo-router brings react-dom, which takes the place of React Native's renderer.

const mobile = fileURLToPath(new URL("../../", import.meta.url));
const fromRouter = createRequire(
  createRequire(import.meta.url).resolve("expo-router/package.json"),
);
// It has no types of its own.
const { JSDOM } = createRequire(import.meta.url)("jsdom");
const reactDom = dirname(fromRouter.resolve("react-dom/package.json"));

const ENTRY = `
const React = require("react");
// react-dom refuses a React of another patch version than its own.
React.version = require("react-dom/package.json").version;
const { createRoot } = require("react-dom/client");
const { ExpoRoot } = require("expo-router/build/ExpoRoot");
const screen = (name, Inner) => ({
  default: () => <i data-screen={name}>{Inner && <Inner />}</i>,
});
const files = {
  "./_layout.tsx": require("./app/_layout.tsx"),
  "./+native-intent.ts": require("./app/+native-intent.ts"),
  "./index.tsx": screen("index"),
  "./about.tsx": screen("about"),
  "./pair.tsx": screen("pair", require("./app/pair.tsx").default),
};
const context = Object.assign((file) => files[file], {
  keys: () => Object.keys(files),
  resolve: (file) => file,
  id: "app",
});
module.exports = (element) => {
  const root = createRoot(element);
  root.render(<ExpoRoot context={context} />);
  return () => root.unmount();
};
`;

export async function bundleApp(): Promise<string> {
  const { outputFiles } = await build({
    stdin: { contents: ENTRY, resolveDir: mobile, loader: "jsx" },
    bundle: true,
    write: false,
    format: "cjs",
    platform: "node",
    mainFields: ["main"],
    conditions: ["react-native"],
    resolveExtensions: [".android.js", ".native.js", ".tsx", ".ts", ".js", ".json"],
    jsx: "automatic",
    define: {
      "process.env.NODE_ENV": '"production"',
      "process.env.EXPO_OS": '"android"',
      __DEV__: "false",
      requestAnimationFrame: "setImmediate",
      cancelAnimationFrame: "clearImmediate",
      // Turns alone move everything on. React holds the first screen back for 300 ms.
      setTimeout: "setImmediate",
      clearTimeout: "clearImmediate",
    },
    alias: { "react-dom": reactDom },
    loader: { ".png": "empty", ".xml": "empty" },
    external: [
      "react-native",
      "react-native-*",
      "@react-native-*",
      "@expo/*",
      "@radix-ui/*",
      "expo",
      "expo/*",
      "expo-constants",
      "expo-linking",
      "expo-modules-core",
      "expo-share-intent",
      "*/platform/qrScanView",
      "*/platform/crashLog.js",
      "*/link/watchLink.js",
    ],
    logLevel: "error",
  });
  return outputFiles[0]!.text;
}

/** A component that shows what is in it. Whatever else is asked of it is such a component too. */
function anything(): unknown {
  const members: Record<PropertyKey, unknown> = {};
  function shows(props?: { children?: unknown }) {
    return props?.children;
  }
  return new Proxy(shows, {
    get(target, name) {
      // React and Promise look at these to see what they have in hand.
      if (typeof name === "symbol" || name in target || REACT_ASKS.has(name)) {
        return Reflect.get(target, name);
      }
      members[name] ??= anything();
      return members[name];
    },
  });
}
const REACT_ASKS = new Set(["$$typeof", "then", "render", "compare", "type", "defaultProps"]);

const over = (known: object) => {
  const rest = anything() as object;
  return new Proxy(known, { get: (own, name) => Reflect.get(name in own ? own : rest, name) });
};

/** A process of the app. */
export function startApp(bundle: string) {
  const { window } = new JSDOM("");
  const listeners = new Set<(event: { url: string }) => void>();
  const backs: (() => boolean)[] = [];
  let launchedBy: string | null = null;
  const Linking = {
    getInitialURL: async () => launchedBy,
    addEventListener: (_: "url", listener: (event: { url: string }) => void) => {
      listeners.add(listener);
      return { remove: () => listeners.delete(listener) };
    },
    createURL: (path: string) => `crossfog://${path}`,
    unwrapDevLaunchURL: (url: string) => url,
  };
  const Platform = {
    OS: "android",
    Version: 36,
    select: (by: Record<string, unknown>) => by.android ?? by.native ?? by.default,
  };
  const size = { x: 0, y: 0, width: 1, height: 1 };
  const edges = { top: 0, right: 0, bottom: 0, left: 0 };
  const never = () => new Promise(() => {});
  const natives: Record<string, object> = {
    "react-native": {
      Platform,
      Linking,
      StyleSheet: { create: (styles: unknown) => styles, flatten: (style: unknown) => style },
      I18nManager: { getConstants: () => ({ isRTL: false }) },
      AppState: { addEventListener: () => ({ remove() {} }) },
      BackHandler: {
        addEventListener: (_: string, back: () => boolean) => {
          backs.push(back);
          return { remove: () => void backs.splice(backs.indexOf(back), 1) };
        },
      },
      PermissionsAndroid: { PERMISSIONS: {}, check: never, request: never },
      Dimensions: { get: () => size },
      useColorScheme: () => "light",
      useWindowDimensions: () => size,
    },
    "react-native-safe-area-context": {
      SafeAreaInsetsContext: createContext(edges),
      SafeAreaFrameContext: createContext(size),
      useSafeAreaInsets: () => edges,
      useSafeAreaFrame: () => size,
    },
    expo: { Platform },
    "expo/dom": { IS_DOM: false },
    "expo-constants": { __esModule: true, default: {} },
    "expo-linking": Linking,
    "expo-share-intent": { useShareIntentContext: () => ({ hasShareIntent: false }) },
    "../src/platform/crashLog.js": { logCrash() {} },
    "../link/watchLink.js": { createNativeWatchLink: () => ({ cancelPair: never, status: never }) },
  };
  const module = {
    exports:
      (_: Element): (() => void) =>
      () => {},
  };
  new Function("require", "module", "window", "document", bundle)(
    (name: string) => over(natives[name] ?? {}),
    module,
    window,
    window.document,
  );

  return {
    /** Mounts a root for an activity that [link] launched, or the launcher. */
    mount(link: string | null = null) {
      launchedBy = link;
      const element = window.document.createElement("div");
      const end = module.exports(element);
      const screens = () =>
        [...element.querySelectorAll("[data-screen]")].map((e) => e.getAttribute("data-screen"));
      /** The open screens, once nothing has changed for long enough. */
      async function settled() {
        for (let shown = "", still = 0; shown === "" || still < 50; still++) {
          await turn();
          const now = screens().join();
          if (now !== shown) still = 0;
          shown = now;
        }
        return screens();
      }
      return { settled, end };
    },
    open(url: string) {
      for (const listener of [...listeners]) listener({ url });
    },
    pressBack: () => [...backs].reverse().some((back) => back()),
  };
}

/** One turn of the event loop, in which React does a part of its work. */
export const turn = () => new Promise((resolve) => setImmediate(resolve));
