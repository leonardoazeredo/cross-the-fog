import { useFocusEffect, useNavigation, useRouter } from "expo-router";
import { useCallback, useRef, useState } from "react";
import { Pressable, StyleSheet, Text, View } from "react-native";
import { COPY } from "../src/copy.js";
import { openNativePairScreen } from "../src/flows/nativePairScreen.js";
import { NOTHING_TO_SAY, type PairView } from "../src/flows/pairScreen.js";
import { QrScanView } from "../src/platform/qrScanView";

/** Reads no parameter: any app can open `crossfog://pair`, and a code may come only from the camera. */
export default function PairScreen() {
  const [view, setView] = useState<PairView>(NOTHING_TO_SAY);
  const ways = { navigation: useNavigation(), router: useRouter() };
  // In a ref, since a new object here must not run the focus effect again: that would end the scan or the pairing.
  const latest = useRef(ways);
  latest.current = ways;
  useFocusEffect(useCallback(() => openNativePairScreen(() => latest.current, setView), []));
  const { text, note, button, camera } = view;

  return (
    <View style={styles.screen}>
      <View style={styles.words}>
        {/* Always mounted: TalkBack speaks a change in a live region, not a region that appears. React Native drops a
            view that only holds others, live region or not, unless it is told to keep it. */}
        <View accessibilityLiveRegion="polite" collapsable={false}>
          {text === null ? null : <Text style={styles.text}>{text}</Text>}
          {note === null ? null : <Text style={styles.note}>{note}</Text>}
        </View>
        {button === null ? null : (
          <Pressable onPress={button.press} accessibilityRole="button" style={styles.button}>
            <Text style={styles.label}>{button.label}</Text>
          </Pressable>
        )}
      </View>
      {camera === null ? null : (
        <QrScanView
          // A view that has told its end or was destroyed never scans again, so another scan needs another.
          key={camera.id}
          style={styles.camera}
          accessible
          accessibilityLabel={COPY.pairCameraLabel}
          onScanned={(event) => camera.onScanned(event.nativeEvent.text)}
          onOtherQr={camera.onOtherQr}
          onCameraFailed={camera.onCameraFailed}
        />
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: "#fff" },
  words: { padding: 16, gap: 16 },
  text: { fontSize: 16, lineHeight: 24, color: "#333" },
  note: { fontSize: 14, lineHeight: 20, color: "#333", marginTop: 8 },
  button: {
    alignSelf: "flex-start",
    minHeight: 48,
    justifyContent: "center",
    paddingHorizontal: 20,
    borderRadius: 8,
    backgroundColor: "#1b5fc1",
  },
  label: { fontSize: 16, fontWeight: "600", color: "#fff" },
  camera: { flex: 1 },
});
