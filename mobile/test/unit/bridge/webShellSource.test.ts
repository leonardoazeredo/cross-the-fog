import { readFileSync } from "node:fs";
import { expect, it } from "vitest";

// WebShell cannot be rendered in a unit test, so this pins the lines that join the WebView's
// messages to createWebMessageHandler; the handler's own behaviour is in webMessage.test.ts.
it("WebShell gives the WebView's onMessage to createWebMessageHandler", () => {
  const src = readFileSync(new URL("../../../src/WebShell.tsx", import.meta.url), "utf-8");
  expect(src).toMatch(
    /createWebMessageHandler\(\{[^}]*onMessage: \(msg\) => controller\.onWebMessage\(msg, webKey\)/s,
  );
  expect(src).toMatch(/abandonExport: \(id\) => exportFlow\.abandon\(id\)/);
  expect(src).toMatch(/onMessage=\{\(event\) => onWebMessage\(event\.nativeEvent\)\}/);
  expect(src).not.toMatch(/inspectWebToNative|reportDropped/);
});

// Each WebView is keyed by the number the controller gave its page and keeps the callbacks of its last render, so what an
// unmounted one still reports carries its own number. Number 0 is the controller's first page.
it("WebShell names the page in each message and each death", () => {
  const src = readFileSync(new URL("../../../src/WebShell.tsx", import.meta.url), "utf-8");
  expect(src).toMatch(/const \[webKey, setWebKey\] = useState\(0\);/);
  expect(src).toMatch(/remount\(load\) \{[^}]*setWebKey\(load\);\s*\}/);
  expect(src.match(/setWebKey\b/g)).toHaveLength(4); // the state, its hand-over (twice) and the one call
  expect(src).toMatch(/<WebView\s+key=\{webKey\}/);
  for (const event of ["onContentProcessDidTerminate", "onRenderProcessGone"]) {
    expect(src).toMatch(
      new RegExp(`${event}=\\{\\(\\) => \\{\\s*void controller\\.onProcessGone\\(webKey\\);`),
    );
  }
  expect(src.match(/controller\.(onWebMessage|onProcessGone)/g)).toHaveLength(3);
});

// The fog folder's listing is read as the saved fog's files, so a counts file there would be read as one.
it("WebShell keeps the release failure counts in the hand-off directory, not the fog one", () => {
  const src = readFileSync(new URL("../../../src/WebShell.tsx", import.meta.url), "utf-8");
  expect(src).toMatch(
    /createReleaseFailures\(\s*createExpoFileStore\(new Directory\(Paths\.document, "hand-off"\)\)/,
  );
});

// A release build must keep the WebView's default of refusing http from an https page; only the stand-in's e2e
// build opens it, so the prop is allowed under that condition alone.
it("WebShell sets mixedContentMode only when the build has a stand-in", () => {
  const src = readFileSync(new URL("../../../src/WebShell.tsx", import.meta.url), "utf-8");
  expect(src.match(/mixedContentMode/g)).toHaveLength(1);
  expect(src).toMatch(/\.\.\.\(standIn \? \{ mixedContentMode: "always" as const \} : \{\}\)/);
});
