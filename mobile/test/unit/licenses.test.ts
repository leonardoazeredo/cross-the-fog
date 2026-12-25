import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  GRADLE_DEPENDENCIES,
  parsePnpmLicenses,
  withGradleDependencies,
} from "../../scripts/licenses.js";

const sample = JSON.stringify({
  MIT: [
    { name: "zod", versions: ["4.1.0"], paths: ["/nm/zod"], license: "MIT" },
    { name: "expo", versions: ["57.0.1"], paths: ["/nm/expo"], license: "MIT" },
  ],
  "0BSD": [{ name: "tslib", versions: ["2.6.0", "2.8.1"], paths: ["/nm/tslib"], license: "0BSD" }],
});
const plainManifest = () => ({});

describe("parsePnpmLicenses", () => {
  it("flattens, splits versions and sorts by name", () =>
    expect(parsePnpmLicenses(sample, plainManifest)).toEqual([
      { name: "expo", version: "57.0.1", license: "MIT" },
      { name: "tslib", version: "2.6.0", license: "0BSD" },
      { name: "tslib", version: "2.8.1", license: "0BSD" },
      { name: "zod", version: "4.1.0", license: "MIT" },
    ]));

  it("leaves out builds for one OS, CPU or libc, so the list is the same on every machine", () => {
    const withBuilds = JSON.stringify({
      MIT: [
        { name: "noxcturnal", versions: ["0.1.1"], paths: ["/nm/noxcturnal"], license: "MIT" },
        { name: "nox-darwin-arm64", versions: ["0.1.1"], paths: ["/nm/darwin"], license: "MIT" },
        { name: "nox-linux-x64", versions: ["0.1.1"], paths: ["/nm/linux"], license: "MIT" },
        { name: "nox-musl", versions: ["0.1.1"], paths: ["/nm/musl"], license: "MIT" },
      ],
    });
    const manifests: Record<string, object> = {
      "/nm/noxcturnal": { optionalDependencies: { "nox-darwin-arm64": "0.1.1" } },
      "/nm/darwin": { os: ["darwin"], cpu: ["arm64"] },
      "/nm/linux": { cpu: ["x64"] },
      "/nm/musl": { libc: ["musl"] },
    };
    expect(parsePnpmLicenses(withBuilds, (dir) => manifests[dir] ?? {})).toEqual([
      { name: "noxcturnal", version: "0.1.1", license: "MIT" },
    ]);
  });

  it("rejects output it doesn't recognise", () => {
    expect(() => parsePnpmLicenses("[]", plainManifest)).toThrow();
    const noPath = JSON.stringify({
      MIT: [{ name: "x", versions: ["1.0.0"], paths: [], license: "MIT" }],
    });
    expect(() => parsePnpmLicenses(noPath, plainManifest)).toThrow(/install path for x/);
  });
});

describe("the libraries that come through Gradle", () => {
  const read = (path: string) => readFileSync(new URL(`../../${path}`, import.meta.url), "utf-8");

  it("are the ones the platform module ships, at the exact version it names", () => {
    const shipped = read("modules/platform/android/build.gradle")
      .split("\n")
      .filter((line) => /^\s*(implementation|api|runtimeOnly)\b/.test(line))
      .filter((line) => !line.includes("project("))
      .map((line) => line.match(/['"]([^'"]+)['"]/)?.[1]);
    expect(shipped).toEqual(GRADLE_DEPENDENCIES.map((d) => `${d.name}:${d.version}`));
    for (const { version } of GRADLE_DEPENDENCIES) expect(version).toMatch(/^\d+(\.\d+)+$/);
  });

  it("leave out CameraX's video part, whose own libraries no row names", () => {
    expect(read("modules/platform/android/build.gradle")).toMatch(
      /\n {2}implementation\('androidx\.camera:camera-view:[\d.]+'\) \{ exclude group: 'androidx\.camera', module: 'camera-video' \}\n/,
    );
  });

  it("are listed among the packages, in order", () => {
    const listed = withGradleDependencies(parsePnpmLicenses(sample, plainManifest));
    expect(listed.map((d) => d.name)).toEqual([
      "androidx.camera:camera-camera2",
      "androidx.camera:camera-core",
      "androidx.camera:camera-lifecycle",
      "androidx.camera:camera-view",
      "com.google.zxing:core",
      "expo",
      "tslib",
      "tslib",
      "zod",
    ]);
  });

  it("ship ZXing's licence text and the notice of the part it took from Barcode4J", () => {
    const text = read("licenses/zxing-LICENSE.txt");
    expect(text).toContain("Apache License");
    expect(text).toContain("END OF TERMS AND CONDITIONS");
    expect(text).toContain("NOTICES FOR BARCODE4J");
    expect(read("app/about.tsx")).toContain("<LicenseBlock text={licenses.zxing} />");
  });

  it("ship the BSD notice of libyuv, which is compiled into camera-core", () => {
    const text = read("licenses/libyuv-LICENSE.txt");
    expect(text).toContain("The LibYuv Project Authors");
    expect(text).toContain("Redistributions in binary form must reproduce");
    expect(read("app/about.tsx")).toContain("<LicenseBlock text={licenses.libyuv} />");
    const core = GRADLE_DEPENDENCIES.find((d) => d.name === "androidx.camera:camera-core");
    expect(core?.license).toBe("Apache-2.0 AND BSD-3-Clause");
  });

  it("are named in About by the approved text", () => {
    const about = read("app/about.tsx").replace(/\s+/g, " ");
    expect(about).toContain(
      '<Section title="CameraX and ZXing"> <Text style={styles.body}>The pairing QR is read with CameraX and ZXing.</Text>',
    );
  });
});
