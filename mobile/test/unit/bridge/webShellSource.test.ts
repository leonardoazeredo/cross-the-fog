import { readFileSync } from "node:fs";
import { expect, it } from "vitest";

// WebShell cannot be rendered in a unit test, so this pins the lines that join the WebView's
// messages to createWebMessageHandler; the handler's own behaviour is in webMessage.test.ts.
it("WebShell gives the WebView's onMessage to createWebMessageHandler", () => {
  const src = readFileSync(new URL("../../../src/WebShell.tsx", import.meta.url), "utf-8");
  expect(src).toMatch(/createWebMessageHandler\(\{[^}]*onMessage: controller\.onWebMessage/s);
  expect(src).toMatch(/abandonExport: \(id\) => exportFlow\.abandon\(id\)/);
  expect(src).toMatch(/onMessage=\{\(event\) => onWebMessage\(event\.nativeEvent\)\}/);
  expect(src).not.toMatch(/inspectWebToNative|reportDropped/);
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
