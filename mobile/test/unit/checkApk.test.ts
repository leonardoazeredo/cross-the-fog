import { spawnSync } from "node:child_process";
import { chmodSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeEach, expect, it } from "vitest";

const SCRIPT = new URL("../../scripts/check-apk.sh", import.meta.url).pathname;
const APP = "codes.madera.crossfog";
const INTERNET = "android.permission.INTERNET";
const CAMERA = "android.permission.CAMERA";
const OWN = `${APP}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`;
const NOT_REQUIRED = ["android.hardware.camera", "android.hardware.camera.autofocus"].map(
  (f) => `  uses-feature-not-required: name='${f}'`,
);

let home: string;

beforeEach(() => {
  home = mkdtempSync(join(tmpdir(), "check-apk-"));
});
afterEach(() => rmSync(home, { recursive: true }));

function tool(path: string, script: string): void {
  const file = join(home, path);
  mkdirSync(join(file, ".."), { recursive: true });
  writeFileSync(file, `#!/bin/bash\n${script}\n`);
  chmodSync(file, 0o755);
}

/** Runs the script on an APK that a stand-in for `aapt2` describes. */
function check(permissions: string[], features = NOT_REQUIRED) {
  const badging = [
    `package: name='${APP}' versionCode='1'`,
    "targetSdkVersion:'36'",
    "feature-group: label=''",
    ...features,
  ];
  writeFileSync(join(home, "badging"), badging.join("\n"));
  const declared = [`package: ${APP}`, ...permissions, `permission: ${OWN}`];
  writeFileSync(join(home, "permissions"), declared.join("\n"));
  tool("build-tools/36.0.0/aapt2", `cat "${home}/$2"`);
  tool("build-tools/36.0.0/zipalign", "exit 0");
  mkdirSync(join(home, "ndk/27"), { recursive: true });
  const env = { ...process.env, ANDROID_HOME: home };
  const run = spawnSync("bash", [SCRIPT, "made-up.apk"], { env, encoding: "utf8" });
  return { status: run.status, out: run.stdout };
}

const uses = (...names: string[]) => names.map((n) => `uses-permission: name='${n}'`);

it("passes with the network, the camera and androidx.core's own permission, and names them", () => {
  const { status, out } = check(uses(INTERNET, CAMERA, OWN));
  expect(out).toContain(`OK permissions: ${CAMERA} ${INTERNET}\n`);
  expect(out).toContain(
    "OK camera features not required: android.hardware.camera android.hardware.camera.autofocus\n",
  );
  expect(status).toBe(0);
  expect(check(uses(INTERNET, CAMERA)).status).toBe(0);
});

it.each([
  ["another permission of Android", "android.permission.ACCESS_NETWORK_STATE"],
  ["one whose name goes on after an allowed one", "android.permission.CAMERA_OPEN_CLOSE_LISTENER"],
  ["one from outside Android's own", "com.example.PERMISSION"],
  [
    "the receiver permission of another app",
    "com.example.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
  ],
  ["another one under the app's name", `${APP}.permission.C2D_MESSAGE`],
])("fails on %s", (_what, name) => {
  const { status, out } = check(uses(INTERNET, CAMERA, OWN, name));
  expect(status).toBe(1);
  expect(out).toMatch(/^FAIL permissions/);
  expect(out).toContain(name);
});

it("fails on one that only newer versions of Android ask for", () => {
  const other = "uses-permission-sdk-23: name='android.permission.RECORD_AUDIO'";
  expect(check([...uses(INTERNET, CAMERA), other]).status).toBe(1);
});

it.each([INTERNET, CAMERA])("fails without %s", (missing) => {
  const { status, out } = check(uses(...[INTERNET, CAMERA].filter((n) => n !== missing)));
  expect(status).toBe(1);
  expect(out).toMatch(/^FAIL permissions/);
});

it.each([
  ["autofocus is not declared", NOT_REQUIRED.slice(0, 1)],
  ["the camera is required", ["  uses-feature: name='android.hardware.camera'", ...NOT_REQUIRED]],
  [
    "the permission implies another camera feature",
    [...NOT_REQUIRED, "  uses-implied-feature: name='android.hardware.camera.any' reason='x'"],
  ],
])("fails when %s", (_what, features) => {
  const { status, out } = check(uses(INTERNET, CAMERA), features);
  expect(status).toBe(1);
  expect(out).toContain("FAIL camera features");
});
