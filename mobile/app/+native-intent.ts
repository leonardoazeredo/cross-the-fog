import { getShareExtensionKey } from "expo-share-intent";
import { fileFromSystemPath } from "../src/import/incoming.js";
import { enqueueIncoming } from "../src/import/incomingQueue.js";

// The pairing QR begins with the app's own scheme, so another scanner's "Open" sends the whole code here.
const PAIRING_CODE = /^crossfog:[0-9]+:/;

export function redirectSystemPath(args: { path: string; initial: boolean }): string {
  try {
    if (PAIRING_CODE.test(args.path)) return "/";
    if (args.path.includes(`dataUrl=${getShareExtensionKey()}`)) return "/";
    const file = fileFromSystemPath(args.path);
    if (file) {
      enqueueIncoming(file);
      return "/";
    }
    return args.path;
  } catch {
    return "/";
  }
}
