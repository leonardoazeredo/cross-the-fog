import { Stack } from "expo-router";
import { ShareIntentProvider } from "expo-share-intent";
import { COPY } from "../src/copy.js";
import { logCrash } from "../src/platform/crashLog.js";
import { ShareIntentBridge } from "../src/ShareIntentBridge.js";

// Capture unhandled JS errors to crash.log so they're readable via Xcode/ADB.
if (typeof ErrorUtils !== "undefined") {
  ErrorUtils.setGlobalHandler((error) => {
    void logCrash(error);
  });
}

export default function RootLayout() {
  return (
    <ShareIntentProvider>
      {/* Each screen can be open only once: opened again, it comes to the front as it is. Otherwise a link to the map
          opens a second map over another screen, and a second quick tap a second camera over the first. */}
      <Stack>
        <Stack.Screen name="index" dangerouslySingular options={{ headerShown: false }} />
        <Stack.Screen
          name="about"
          dangerouslySingular
          options={{ presentation: "modal", title: "About" }}
        />
        <Stack.Screen
          name="pair"
          dangerouslySingular
          options={{ presentation: "modal", title: COPY.pairTitle }}
        />
      </Stack>
      <ShareIntentBridge />
    </ShareIntentProvider>
  );
}
