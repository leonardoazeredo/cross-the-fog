import { AppState, BackHandler, Linking, PermissionsAndroid } from "react-native";
import { createNativeWatchLink } from "../link/watchLink.js";
import { pairing } from "./nativePairing.js";
import { openPairScreen, type PairView } from "./pairScreen.js";

const link = createNativeWatchLink();
const { CAMERA } = PermissionsAndroid.PERMISSIONS;

/** The route's own navigation. */
interface Ways {
  navigation: { canGoBack(): boolean; goBack(): void };
  router: { replace(href: "/"): void };
}

/** Opens the pair screen on this phone and returns what leaves it: the body of the route's focus effect. */
export function openNativePairScreen(
  ways: () => Ways,
  onView: (view: PairView) => void,
): () => void {
  // A link can open the screen with nothing beneath it, and back would then end the app.
  function close(): void {
    const { navigation, router } = ways();
    if (navigation.canGoBack()) navigation.goBack();
    else router.replace("/");
  }

  const screen = openPairScreen(
    {
      pairing,
      checkCamera: () => PermissionsAndroid.check(CAMERA),
      requestCamera: () => PermissionsAndroid.request(CAMERA),
      isPaired: async () => (await link.status()).paired,
      openSettings: () => Linking.openSettings(),
      close,
    },
    onView,
  );
  const app = AppState.addEventListener("change", (state) => {
    if (state === "active") screen.returned();
  });
  const back = BackHandler.addEventListener("hardwareBackPress", () => {
    close();
    return true;
  });
  return () => {
    app.remove();
    back.remove();
    screen.leave();
  };
}
