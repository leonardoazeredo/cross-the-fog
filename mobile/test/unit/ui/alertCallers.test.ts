import { readdirSync, readFileSync } from "node:fs";
import { expect, it } from "vitest";

const root = new URL("../../../", import.meta.url);
const read = (path: string) => readFileSync(new URL(path, root), "utf-8");

const files = ["src", "app"].flatMap((dir) =>
  readdirSync(new URL(dir, root), { recursive: true, encoding: "utf-8" })
    .filter((f) => /\.tsx?$/.test(f))
    .map((f) => `${dir}/${f}`),
);

// An alert that bypasses the owner can replace one of its questions, or be lost in the background.
it("only the owner, the e2e fixture picker and notify's iOS branch reach Alert", () => {
  const importers = files.filter((f) =>
    [...read(f).matchAll(/(?:import|export)\s[^;'"]*?\{([^}]*)\}\s*from\s*["']react-native["']/g)]
      .flatMap((m) => m[1]!.split(","))
      .some((name) => /^\s*(type\s+)?Alert\b/.test(name)),
  );
  expect(importers.sort()).toEqual([
    "src/WebShell.tsx",
    "src/e2e/fixturePicker.ts",
    "src/ui/nativeAlerts.ts",
  ]);
  // A namespace import or a require would reach Alert without naming it in an import.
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
  expect(read("src/WebShell.tsx")).toMatch(
    /useEffect\(\(\) => \(\) => alerts\.end\(\), \[alerts\]\);/,
  );
});
