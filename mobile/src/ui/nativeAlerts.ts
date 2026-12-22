import { Alert, AppState } from "react-native";
import { createAlertOwner } from "./alertOwner.js";

// One for the whole process: Android can rebuild the screen while the old screen's flows live on.
export const alerts = createAlertOwner({
  show: (title, message, buttons, onDismiss) => Alert.alert(title, message, buttons, { onDismiss }),
  inFront: () => AppState.currentState === "active",
  onFront: (listener) => {
    AppState.addEventListener("change", (state) => {
      if (state === "active") listener();
    });
  },
});
