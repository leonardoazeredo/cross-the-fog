const { withAndroidManifest } = require("expo/config-plugins");

// The e2e build talks to the stand-in server (scripts/standin.ts) over plain http on the emulator's host address,
// which Android refuses unless the app allows cleartext traffic. Only a build made with CROSSFOG_E2E_STANDIN gets
// the attribute, and only beside CROSSFOG_E2E=1; every other prebuild removes it, because android/ is generated
// once and kept, and prebuild applies mods on top of the manifest the last build left (a build that does not prebuild
// leaves the manifest as it was).
function applyStandIn(androidManifest, enabled) {
  const app = androidManifest.manifest.application?.[0];
  if (!app) throw new Error("AndroidManifest.xml has no <application>");
  const { "android:usesCleartextTraffic": _old, ...rest } = app.$ ?? {};
  app.$ = enabled ? { ...rest, "android:usesCleartextTraffic": "true" } : rest;
  return androidManifest;
}

module.exports = (config) => {
  const enabled = Boolean(process.env.CROSSFOG_E2E_STANDIN);
  if (enabled && process.env.CROSSFOG_E2E !== "1") {
    throw new Error("CROSSFOG_E2E_STANDIN is for the e2e build: set CROSSFOG_E2E=1 as well");
  }
  return withAndroidManifest(config, (c) => {
    c.modResults = applyStandIn(c.modResults, enabled);
    return c;
  });
};
module.exports.applyStandIn = applyStandIn;
