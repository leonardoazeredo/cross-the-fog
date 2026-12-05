const { withAppBuildGradle } = require("expo/config-plugins");

// A release build with no NEXTGIS_OVERPASS_KEY would ship an app that asks overpass-api.de alone (the 39-68 s
// queue), and nothing would say so. A release bundle task stops the build instead; a debug build never reaches it,
// and CROSSFOG_E2E=1 (the emulator's release-built test app) does not need the key. An e2e build carries the dev
// tools and the stand-in's relaxed CSP, so the same check also refuses CROSSFOG_E2E=1 when the release build type is
// signed with anything but the debug key (the template's default; EAS and a local keystore replace it). Each message
// names its variable and never a value.
// A release that is not an e2e build also fails when its merged manifest allows cleartext traffic: the e2e stand-in
// sets the attribute in the generated manifest, and a local build made after it without a prebuild would ship it.
// The merged manifest (the release variant's, library manifests included) is read, not the source one, because that
// is the file the app is built from. Every release variant's manifest is read by the one task and every release
// package task waits for it: a build type or flavour ending in Release is checked too, at the price of merging the
// manifests of variants that are not being built, which is simpler than a task per variant.
// The manifest check hangs on the package tasks, not on createBundle*ReleaseJsAndAssets like the checks above: the
// manifest merge needs the bundle task's output (deep links), so making the bundle task wait for the merge would be a
// cycle. Packaging (APK and AAB) runs after the merge.
const MARKER = "// crossfog: a release build needs the NextGIS key";
// its own marker: an android/ that already has the block above gets this one too
const MANIFEST_MARKER = "// crossfog: a release build must not allow cleartext traffic";

const BLOCK = `
${MARKER}
def crossfogNextgisKey = providers.environmentVariable("NEXTGIS_OVERPASS_KEY").orElse("")
def crossfogE2eBuild = providers.environmentVariable("CROSSFOG_E2E").orElse("")

tasks.register("crossfogReleaseChecks") {
    outputs.upToDateWhen { false }
    doLast {
        def releaseSigning = android.buildTypes.release.signingConfig
        if (crossfogE2eBuild.get() == "1" && releaseSigning != null && releaseSigning.name != "debug") {
            throw new GradleException("CROSSFOG_E2E=1 is set with the release signing config: an e2e build must not be signed for release")
        }
        if (crossfogE2eBuild.get() != "1" && crossfogNextgisKey.get().isEmpty()) {
            throw new GradleException("NEXTGIS_OVERPASS_KEY is not set: a release build must be made with it")
        }
    }
}

tasks.matching { it.name ==~ /createBundle.*ReleaseJsAndAssets/ }.configureEach {
    dependsOn("crossfogReleaseChecks")
}
`;

const MANIFEST_BLOCK = `
${MANIFEST_MARKER}
tasks.register("crossfogReleaseManifestCheck") {
    outputs.upToDateWhen { false }
    dependsOn { tasks.matching { it.name ==~ /process.*ReleaseMainManifest/ } }
    doLast {
        if (providers.environmentVariable("CROSSFOG_E2E").orElse("").get() == "1") return
        def manifestTasks = tasks.matching { it.name ==~ /process.*ReleaseMainManifest/ }.toList()
        def manifests = manifestTasks.collect { t -> t.outputs.files.files.find { it.name == "AndroidManifest.xml" && it.exists() } }
        if (manifests.isEmpty() || manifests.any { it == null }) {
            throw new GradleException("The merged release manifest was not found: cannot check it for cleartext traffic")
        }
        if (manifests.any { it.text =~ /(?i)android:usesCleartextTraffic\\s*=\\s*"true"/ || it.text.contains("android:networkSecurityConfig") }) {
            throw new GradleException("The merged manifest allows cleartext traffic: a release build must not (run pnpm exec expo prebuild -p android, without CROSSFOG_E2E_STANDIN, and build again)")
        }
    }
}

tasks.matching { it.name ==~ /package[A-Za-z0-9]*Release(Bundle)?/ }.configureEach {
    dependsOn("crossfogReleaseManifestCheck")
}
`;

// prebuild runs on an existing android/ too, so each block goes in once
function applyNextgisKeyCheck(contents) {
  const withKey = contents.includes(MARKER) ? contents : contents + BLOCK;
  return withKey.includes(MANIFEST_MARKER) ? withKey : withKey + MANIFEST_BLOCK;
}

module.exports = (config) =>
  withAppBuildGradle(config, (c) => {
    c.modResults.contents = applyNextgisKeyCheck(c.modResults.contents);
    return c;
  });
module.exports.applyNextgisKeyCheck = applyNextgisKeyCheck;
module.exports.MARKER = MARKER;
module.exports.MANIFEST_MARKER = MANIFEST_MARKER;
