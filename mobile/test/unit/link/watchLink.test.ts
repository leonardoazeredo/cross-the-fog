import { beforeEach, describe, expect, it, vi } from "vitest";
import { PairError } from "../../../src/link/types";
import { route } from "../history/fixtures";

const native = {
  linkStatus: vi.fn(),
  pairWatch: vi.fn(),
  cancelPairWatch: vi.fn(),
  unpairWatch: vi.fn(),
  pendingActivities: vi.fn(),
  unreadableActivities: vi.fn(),
  discardUnreadableRoutes: vi.fn(),
  readActivity: vi.fn(),
  releaseActivity: vi.fn(),
  queueRoute: vi.fn(),
  onLinkEvent: vi.fn(),
};
vi.mock("../../../src/platform/platformModule", () => native);

const { createNativeWatchLink, routeName } = await import("../../../src/link/watchLink");

const id = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0001";
const routeId = "0b6b7a6e-4a53-4d6e-9a53-1f3f1d3a0002";

beforeEach(() => {
  for (const fn of Object.values(native)) fn.mockReset();
});

describe("native watch link", () => {
  it("returns a valid status and rejects a malformed one", async () => {
    native.linkStatus.mockResolvedValue({ paired: false, reachable: false });
    await expect(createNativeWatchLink().status()).resolves.toEqual({
      paired: false,
      reachable: false,
    });
    native.linkStatus.mockResolvedValue({ paired: "no" });
    await expect(createNativeWatchLink().status()).rejects.toThrow();
  });

  it("lists pending activities and rejects an entry that is not an offer summary", async () => {
    const summary = { activityId: id, routeId, encoderVersion: "1" };
    native.pendingActivities.mockResolvedValue([summary]);
    await expect(createNativeWatchLink().pendingActivities()).resolves.toEqual([summary]);
    native.pendingActivities.mockResolvedValue("nope");
    await expect(createNativeWatchLink().pendingActivities()).rejects.toThrow();
  });

  it("skips one malformed pending entry and still lists the others, warning without its content", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    const good = { activityId: id, encoderVersion: "1" };
    native.pendingActivities.mockResolvedValue([{ ...good, activityId: "../secret" }, good]);
    await expect(createNativeWatchLink().pendingActivities()).resolves.toEqual([good]);
    expect(JSON.stringify(warn.mock.calls)).not.toContain("secret");
    warn.mockRestore();
  });

  it("counts a malformed pending entry as unreadable, until a listing without one", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    const good = { activityId: id, encoderVersion: "1" };
    const link = createNativeWatchLink();
    native.unreadableActivities.mockResolvedValue(2);
    native.pendingActivities.mockResolvedValue([
      { ...good, activityId: "../secret" },
      good,
      { nope: 1 },
    ]);
    await link.pendingActivities();
    await expect(link.unreadableActivities()).resolves.toBe(4);
    native.pendingActivities.mockResolvedValue([good]);
    await link.pendingActivities();
    await expect(link.unreadableActivities()).resolves.toBe(2);
    warn.mockRestore();
  });

  it("returns the count of unreadable staged items and rejects anything but a whole number", async () => {
    native.unreadableActivities.mockResolvedValue(2);
    await expect(createNativeWatchLink().unreadableActivities()).resolves.toBe(2);
    for (const bad of [-1, 1.5, "2"]) {
      native.unreadableActivities.mockResolvedValue(bad);
      await expect(createNativeWatchLink().unreadableActivities()).rejects.toThrow();
    }
  });

  it("returns how many unreadable routes the native side removed and rejects anything but a whole number", async () => {
    native.discardUnreadableRoutes.mockResolvedValue(2);
    await expect(createNativeWatchLink().discardUnreadableRoutes()).resolves.toBe(2);
    native.discardUnreadableRoutes.mockResolvedValue(0);
    await expect(createNativeWatchLink().discardUnreadableRoutes()).resolves.toBe(0);
    for (const bad of [-1, 1.5, "2", null]) {
      native.discardUnreadableRoutes.mockResolvedValue(bad);
      await expect(createNativeWatchLink().discardUnreadableRoutes()).rejects.toThrow();
    }
  });

  it("reads an activity by parsing the offer JSON the native side returns", async () => {
    const offer = { activityId: id, encoderVersion: "1", gpx: "<gpx/>" };
    native.readActivity.mockResolvedValue(JSON.stringify(offer));
    await expect(createNativeWatchLink().readActivity(id)).resolves.toEqual(offer);
    expect(native.readActivity).toHaveBeenCalledWith(id);
  });

  // An older build staged offers with a travel mode; they are still on phones and must hand off.
  it("lists and reads an activity staged with a travel mode, without it", async () => {
    const offer = { activityId: id, encoderVersion: "1", gpx: "<gpx/>" };
    native.pendingActivities.mockResolvedValue([
      { activityId: id, travelMode: "walk", encoderVersion: "1" },
    ]);
    await expect(createNativeWatchLink().pendingActivities()).resolves.toEqual([
      { activityId: id, encoderVersion: "1" },
    ]);
    native.readActivity.mockResolvedValue(JSON.stringify({ ...offer, travelMode: "walk" }));
    await expect(createNativeWatchLink().readActivity(id)).resolves.toEqual(offer);
  });

  it("rejects an offer without a file, and text that is not JSON", async () => {
    native.readActivity.mockResolvedValue(JSON.stringify({ activityId: id, encoderVersion: "1" }));
    await expect(createNativeWatchLink().readActivity(id)).rejects.toThrow();
    native.readActivity.mockResolvedValue('{"gpx":"secret-track');
    const e = await createNativeWatchLink()
      .readActivity(id)
      .catch((x) => x);
    expect(e.message).toBe("watch link returned an unreadable activity");
    expect(e.cause).toBeUndefined();
  });

  it("passes the native failure for an unknown id through", async () => {
    const failure = Object.assign(new Error("none"), { code: "ERR_NOT_FOUND" });
    native.readActivity.mockRejectedValue(failure);
    await expect(createNativeWatchLink().readActivity(id)).rejects.toBe(failure);
  });

  it("releases by id", async () => {
    native.releaseActivity.mockResolvedValue(undefined);
    await createNativeWatchLink().release(id);
    expect(native.releaseActivity).toHaveBeenCalledWith(id);
  });

  it("queues a route as the routeOffer of the link contract", async () => {
    native.queueRoute.mockResolvedValue(undefined);
    const r = route({ createdAt: "2026-03-01T23:30:00Z", gpx: "<gpx>r</gpx>" });
    await createNativeWatchLink().queueRoute(r);
    const offer = JSON.parse(native.queueRoute.mock.calls[0]?.[0]);
    expect(offer).toEqual({
      routeId: r.id,
      name: expect.stringMatching(/^Route \d{4}-\d{2}-\d{2} \d{2}:\d{2}$/),
      createdAt: "2026-03-01T23:30:00Z",
      gpx: "<gpx>r</gpx>",
    });
  });

  it.each([
    ["Asia/Tokyo", "2026-03-01T23:05:00Z", "Route 2026-03-02 08:05"],
    ["America/Los_Angeles", "2026-03-01T03:15:00Z", "Route 2026-02-28 19:15"],
  ])("names a route in local time (%s, %s)", (timeZone, createdAt, name) => {
    expect(routeName(route({ createdAt }), timeZone)).toBe(name);
  });

  describe("pairing", () => {
    const qr = "crossfog:1:secret-looking-text";
    const failure = (code: string) =>
      Object.assign(new Error("native text that is never shown"), { code });

    it("hands the scanned text to the native side and resolves with it", async () => {
      native.pairWatch.mockResolvedValue(undefined);
      await expect(createNativeWatchLink().pair(qr)).resolves.toBeUndefined();
      expect(native.pairWatch).toHaveBeenCalledExactlyOnceWith(qr);
    });

    it.each([
      ["ERR_NO_TRANSPORT", "no-transport", "no transport"],
      ["ERR_INVALID_QR", "invalid-qr", "invalid pairing code"],
      ["ERR_PAIR_BUSY", "busy", "a pairing is running"],
      ["ERR_PAIR_UNREACHABLE", "unreachable", "the watch cannot be reached"],
      ["ERR_PAIR_REFUSED", "refused", "the watch refused the code"],
      ["ERR_PAIR_WRONG_WATCH", "wrong-watch", "not the watch of this code"],
      ["ERR_PAIR_TIMEOUT", "timeout", "the watch did not answer in time"],
      ["ERR_PAIR_CANCELLED", "cancelled", "the pairing was cancelled"],
      ["ERR_PAIR_FAILED", "failed", "pairing failed"],
      ["ERR_STAGING_KEY_UNUSABLE", "failed", "pairing failed"],
      ["ERR_UNEXPECTED", "failed", "pairing failed"],
    ])("gives %s its reason, %s", async (code, reason, message) => {
      native.pairWatch.mockRejectedValue(failure(code));
      const e = await createNativeWatchLink()
        .pair(qr)
        .catch((x: unknown) => x);
      expect(e).toBeInstanceOf(PairError);
      expect((e as PairError).reason).toBe(reason);
      expect((e as Error).message).toBe(message);
    });

    it("words any other failure generically and never repeats the code or the native text", async () => {
      native.pairWatch.mockRejectedValue(new Error(`boom ${qr}`));
      const e = (await createNativeWatchLink()
        .pair(qr)
        .catch((x: unknown) => x)) as Error;
      expect(e).toBeInstanceOf(PairError);
      expect((e as PairError).reason).toBe("failed");
      expect(e.message).toBe("pairing failed");
      expect(JSON.stringify([e.message, e.cause])).not.toContain("secret");
    });

    it("cancels through the native side", async () => {
      native.cancelPairWatch.mockResolvedValue(undefined);
      await createNativeWatchLink().cancelPair();
      expect(native.cancelPairWatch).toHaveBeenCalledOnce();
    });

    it("unpairs through the native side", async () => {
      native.unpairWatch.mockResolvedValue(undefined);
      await createNativeWatchLink().unpair();
      expect(native.unpairWatch).toHaveBeenCalledOnce();
    });
  });

  describe("events", () => {
    function listen(event: "activityStaged" | "linkStatus" | "routeSaved" | "routeSetAside") {
      const remove = vi.fn();
      let deliver: (payload: unknown) => void = () => {};
      native.onLinkEvent.mockImplementation((_name: string, fn: (payload: unknown) => void) => {
        deliver = fn;
        return remove;
      });
      const seen = vi.fn();
      const off = createNativeWatchLink().on(event, seen);
      return { seen, off, remove, deliver: (payload: unknown) => deliver(payload) };
    }

    it.each([
      ["activityStaged", { activityId: id }],
      ["linkStatus", { paired: true, reachable: false }],
      ["routeSaved", { routeId }],
      ["routeSaved", { routeId, revision: "0123456789abcdef".repeat(4) }],
      ["routeSetAside", { routeId }],
      ["routeSetAside", { routeId, revision: "0123456789abcdef".repeat(4) }],
    ] as const)("delivers a valid %s payload", (event, payload) => {
      const l = listen(event);
      l.deliver(payload);
      expect(native.onLinkEvent).toHaveBeenCalledWith(event, expect.any(Function));
      expect(l.seen).toHaveBeenCalledExactlyOnceWith(payload);
    });

    it("drops a malformed payload with a warning that names none of it", () => {
      const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
      const l = listen("activityStaged");
      l.deliver({ activityId: "../secret" });
      expect(l.seen).not.toHaveBeenCalled();
      expect(warn).toHaveBeenCalledOnce();
      expect(JSON.stringify(warn.mock.calls)).not.toContain("secret");
      warn.mockRestore();
    });

    it.each(["abc", "A".repeat(64), "g".repeat(64), 5, null])(
      "drops a routeSaved whose revision is %j",
      (revision) => {
        const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
        const l = listen("routeSaved");
        l.deliver({ routeId, revision });
        expect(l.seen).not.toHaveBeenCalled();
        warn.mockRestore();
      },
    );

    it("returns the native unsubscribe", () => {
      const l = listen("linkStatus");
      l.off();
      expect(l.remove).toHaveBeenCalledOnce();
    });
  });
});
