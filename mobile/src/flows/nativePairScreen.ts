import { AppState, BackHandler, Linking, PermissionsAndroid } from "react-native";
import { createNativeWatchLink } from "../link/watchLink.js";
import { pairing } from "./nativePairing.js";
import { openPairScreen, type PairView } from "./pairScreen.js";

const link = createNativeWatchLink();
const { CAMERA } = PermissionsAndroid.PERMISSIONS;

/** Opens the pair screen on this phone and returns what leaves it: the body of the route's focus effect. [router] is the
 *  route's own. */
export function openNativePairScreen(
  router: () => { dismissTo(href: "/"): void },
  onView: (view: PairView) => void,
): () => void {
  // To the map without a look at what is open. A link can open this screen with nothing beneath it, and back would then
  // end the app. Until React has shown what the next link opens, `canGoBack` still answers for the screens before it.
  const close = () => router().dismissTo("/");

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
