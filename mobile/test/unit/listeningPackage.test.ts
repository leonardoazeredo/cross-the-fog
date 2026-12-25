import { execFileSync } from "node:child_process";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";
import { expect, it } from "vitest";

const mobile = join(import.meta.dirname, "../..");

/** What the Android build asks for the list of packages it generates (`ExpoModulesPackageList`). */
function resolvedModules() {
  // Expo's own copy, as in the generated settings.gradle: it is no dependency of the app.
  const fromExpo = createRequire(createRequire(join(mobile, "package.json")).resolve("expo"));
  const autolinking = dirname(fromExpo.resolve("expo-modules-autolinking/package.json"));
  const args = ["resolve", "--platform", "android", "--json"];
  const out = execFileSync(
    process.execPath,
    [join(autolinking, "bin/expo-modules-autolinking.js"), ...args],
    { cwd: mobile, encoding: "utf8" },
  );
  return (JSON.parse(out) as { modules: { projects?: { name: string; packages: string[] }[] }[] })
    .modules;
}

// Expo skips a class whose file it does not recognise without a word, and then the phone never listens.
it("has Expo start what listens for the watch when the app starts", { timeout: 60_000 }, () => {
  const projects = resolvedModules().flatMap((m) => m.projects ?? []);
  expect(projects.find((p) => p.name === "platform")?.packages).toEqual([
    "codes.madera.crossfog.platform.ListeningPackage",
  ]);
});
