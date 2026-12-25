import { z } from "zod";
import type { RouteRecord } from "../bridge/protocol.js";

export const linkStatusSchema = z.object({ paired: z.boolean(), reachable: z.boolean() });

const uuid = z.uuid();
const encoderVersion = z.string().min(1).max(64);

/** What the list of staged activities carries; the file stays behind `readActivity`. */
export const pendingActivitySchema = z.object({
  activityId: uuid,
  routeId: uuid.optional(),
  encoderVersion,
});

export const activityOfferSchema = pendingActivitySchema.extend({ gpx: z.string().min(1) });

export type LinkStatus = z.infer<typeof linkStatusSchema>;
export type PendingActivity = z.infer<typeof pendingActivitySchema>;
export type ActivityOffer = z.infer<typeof activityOfferSchema>;

/**
 * Why a pairing failed. After `cancelled`, `timeout` and `failed` the watch may trust this phone all the same;
 * pairing again settles it.
 */
export type PairFailure =
  | "no-transport"
  | "invalid-qr"
  | "busy"
  | "unreachable"
  | "refused"
  | "wrong-watch"
  | "timeout"
  | "cancelled"
  | "failed";

const PAIR_TEXT: Record<PairFailure, string> = {
  "no-transport": "no transport",
  "invalid-qr": "invalid pairing code",
  busy: "a pairing is running",
  unreachable: "the watch cannot be reached",
  refused: "the watch refused the code",
  "wrong-watch": "not the watch of this code",
  timeout: "the watch did not answer in time",
  cancelled: "the pairing was cancelled",
  failed: "pairing failed",
};

/** A failed pairing. The text is fixed and not for the user: neither the scanned code nor the native message is repeated. */
export class PairError extends Error {
  override name = "PairError";
  constructor(readonly reason: PairFailure) {
    super(PAIR_TEXT[reason]);
  }
}

export interface WatchLinkEvents {
  activityStaged: { activityId: string };
  linkStatus: LinkStatus;
  /** `revision` is the one the watch saved; absent from a watch that sends none. */
  routeSaved: { routeId: string; revision?: string | undefined };
  /** The phone no longer offers the route to the watch (it failed every time, or the watch refused it) and keeps its copy; the user sends it again. `revision` is that route's (or the one the watch refused), when known. */
  routeSetAside: { routeId: string; revision?: string | undefined };
}

export interface WatchLink {
  /**
   * Resolves once this phone has stored the watch's key; rejects with a `PairError`, `no-transport` for a code that asks
   * for Bluetooth, which the phone does not speak yet.
   *
   * A page reload does not end it. The new page hears `linkStatus` if the pairing got as far as storing the key: at once
   * when the phone can read what it stored, else once a look of the listener finds it paired. One that fails before that
   * does not announce its end, so do not wait for an event. A
   * `linkStatus` that says not paired can come at its start: this phone's own key was gone, so the old pairing was cleared.
   *
   * An `unpair` in the last moment, while that `linkStatus` goes out, comes too late for the answer: `pair` resolves
   * although the link is unpaired. The last `linkStatus` is right.
   */
  pair(qrPayload: string): Promise<void>;
  /**
   * Ends the pairing that runs, if any: its `pair` rejects with `cancelled`, unless this phone had begun to store the
   * watch's key or the pairing had failed already; then it answers that. Does nothing when none has begun. Resolves
   * before the pairing has ended, so a new `pair` can still reject with `busy` for some seconds; wait for the first
   * `pair` to settle.
   */
  cancelPair(): Promise<void>;
  /**
   * Forgets the paired watch and ends a pairing that runs; a link that is not paired stays so. One that fails rejects, and
   * `linkStatus` then says what is still stored; when the phone cannot read that, none comes until a look of the listener
   * finds it paired, and none when it cannot open the link.
   */
  unpair(): Promise<void>;
  status(): Promise<LinkStatus>;
  /**
   * Persists the route on the phone, across the app closing, until the watch confirms it with `routeSaved`. It goes out
   * when the watch next connects, or at once in a session that is open.
   */
  queueRoute(route: RouteRecord): Promise<void>;
  pendingActivities(): Promise<PendingActivity[]>;
  /**
   * How many staged items cannot be decrypted, parsed or matched to their file name; they are never
   * listed and stay staged. The native count only: `HandOffResult.unreadable` adds the listed walks
   * whose GPX fails `parseGpx` or whose id does not match the staged one.
   */
  unreadableActivities(): Promise<number>;
  /** Rejects for an id that is not staged. */
  readActivity(id: string): Promise<ActivityOffer>;
  /** Only after the activity is committed to the phone's activity store. A well-formed id that is not staged is a no-op; a malformed id rejects. */
  release(id: string): Promise<void>;
  /**
   * Removes the queued routes that do not open (sealed before a lost staging alias, say), parse or match
   * their file name, and those whose file cannot be read or looked up now, even if it might be later. Returns
   * how many it removed: the user sends them again. With an unusable staging entry nothing is known to
   * be lost, so it keeps every route and returns 0. Rejects when the queue cannot be listed.
   */
  discardUnreadableRoutes(): Promise<number>;
  /** Returns the function that removes the listener. */
  on<E extends keyof WatchLinkEvents>(
    event: E,
    fn: (payload: WatchLinkEvents[E]) => void,
  ): () => void;
}
