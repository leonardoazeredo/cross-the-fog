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

// Android can make the screen again while the flows of the old one go on, so what a second set of would harm is the shell's.
it("WebShell takes the store, the guard and the restore's hold from the one shell, and clears the cache through it", () => {
  const src = readFileSync(new URL("../../../src/WebShell.tsx", import.meta.url), "utf-8");
  expect(src).toMatch(/const \{ fs, store, guard, hold, cleanOnce \} = openShell\(\);/);
  expect(src).toMatch(/createFlows\(\{[^}]*\n\s+hold,/);
  expect(src).toMatch(/cleanOnce\(\[scratch\.clear, exportFlow\.clear, clearShareCopies\]\);/);
  expect(src).not.toMatch(
    /createFogStore|createReloadGuard|createRestoreHold|\.clear\(|clearShareCopies\(/,
  );
  const native = readFileSync(
    new URL("../../../src/flows/nativeShell.ts", import.meta.url),
    "utf-8",
  );
  expect(native).toMatch(/^export const openShell = createShell\(\{/m);
});

// What a gone screen has asked is never answered, and a restore that waits for it would hold back every screen's walks.
it("WebShell ends its passphrase request and the wait for a restore's file from the cleanup of a once-per-mount effect", () => {
  const src = readFileSync(new URL("../../../src/WebShell.tsx", import.meta.url), "utf-8");
  expect(src).toMatch(/useEffect\(\(\) => \(\) => passphrases\.end\(\), \[passphrases\]\);/);
  for (const mode of ["backup", "restore"])
    expect(src).toContain(`askPassphrase: () => passphrases.ask("${mode}")`);
  expect(src).toContain("pickFile: () => passphrases.untilEnd(pickRestoreFile()),");
  // Flows that went on would hear the end of the restore for a page that is gone, and no screen would seem to be missing.
  expect(src).toContain("useEffect(() => flows.start(), [flows]);");
});

// Under another name the app would start without the fog that is saved on the phone.
it("the shell opens the saved fog in the document folder, under the name it has on every phone", () => {
  const src = readFileSync(new URL("../../../src/flows/nativeShell.ts", import.meta.url), "utf-8");
  expect(src).toContain('createExpoFileStore(new Directory(Paths.document, "fog"))');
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
