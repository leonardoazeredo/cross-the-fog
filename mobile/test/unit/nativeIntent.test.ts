import { beforeEach, describe, expect, it, vi } from "vitest";
import { subscribeIncoming } from "../../src/import/incomingQueue.js";

vi.mock("expo-share-intent", () => ({ getShareExtensionKey: () => "crossfogShareKey" }));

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

  it("leaves shares to the share-intent provider", () => {
    expect(
      redirectSystemPath({ path: "crossfog://dataUrl=crossfogShareKey", initial: false }),
    ).toBe("/");
    expect(queued).toEqual([]);
  });

  it.each([
    "crossfog:1:made-up-watch:made-up-code:tcp:192.0.2.1:4000",
    "crossfog:27:made-up-watch",
    `crossfog:1:made-up-watch:made-up-code:file:///x/fog.zip`,
  ])("neither passes a scanned pairing code on nor logs or queues it", (path) => {
    const logs = Object.keys(console).flatMap((name) => {
      const method = name as "log";
      return typeof console[method] === "function"
        ? [vi.spyOn(console, method).mockImplementation(() => {})]
        : [];
    });
    expect(redirectSystemPath({ path, initial: true }) === "/").toBe(true);
    expect(redirectSystemPath({ path, initial: false }) === null).toBe(true);
    expect(logs.some((log) => log.mock.calls.length > 0)).toBe(false);
    expect(queued.length).toBe(0);
    vi.restoreAllMocks();
  });

  it.each([
    "/about",
    "crossfog://about",
    "crossfog://pair",
    "/pair",
    "crossfog://about?from=crossfog:1:made-up",
  ])("leaves %s alone", (path) => expect(redirectSystemPath({ path, initial: false })).toBe(path));
});
