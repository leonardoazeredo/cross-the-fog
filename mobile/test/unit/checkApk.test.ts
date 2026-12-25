import { spawnSync } from "node:child_process";
import { chmodSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { zipSync } from "fflate";
import { afterEach, beforeEach, expect, it } from "vitest";

const SCRIPT = new URL("../../scripts/check-apk.sh", import.meta.url).pathname;
const APP = "codes.madera.crossfog";
const INTERNET = "android.permission.INTERNET";
const CAMERA = "android.permission.CAMERA";
const OWN = `${APP}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`;
const NOT_REQUIRED = ["android.hardware.camera", "android.hardware.camera.autofocus"].map(
  (f) => `  uses-feature-not-required: name='${f}'`,
);

/** What `llvm-readelf -lW` prints of a library whose LOAD segments have these alignments. */
const segments = (...aligns: string[]) =>
  [
    "Program Headers:",
    "  Type           Offset   VirtAddr           PhysAddr           FileSiz  MemSiz   Flg Align",
    "  PHDR           0x000040 0x0000000000000040 0x0000000000000040 0x0002a0 0x0002a0 R   0x8",
    ...aligns.map(
      (align) =>
        `  LOAD           0x09acb0 0x000000000009ecb0 0x000000000009ecb0 0x096640 0x096640 R E ${align}`,
    ),
    "  NOTE           0x0002e0 0x00000000000002e0 0x00000000000002e0 0x0000bc 0x0000bc R   0x4",
  ].join("\n");
const ALIGNED = { "lib/arm64-v8a/liba.so": segments("0x4000", "0x4000") };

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

/** What a library holds that the APK keeps with a wrong checksum. */
const DAMAGED = "damaged";

/** Runs the script on an APK that stand-ins for `aapt2` and `llvm-readelf` describe; the latter prints the library. */
function check(
  permissions: string[],
  features = NOT_REQUIRED,
  libraries: Record<string, string> = ALIGNED,
  cutOff = 0,
) {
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
  tool(
    "ndk/27/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf",
    '[[ "$1" == -lW ]] && ! grep "not a library" "$2" && cat "$2"',
  );
  const files = Object.entries({ "classes.dex": "", ...libraries });
  const apk = join(home, "made-up.apk");
  const zip = zipSync(Object.fromEntries(files.map(([n, text]) => [n, Buffer.from(text)])), {
    level: 0,
  });
  const whole = zip.subarray(0, zip.length - cutOff);
  writeFileSync(
    apk,
    Buffer.from(whole).toString("latin1").replaceAll(DAMAGED, "DAMAGED"),
    "latin1",
  );
  const env = { ...process.env, ANDROID_HOME: home };
  const run = spawnSync("bash", [SCRIPT, apk], { env, encoding: "utf8" });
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

it("passes when every segment of every 64-bit library is aligned to 16 KB or more, and counts them", () => {
  const { status, out } = check(uses(INTERNET, CAMERA), NOT_REQUIRED, {
    ...ALIGNED,
    "lib/x86_64/liba.so": segments("0x10000"),
    // Only 64-bit devices have 16 KB pages.
    "lib/armeabi-v7a/liba.so": segments("0x1000"),
  });
  expect(out).toContain("OK 16k-elf: 2 libraries\n");
  expect(status).toBe(0);
});

it("fails on libraries that are not aligned to 16 KB, and names each", () => {
  const { status, out } = check(uses(INTERNET, CAMERA), NOT_REQUIRED, {
    ...ALIGNED,
    "lib/arm64-v8a/libb.so": segments("0x4000", "0x1000", "0x4000"),
    "lib/x86_64/libc.so": segments("0x2000"),
  });
  expect(status).toBe(1);
  expect(out).toContain(
    "FAIL 16k-elf (want 0x4000 or more; found: lib/arm64-v8a/libb.so:0x1000 lib/x86_64/libc.so:0x2000)\n",
  );
});

it.each([
  ["there is no library", {}, "no .so for arm64-v8a or x86_64"],
  [
    "a library shows no segment",
    { ...ALIGNED, "lib/x86_64/libd.so": segments() },
    "lib/x86_64/libd.so has no LOAD segment",
  ],
  [
    "a library cannot be read",
    { ...ALIGNED, "lib/x86_64/libe.so": "not a library" },
    "lib/x86_64/libe.so could not be read",
  ],
  [
    "a library cannot be unpacked",
    { ...ALIGNED, "lib/x86_64/libf.so": `${segments("0x4000")}\n${DAMAGED}` },
    "the libraries could not be unpacked: unzip ended with 2",
  ],
])("fails when %s", (_what, libraries, why) => {
  const { status, out } = check(uses(INTERNET, CAMERA), NOT_REQUIRED, libraries);
  expect(status).toBe(1);
  expect(out).toContain(`FAIL 16k-elf (${why})\n`);
});

it("tells an APK that is cut off from a damaged library", () => {
  const { status, out } = check(uses(INTERNET, CAMERA), NOT_REQUIRED, ALIGNED, 40);
  expect(status).toBe(1);
  expect(out).toContain("FAIL 16k-elf (the libraries could not be unpacked: unzip ended with 9)\n");
});
