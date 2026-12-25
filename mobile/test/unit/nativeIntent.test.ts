import { beforeEach, describe, expect, it, vi } from "vitest";
import { subscribeIncoming } from "../../src/import/incomingQueue.js";
import { holdLinkRouter } from "../../src/linkRouter.js";

const queued: Array<{ uri: string; name: string }> = [];
subscribeIncoming((file) => queued.push(file));

beforeEach(() => {
  queued.length = 0;
});

const { redirectSystemPath } = await import("../../app/+native-intent.js");

describe("redirectSystemPath", () => {
  it("queues a file opened from another app and goes home", () => {
    expect(redirectSystemPath({ path: "file:///x/Documents/Inbox/fog.zip", initial: true })).toBe(
      "/",
    );
    expect(queued).toEqual([{ uri: "file:///x/Documents/Inbox/fog.zip", name: "fog.zip" }]);
  });

  /** The router of one root, as `useRouter` hands it out there. */
  function root() {
    const calls: string[] = [];
    return {
      calls,
      dismissTo: (href: unknown) => void calls.push(`dismissTo ${href}`),
      navigate: (href: unknown) => void calls.push(`navigate ${href}`),
    };
  }
  const link = (path: string) => redirectSystemPath({ path, initial: false });

  it.each([
    "crossfog:1:made-up-watch:made-up-code:tcp:192.0.2.1:4000",
    "crossfog:27:made-up-watch",
    `crossfog:1:made-up-watch:made-up-code:file:///x/fog.zip`,
  ])("neither passes a scanned pairing code on nor logs or queues it", (path) => {
    const { calls, ...router } = root();
    const end = holdLinkRouter(router);
    const logs = Object.keys(console).flatMap((name) => {
      const method = name as "log";
      return typeof console[method] === "function"
        ? [vi.spyOn(console, method).mockImplementation(() => {})]
        : [];
    });
    expect(redirectSystemPath({ path, initial: true }) === "/").toBe(true);
    expect(link(path) === null).toBe(true);
    expect(calls).toEqual([]);
    expect(logs.some((log) => log.mock.calls.length > 0)).toBe(false);
    expect(queued.length).toBe(0);
    vi.restoreAllMocks();
    end();
  });

  it("opens a screen whose link has the form of a pairing code further on", () => {
    const { calls, ...router } = root();
    const end = holdLinkRouter(router);
    link("crossfog://about?from=crossfog:1:made-up-watch:made-up-code");
    expect(calls).toEqual(["dismissTo /", "navigate /about"]);
    end();
  });

  // Android rebuilds the activity for a new font size: the new root mounts before the old one ends.
  it("goes through the root that is mounted, also when the one before ends after it mounted", () => {
    const [before, after] = [root(), root()];
    const endBefore = holdLinkRouter(before);
    const endAfter = holdLinkRouter(after);
    endBefore();
    expect(link("crossfog://about")).toBeNull();
    expect(link("crossfog:///")).toBeNull();
    expect(after.calls).toEqual(["dismissTo /", "navigate /about", "dismissTo /"]);
    expect(before.calls).toEqual([]);
    endAfter();
    expect(link("crossfog:///")).toBeNull();
    expect(after.calls).toHaveLength(3);
  });

  it("opens nothing in a running app when the router throws, and logs the error's class alone", () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    const end = holdLinkRouter({
      ...root(),
      dismissTo() {
        throw new TypeError("made up");
      },
    });
    expect(link("crossfog://about")).toBeNull();
    expect(warn.mock.calls).toEqual([["crossfog: link not opened", "TypeError"]]);
    warn.mockRestore();
    end();
  });

  it("queues a file in a running app and closes what lies over the map", () => {
    const { calls, ...router } = root();
    const end = holdLinkRouter(router);
    expect(link("file:///x/fog.zip")).toBeNull();
    expect(calls).toEqual(["dismissTo /"]);
    expect(queued).toEqual([{ uri: "file:///x/fog.zip", name: "fog.zip" }]);
    end();
  });

  it("opens the map when taking in the file that launches the app throws", () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    const end = subscribeIncoming(() => {
      throw new Error("made up");
    });
    expect(redirectSystemPath({ path: "file:///x/fog.zip", initial: true })).toBe("/");
    warn.mockRestore();
    end();
  });
});
