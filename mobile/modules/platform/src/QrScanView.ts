import { requireNativeView } from "expo";
import type { ViewProps } from "react-native";

export interface QrScanViewProps extends ViewProps {
  /** The text holds the pairing code: never log or render the event. */
  onScanned(event: { nativeEvent: { text: string } }): void;
  onOtherQr(): void;
  onCameraFailed(): void;
}

export const QrScanView = requireNativeView<QrScanViewProps>("Platform");
