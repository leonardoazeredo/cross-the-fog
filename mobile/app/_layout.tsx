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
      <Stack>
        <Stack.Screen name="index" options={{ headerShown: false }} />
        <Stack.Screen name="about" options={{ presentation: "modal", title: "About" }} />
        <Stack.Screen
          name="pair"
          // A second quick tap must not open a second camera over the first.
          dangerouslySingular
          options={{ presentation: "modal", title: COPY.pairTitle }}
        />
      </Stack>
      <ShareIntentBridge />
    </ShareIntentProvider>
  );
}
