// "existing": the key file and the Keystore key are both present and the key did not fail for good
// (it may still fail on a read), or the file is and the Keystore failed when asked for its key;
// "unreadable": both are present but unwrapping fails for good. With no key file a Keystore that
// fails gives no state: the call rejects with ERR_KEY_UNAVAILABLE.
export type KeyState = "fresh" | "existing" | "lost" | "unreadable";

/** What `keyPresence` reports: it does not unwrap the database key, so it never says `unreadable`. */
export type KeyPresence = Exclude<KeyState, "unreadable">;

export type PlatformNativeEvents = {
  activityStaged(event: { activityId: string }): void;
  linkStatus(event: { paired: boolean; reachable: boolean }): void;
  /** `revision` is the one of the route the watch saved, as the 64 hex characters the wire carries. */
  routeSaved(event: { routeId: string; revision: string }): void;
  /** A route the phone no longer offers to the watch, not deleted: moved out of the queue or, when it cannot be, left in it (a refused route after the third failure, one that failed on the phone at once). */
  routeSetAside(event: { routeId: string; revision?: string }): void;
};
