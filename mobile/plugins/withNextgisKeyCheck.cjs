const { withAppBuildGradle } = require("expo/config-plugins");

// A release build with no NEXTGIS_OVERPASS_KEY would ship an app that asks overpass-api.de alone (the 39-68 s
// queue), and nothing would say so. A release bundle task stops the build instead; a debug build never reaches it,
// and CROSSFOG_E2E=1 (the emulator's release-built test app) does not need the key. An e2e build carries the dev
// tools and the stand-in's relaxed CSP, so the same check also refuses CROSSFOG_E2E=1 when the release build type is
// signed with anything but the debug key (the template's default; EAS and a local keystore replace it). Each message
// names its variable and never a value.
// The checks live in a task of their own that is never up to date: neither the key nor the signing config is an input
// of the bundle task, so a doFirst on it would be skipped when a build with the key is followed by one without.
const MARKER = "// crossfog: a release build needs the NextGIS key";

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

// prebuild runs on an existing android/ too, so the block goes in once
function applyNextgisKeyCheck(contents) {
  return contents.includes(MARKER) ? contents : contents + BLOCK;
}

module.exports = (config) =>
  withAppBuildGradle(config, (c) => {
    c.modResults.contents = applyNextgisKeyCheck(c.modResults.contents);
    return c;
  });
module.exports.applyNextgisKeyCheck = applyNextgisKeyCheck;
module.exports.MARKER = MARKER;
