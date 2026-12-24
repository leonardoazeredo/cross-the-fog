import type { ConfigContext, ExpoConfig } from "expo/config";
import { standInOrigin } from "./scripts/web/standIn.cjs";
import shareMime from "./src/import/share-mime.json";

export default ({ config }: ConfigContext): ExpoConfig => ({
  ...config,
  name: "Cross the Fog",
  slug: "cross-the-fog",
  version: "0.1.0",
  scheme: "crossfog",
  userInterfaceStyle: "light",
  icon: "./assets/icon.png",
  android: {
    package: "codes.madera.crossfog",
    allowBackup: false,
    permissions: [],
    blockedPermissions: [
      "android.permission.ACCESS_FINE_LOCATION",
      "android.permission.ACCESS_COARSE_LOCATION",
      "android.permission.ACCESS_BACKGROUND_LOCATION",
      "android.permission.READ_EXTERNAL_STORAGE",
      "android.permission.WRITE_EXTERNAL_STORAGE",
      "android.permission.SYSTEM_ALERT_WINDOW",
      "android.permission.VIBRATE",
    ],
    adaptiveIcon: {
      foregroundImage: "./assets/android-icon-foreground.png",
      backgroundImage: "./assets/android-icon-background.png",
      monochromeImage: "./assets/android-icon-monochrome.png",
      backgroundColor: "#E6F4FE",
    },
    // React Navigation needs to handle back presses in JS; predictive back would let Android consume the gesture first.
    predictiveBackGestureEnabled: false,
  },
  ios: {
    bundleIdentifier: "codes.madera.crossfog",
    privacyManifests: {
      NSPrivacyAccessedAPITypes: [
        {
          NSPrivacyAccessedAPIType: "NSPrivacyAccessedAPICategoryFileTimestamp",
          NSPrivacyAccessedAPITypeReasons: ["C617.1"],
        },
        {
          NSPrivacyAccessedAPIType: "NSPrivacyAccessedAPICategorySystemBootTime",
          NSPrivacyAccessedAPITypeReasons: ["35F9.1"],
        },
      ],
    },
    infoPlist: {
      CFBundleDocumentTypes: [
        {
          CFBundleTypeName: "Zip archive",
          CFBundleTypeRole: "Viewer",
          LSHandlerRank: "Alternate",
          LSItemContentTypes: ["public.zip-archive"],
        },
      ],
      LSSupportsOpeningDocumentsInPlace: false,
    },
  },
  plugins: [
    "expo-asset",
    "expo-sharing",
    "expo-status-bar",
    ["expo-router", { sitemap: false }],
    ["expo-sqlite", { useSQLCipher: true }],
    "./plugins/withExpoSceneDelegate",
    "./plugins/withNoBackup.cjs",
    "./plugins/withReleaseBundleInputs.cjs",
    "./plugins/withNextgisKeyCheck.cjs",
    "./plugins/withLinkProject.cjs",
    "./plugins/withMinSdk.cjs",
    "./plugins/withE2eStandIn.cjs",
    ["expo-share-intent", { disableIOS: true, androidIntentFilters: shareMime }],
  ],
  extra: {
    // With `sitemap: false` above it leaves the app no screens but its own, so a link to anything else opens nothing.
    // The router reads it, but no doc or option of its plugin names it: `nativeIntentStack.test.ts` fails if it stops.
    router: { notFound: false },
    eas: { projectId: "caaa478d-1167-481c-bbb5-0339a7fbfadb" },
    e2e: process.env.CROSSFOG_E2E === "1",
    // The e2e stand-in's origin, or null; only an e2e build can have one (see scripts/web/standIn.cjs).
    e2eStandIn: standInOrigin(process.env) ?? null,
    // Read at build time (with-secret NEXTGIS_OVERPASS_KEY -- ...) and handed to the page by WebShell;
    // it ships inside the app, so anyone holding the app can read it (README "Privacy").
    nextgisOverpassKey: process.env.NEXTGIS_OVERPASS_KEY || null,
  },
  experiments: { typedRoutes: true },
});
