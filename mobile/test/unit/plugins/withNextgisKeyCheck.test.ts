import { createRequire } from "node:module";
import { expect, it } from "vitest";

const require = createRequire(import.meta.url);
const {
  applyNextgisKeyCheck,
  MARKER,
  MANIFEST_MARKER,
} = require("../../../plugins/withNextgisKeyCheck.cjs");

const GRADLE = 'apply plugin: "com.android.application"\n';

it("checks in a task that is never up to date, which every release bundle task depends on and no other variant's does", () => {
  const out = applyNextgisKeyCheck(GRADLE);
  expect(out.startsWith(GRADLE)).toBe(true);
  expect(out).toContain('tasks.register("crossfogReleaseChecks")');
  expect(out).toContain("outputs.upToDateWhen { false }");
  expect(out).toContain("doLast");
  expect(out).not.toContain("doFirst");
  expect(out).toMatch(
    /tasks\.matching \{ it\.name ==~ \/createBundle\.\*ReleaseJsAndAssets\/ \}\.configureEach \{\s+dependsOn\("crossfogReleaseChecks"\)/,
  );
  expect(out).not.toMatch(/createBundle\.\*JsAndAssets/);
});

it("reads NEXTGIS_OVERPASS_KEY and CROSSFOG_E2E, so an e2e build is let through", () => {
  const out = applyNextgisKeyCheck(GRADLE);
  expect(out).toContain('providers.environmentVariable("NEXTGIS_OVERPASS_KEY")');
  expect(out).toContain('providers.environmentVariable("CROSSFOG_E2E")');
});

it("fails with a line that names the variable and never prints a value", () => {
  const out = applyNextgisKeyCheck(GRADLE);
  expect(out).toContain("GradleException");
  expect(out).toContain("NEXTGIS_OVERPASS_KEY is not set");
  // The key must never reach Gradle output or a build log.
  const throwLine = out.split("\n").find((l: string) => l.includes("GradleException")) ?? "";
  expect(throwLine).not.toMatch(/\$\{?\w*[kK]ey/);
});

it("fails an e2e build whose release build type is signed with anything but the debug key", () => {
  const out = applyNextgisKeyCheck(GRADLE);
  expect(out).toContain("android.buildTypes.release.signingConfig");
  expect(out).toContain('releaseSigning.name != "debug"');
  expect(out).toContain(
    'throw new GradleException("CROSSFOG_E2E=1 is set with the release signing config: an e2e build must not be signed for release")',
  );
});

it("tests the e2e guard before the key, so an e2e build with release signing fails whatever the key", () => {
  const out = applyNextgisKeyCheck(GRADLE);
  expect(out.indexOf("CROSSFOG_E2E=1 is set with")).toBeLessThan(
    out.indexOf("NEXTGIS_OVERPASS_KEY is not set"),
  );
});

it("names the e2e variable only: no environment value reaches either message", () => {
  const out = applyNextgisKeyCheck(GRADLE);
  for (const line of out.split("\n").filter((l: string) => l.includes("GradleException"))) {
    expect(line).not.toMatch(/\$|\.get\(\)/);
  }
});

it("is idempotent, since prebuild runs again on an existing android folder", () => {
  const once = applyNextgisKeyCheck(GRADLE);
  expect(applyNextgisKeyCheck(once)).toBe(once);
  expect(once.split(MARKER).length).toBe(2);
});

it("checks the merged release manifest in a second task, hung on what packages the release", () => {
  const out = applyNextgisKeyCheck(GRADLE);
  expect(out).toContain('tasks.register("crossfogReleaseManifestCheck")');
  expect(out).toContain(
    "dependsOn { tasks.matching { it.name ==~ /process.*ReleaseMainManifest/ } }",
  );
  expect(out).toContain(
    "def manifestTasks = tasks.matching { it.name ==~ /process.*ReleaseMainManifest/ }",
  );
  expect(out).not.toContain('"processReleaseMainManifest"');
  expect(out).not.toContain('"packageRelease"');
  expect(out).toMatch(
    /tasks\.matching \{ it\.name ==~ \/package\[A-Za-z0-9\]\*Release\(Bundle\)\?\/ \}\.configureEach \{\s+dependsOn\("crossfogReleaseManifestCheck"\)/,
  );
  expect(out).toContain("manifests.any { it == null }");
  // The manifest task needs the bundle task's output, so the first task must not wait for it.
  const first = out.slice(
    out.indexOf('tasks.register("crossfogReleaseChecks")'),
    out.indexOf(MANIFEST_MARKER, out.indexOf(MARKER)),
  );
  expect(first).not.toContain("processReleaseMainManifest");
});

it("fails on usesCleartextTraffic=true or a network security config, with the fix in the message and no value", () => {
  const out = applyNextgisKeyCheck(GRADLE);
  expect(out).toContain('/(?i)android:usesCleartextTraffic\\s*=\\s*"true"/');
  expect(out).toContain("android:networkSecurityConfig");
  expect(out).toContain("run pnpm exec expo prebuild -p android");
  const line = out.split("\n").find((l: string) => l.includes("allows cleartext")) ?? "";
  expect(line).not.toMatch(/\$|\.get\(\)|manifestText/);
});

it("skips the manifest check for an e2e build", () => {
  const out = applyNextgisKeyCheck(GRADLE);
  const task = out.slice(out.indexOf('tasks.register("crossfogReleaseManifestCheck")'));
  expect(task.indexOf('environmentVariable("CROSSFOG_E2E")')).toBeLessThan(
    task.indexOf("def manifests"),
  );
});

it("adds the manifest block to an android folder prebuilt with only the key check, and only once", () => {
  const oldOnly = `${GRADLE}\n${MARKER}\n`;
  const out = applyNextgisKeyCheck(oldOnly);
  expect(out).toContain(MANIFEST_MARKER);
  expect(out.split(MARKER).length).toBe(2);
  expect(applyNextgisKeyCheck(out)).toBe(out);
});
