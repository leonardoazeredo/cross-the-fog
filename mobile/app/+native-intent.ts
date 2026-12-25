import { warnClass } from "../src/flows/warn.js";
import { fileFromSystemPath } from "../src/import/incoming.js";
import { enqueueIncoming } from "../src/import/incomingQueue.js";
import { openFromMap } from "../src/linkRouter.js";

// The pairing QR begins with the app's own scheme, so another scanner's "Open" sends the whole code here.
const PAIRING_CODE = /^crossfog:[0-9]+:/;

// The screens that a link may name. Every other link leads to the map.
const SCREENS = ["/about", "/pair"] as const;

/** The screen that [link] names, in the forms in which the router reads it. */
function screenOf(link: string): (typeof SCREENS)[number] | "/" {
  const path = link.replace(/^crossfog:/, "").replace(/[?#].*$/s, "");
  const parts = path.split("/").filter((part) => part !== "");
  return SCREENS.find((screen) => screen === `/${parts.join("/")}`) ?? "/";
}

/** The path that launches the app. In a running app this leads the app itself and always returns null: a path that the
 *  router opens goes on top of what is open, so a link to the map opens a second map over another screen. */
export function redirectSystemPath(args: { path: string; initial: boolean }): string | null {
  try {
    const file = fileFromSystemPath(args.path);
    if (file) enqueueIncoming(file);
    if (args.initial) return screenOf(args.path);
    if (!PAIRING_CODE.test(args.path)) openFromMap(screenOf(args.path));
    return null;
  } catch (e) {
    warnClass("link", "not opened", e);
    return args.initial ? "/" : null;
  }
}
