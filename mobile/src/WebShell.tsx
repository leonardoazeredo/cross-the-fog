import Constants from "expo-constants";
import { Directory, Paths } from "expo-file-system";
import * as Linking from "expo-linking";
import { useFocusEffect, useRouter } from "expo-router";
import { useCallback, useEffect, useRef, useState } from "react";
import { Alert, BackHandler, Platform, StyleSheet, Text, ToastAndroid, View } from "react-native";
import { SafeAreaView } from "react-native-safe-area-context";
import WebView from "react-native-webview";
import { WEB_HTML } from "../../generated/web.js";
import { createBackupFlow } from "./backup/backup.js";
import { createRestoreFlow } from "./backup/restore.js";
import { createSettingsChannel } from "./backup/settings.js";
import { createLinkHandlers } from "./bridge/linkHandlers.js";
import { pageConfigScript, standInScript } from "./bridge/pageConfig.js";
import { type NativeToWeb, ORIGIN } from "./bridge/protocol.js";
import { createSend, scheduleTask } from "./bridge/send.js";
import { createWebMessageHandler } from "./bridge/webMessage.js";
import { type Controller, createController } from "./controller.js";
import { COPY } from "./copy.js";
import { pickE2eFixture } from "./e2e/fixturePicker.js";
import { createBackupFlows } from "./flows/backup.js";
import { type ComposedFlows, createFlows } from "./flows/compose.js";
import { createExportFlow, type ExportFlow } from "./flows/exportFlow.js";
import { openHistoryAtStart } from "./flows/historyAtStart.js";
import { createReleaseFailures } from "./flows/releaseFailures.js";
import { createReloadGuard } from "./fog/reloadGuard.js";
import { createFogStore } from "./fog/store.js";
import { CHUNK_BYTES } from "./fog/transfer.js";
import { subscribeIncoming } from "./import/incomingQueue.js";
import { pickBackupFile } from "./import/pick.js";
import { createNativeWatchLink } from "./link/watchLink.js";
import { createScratch, pickRestoreFile, saveFileAs } from "./platform/backupPlatform.js";
import {
  createDatabase,
  historyGate,
  restoreNoticeDue,
  restoreNoticeRead,
} from "./platform/database.js";
import { createExpoFileStore } from "./platform/expoFileStore.js";
import { createExportFs } from "./platform/exportFiles.js";
import { createOpenBackup } from "./platform/expoSqliteDriver.js";
import { createHistoryStores, withHistoryDb } from "./platform/historyStores.js";
import { clearShareCopies, makeReleaseSource, shareExport } from "./platform/nativeHandlers.js";
import { copyFromUri } from "./platform/platformModule.js";
import { replaceDatabase } from "./platform/replaceDatabase.js";
import { gpxRevision, sha256Hex } from "./platform/sha256.js";
import { alerts as nativeAlerts } from "./ui/nativeAlerts.js";
import { PassphraseDialog, type PassphraseRequest } from "./ui/PassphraseDialog.js";
import type { PassphraseAnswer } from "./ui/passphraseForm.js";

// react-native-webview 14 defaults its props generic to `undefined`, which makes the props type
// `never` for a bare `WebView` type. Drop this alias if that default changes.
type ShellWebView = WebView<object>;

// Page background colour so safe areas match the page.
const PAGE_BG = "#e7e9ee";

const styles = StyleSheet.create({
  busyLayer: { alignItems: "center", justifyContent: "center" },
  busyCard: {
    alignItems: "center",
    paddingHorizontal: 22,
    paddingVertical: 18,
    borderRadius: 14,
    backgroundColor: "rgba(20, 24, 32, 0.82)",
  },
  busyText: { color: "#fff", fontSize: 15 },
});

function notify(text: string): void {
  if (Platform.OS === "android") {
    ToastAndroid.show(text, ToastAndroid.SHORT);
  } else {
    Alert.alert(text);
  }
}

function devAddActivity(flows: ComposedFlows, notify: (text: string) => void): () => Promise<void> {
  const { createDevAddActivity } =
    require("./dev/devActions.js") as typeof import("./dev/devActions.js");
  return createDevAddActivity({ run: flows.handOffNow }, notify);
}

function buildController(
  webViewRef: React.RefObject<ShellWebView | null>,
  setWebKey: (load: number) => void,
  initialLoadDone: React.RefObject<boolean>,
  setBusy: (on: boolean) => void,
  askPassphrase: (mode: PassphraseRequest["mode"]) => Promise<PassphraseAnswer | null>,
  router: ReturnType<typeof useRouter>,
): {
  controller: Controller;
  flows: ComposedFlows;
  exportFlow: ExportFlow;
  send: (msg: NativeToWeb) => void;
  alerts: ReturnType<typeof nativeAlerts.shell>;
} {
  const alerts = nativeAlerts.shell();
  const fogDir = new Directory(Paths.document, "fog");
  const fs = createExpoFileStore(fogDir);
  const store = createFogStore(fs, { sha256Hex, now: Date.now });
  const guard = createReloadGuard(fs);
  const releaseSource = makeReleaseSource({
    cache: Paths.cache.uri,
    inbox: `${Paths.document.uri}Inbox/`,
  });
  // A message sent while the page is not loaded is lost; the page asks again through `ready`.
  const send = createSend({
    post: (raw) => webViewRef.current?.postMessage(raw),
    schedule: scheduleTask,
  });
  const settings = createSettingsChannel({ send, timeoutMs: 5000 });
  const scratch = createScratch();
  scratch.clear();
  const openBackup = createOpenBackup();
  const backupFlows = createBackupFlows({
    // An alert, not a toast: a restore result is read more than once and a toast cuts off past two lines.
    alert: alerts.result,
    backup: createBackupFlow({
      withDb: withHistoryDb,
      openBackup,
      fogStore: store,
      fs,
      scratch,
      settings,
      askPassphrase: () => askPassphrase("backup"),
      confirmUnencrypted: () =>
        alerts.confirm(COPY.unencryptedTitle, COPY.unencryptedWarning, COPY.unencryptedConfirm),
      saveAs: saveFileAs,
      now: Date.now,
    }),
    restore: createRestoreFlow({
      pickFile: pickRestoreFile,
      copyFromUri,
      scratch,
      openBackup,
      replaceDatabase,
      fogStore: store,
      confirm: () =>
        alerts.confirm(
          COPY.restoreConfirmTitle,
          COPY.restoreConfirmMessage,
          COPY.replaceEverything,
        ),
      askPassphrase: () => askPassphrase("restore"),
      settings,
    }),
    notify,
  });
  // A crash mid-export leaves plaintext tiles in the cache; the next start removes them.
  const exportFlow = createExportFlow({
    fs: createExportFs(),
    saveAs: saveFileAs,
    notify,
    status: (exportId, state) => send({ v: 1, type: "exportStatus", exportId, state }),
    now: Date.now,
  });
  void exportFlow.clear();
  clearShareCopies();
  const flows = createFlows({
    revisionOf: gpxRevision,
    link: createNativeWatchLink(),
    ...createHistoryStores(),
    send,
    // Its own folder: the fog folder's listing is read as the saved fog's files.
    releaseFailures: createReleaseFailures(
      createExpoFileStore(new Directory(Paths.document, "hand-off")),
    ),
    backup: backupFlows,
    exportFlow,
    settings,
    now: Date.now,
  });
  const controller = createController({
    store,
    guard,
    fs,
    send,
    remount(load) {
      initialLoadDone.current = false;
      setWebKey(load);
    },
    pickFile: Constants.expoConfig?.extra?.e2e === true ? pickE2eFixture : pickBackupFile,
    confirmReplace: (name) => alerts.confirm(COPY.replaceTitle(name), undefined, COPY.replace),
    confirmClear: () => alerts.confirm(COPY.clearTitle, COPY.clearMessage, COPY.clear),
    notify,
    shareExport,
    openExternal: async (url) => {
      await Linking.openURL(url);
    },
    openAbout() {
      router.navigate("/about");
    },
    openPairing() {
      router.navigate("/pair");
    },
    exitApp: BackHandler.exitApp,
    releaseSource,
    setBusy,
    now: Date.now,
    chunkBytes: CHUNK_BYTES,
    flows,
    ...(__DEV__ ? { devAddActivity: devAddActivity(flows, notify) } : {}),
  });
  return { controller, flows, exportFlow, send, alerts };
}

export function WebShell(): React.JSX.Element {
  const [webKey, setWebKey] = useState(0);
  const [busy, setBusy] = useState(false);
  const [passphraseRequest, setPassphraseRequest] = useState<PassphraseRequest | null>(null);
  const webViewRef = useRef<ShellWebView | null>(null);
  const initialLoadDone = useRef(false);
  // Not expo-router's shared `router`: when Android rebuilds the activity, the old root's end takes it from the new one.
  const router = useRouter();

  // Build the controller and flows once; never rebuild them across re-renders.
  const builtRef = useRef<ReturnType<typeof buildController> | null>(null);
  if (builtRef.current === null) {
    builtRef.current = buildController(
      webViewRef,
      setWebKey,
      initialLoadDone,
      setBusy,
      (mode) =>
        new Promise((resolve) => {
          setPassphraseRequest({
            mode,
            resolve(answer) {
              setPassphraseRequest(null);
              resolve(answer);
            },
          });
        }),
      router,
    );
  }
  const { controller, flows, exportFlow, send, alerts } = builtRef.current;

  // Not useFocusEffect: its cleanup also runs when About opens.
  useEffect(() => () => alerts.end(), [alerts]);

  useEffect(() => {
    void controller.start();
  }, [controller]);

  // Hand-off runs at start and on every staged activity. It waits for the database to open; if the database is unavailable, offers stay staged until the next run.
  useEffect(() => flows.start(), [flows]);

  // Opens the database (shared with the hand-off) so the migration runs at startup and a lost key is surfaced; the open never creates an empty history over a lost key.
  useEffect(() => {
    void openHistoryAtStart({
      // Behind the gate, since an open settles what a restore left and would do that to one that is running.
      open: () => historyGate.shared(() => createDatabase()),
      result: alerts.result,
      notice: alerts.notice,
      noticeRead: restoreNoticeRead,
      noticeDue: restoreNoticeDue,
    });
  }, [alerts]);

  useFocusEffect(
    useCallback(() => {
      const sub = BackHandler.addEventListener("hardwareBackPress", () => {
        controller.onBackPressed();
        return true;
      });
      return () => sub.remove();
    }, [controller]),
  );

  // Subscribe to incoming files from share-to-app and Open-with.
  useEffect(() => {
    return subscribeIncoming((file) => void controller.onIncoming(file));
  }, [controller]);

  const onWebMessage = createWebMessageHandler({
    send,
    abandonExport: (id) => exportFlow.abandon(id),
    // The key of this render: a WebView that was replaced keeps its own, so what it posted last is not taken for the new page's.
    onMessage: (msg) => controller.onWebMessage(msg, webKey),
  });

  const linkHandlers = createLinkHandlers({
    initialLoadDone: () => initialLoadDone.current,
    open: (u: string) => Linking.openURL(u),
    notify,
  });

  const userAgent = `CrossTheFog/${Constants.expoConfig?.version ?? "0"} (+https://madera.codes)`;
  const standIn = standInScript(Constants.expoConfig?.extra?.e2eStandIn);
  const pageConfig = [pageConfigScript(Constants.expoConfig?.extra?.nextgisOverpassKey), standIn]
    .filter((s) => s !== undefined)
    .join("");

  return (
    <SafeAreaView style={{ flex: 1, backgroundColor: PAGE_BG }}>
      <WebView
        key={webKey}
        ref={webViewRef}
        source={{ html: WEB_HTML, baseUrl: ORIGIN }}
        {...(pageConfig ? { injectedJavaScriptBeforeContentLoaded: pageConfig } : {})}
        // The stand-in is plain http, which a page served from an https origin may not fetch otherwise.
        {...(standIn ? { mixedContentMode: "always" as const } : {})}
        originWhitelist={["*"]}
        applicationNameForUserAgent={userAgent}
        domStorageEnabled
        allowFileAccess={false}
        allowsBackForwardNavigationGestures={false}
        webviewDebuggingEnabled={__DEV__}
        onLoadEnd={() => {
          initialLoadDone.current = true;
        }}
        onShouldStartLoadWithRequest={linkHandlers.onShouldStartLoad}
        onOpenWindow={linkHandlers.onOpenWindow}
        onMessage={(event) => onWebMessage(event.nativeEvent)}
        onContentProcessDidTerminate={() => {
          void controller.onProcessGone(webKey);
        }}
        onRenderProcessGone={() => {
          void controller.onProcessGone(webKey);
        }}
        style={{ flex: 1, backgroundColor: PAGE_BG }}
      />
      <PassphraseDialog request={passphraseRequest} />
      {busy ? (
        <View style={[StyleSheet.absoluteFill, styles.busyLayer]} pointerEvents="none">
          <View style={styles.busyCard}>
            <Text style={styles.busyText}>{COPY.importing}</Text>
          </View>
        </View>
      ) : null}
    </SafeAreaView>
  );
}
