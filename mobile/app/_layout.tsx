import { Stack, useRouter } from "expo-router";
import { ShareIntentProvider } from "expo-share-intent";
import { useEffect } from "react";
import { COPY } from "../src/copy.js";
import { holdLinkRouter } from "../src/linkRouter.js";
import { logCrash } from "../src/platform/crashLog.js";
import { ShareIntentBridge } from "../src/ShareIntentBridge.js";

// Capture unhandled JS errors to crash.log so they're readable via Xcode/ADB.
if (typeof ErrorUtils !== "undefined") {
  ErrorUtils.setGlobalHandler((error) => {
    void logCrash(error);
  });
}

export default function RootLayout() {
  const router = useRouter();
  useEffect(() => holdLinkRouter(router), [router]);

  return (
    <ShareIntentProvider>
      {/* No option here may bring an open screen to the top: react-native-screens 4.30.0 loses the header and the way
          back of a screen that changes its place. */}
      <Stack>
        <Stack.Screen name="index" options={{ headerShown: false }} />
        <Stack.Screen name="about" options={{ presentation: "modal", title: "About" }} />
        <Stack.Screen name="pair" options={{ presentation: "modal", title: COPY.pairTitle }} />
      </Stack>
      <ShareIntentBridge />
    </ShareIntentProvider>
  );
}
