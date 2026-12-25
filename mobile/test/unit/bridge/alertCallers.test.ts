import { readdirSync, readFileSync } from "node:fs";
import { expect, it } from "vitest";
import { COPY } from "../../../src/copy.js";

const root = new URL("../../../", import.meta.url);
const read = (path: string) => readFileSync(new URL(path, root), "utf-8");

const files = ["src", "app"].flatMap((dir) =>
  readdirSync(new URL(dir, root), { recursive: true, encoding: "utf-8" })
    .filter((f) => /\.tsx?$/.test(f))
    .map((f) => `${dir}/${f}`),
);

// An alert that bypasses the owner can replace one of its questions, or be lost in the background.
it("only the owner, the e2e fixture picker and notify's iOS branch reach Alert", () => {
  // Any mention, so that an alias, a default import or a deep path cannot slip past.
  expect(files.filter((f) => /\bAlert\b/.test(read(f))).sort()).toEqual([
    "src/WebShell.tsx",
    "src/e2e/fixturePicker.ts",
    "src/ui/nativeAlerts.ts",
  ]);
  // A namespace import or a require could hand Alert on without naming it.
  const wholesale = files.filter((f) =>
    /\*\s*(as\s+\w+\s+)?from\s*["']react-native["']|(require|import)\(\s*["']react-native["']/.test(
      read(f),
    ),
  );
  expect(wholesale).toEqual([]);

  const shell = read("src/WebShell.tsx");
  // The import and the one call.
  expect(shell.match(/\bAlert\b/g)).toHaveLength(2);
  expect(shell).toMatch(
    /function notify\([^{]*\{\s*if \(Platform\.OS === "android"\) \{[^}]*\} else \{\s*Alert\.alert\(text\);/,
  );
});

// Not useFocusEffect: its cleanup also runs when About opens, over a shell that stays mounted.
it("WebShell ends its alerts from the cleanup of a once-per-mount effect", () => {
  const shell = read("src/WebShell.tsx");
  expect(shell).toMatch(/useEffect\(\(\) => \(\) => alerts\.end\(\), \[alerts\]\);/);
  expect(shell.match(/alerts\.end\b/g)).toHaveLength(1);
});

// A module-level handle would be ended for good when Android rebuilds the screen.
it("WebShell takes its alert handle once, inside buildController", () => {
  const shell = read("src/WebShell.tsx");
  const take = /nativeAlerts\.shell\(\)/g;
  expect(shell.match(take)).toHaveLength(1);
  const body = shell.match(/function buildController\([\s\S]*?\n\} \{\n([\s\S]*?)\n\}\n/)?.[1];
  expect(body?.match(take)).toHaveLength(1);
});

// The open settles what a restore left, so it must wait for one that is running.
it("WebShell opens the history behind the gate that a restore holds", () => {
  const shell = read("src/WebShell.tsx");
  expect(shell).toMatch(/open: \(\) => historyGate\.shared\(\(\) => createDatabase\(\)\),/);
  expect(shell.match(/\bcreateDatabase\(/g)).toHaveLength(1);
});

// Letter for letter: the owner approved these texts.
it("asks before a restore, and tells of one without fog, in the owner's words", () => {
  expect(COPY.restoreConfirmMessage).toBe(
    "Your history, routes and settings here are replaced, and your saved fog if the backup has one. This can't be undone.",
  );
  expect(COPY.restoreDoneFogStays).toBe(
    "Restored: history, routes and settings. This backup has no saved fog, so the fog on this phone stays.",
  );
  expect(COPY.restoreDoneNoFog).toBe(
    "Restored: history, routes and settings. This backup has no saved fog.",
  );
  expect(read("src/WebShell.tsx")).toMatch(
    /alerts\.confirm\(\s*COPY\.restoreConfirmTitle,\s*COPY\.restoreConfirmMessage,\s*COPY\.replaceEverything,\s*\)/,
  );
});

it("raises the restore result and the start-up history alerts through the owner", () => {
  const shell = read("src/WebShell.tsx");
  expect(shell).toMatch(/\balert: alerts\.result\b/);
  expect(shell).toMatch(
    /openHistoryAtStart\(\{[^}]*\bresult: alerts\.result,\s*notice: alerts\.notice,\s*noticeRead: restoreNoticeRead,\s*noticeDue: restoreNoticeDue,\s*\}\)/,
  );
});
