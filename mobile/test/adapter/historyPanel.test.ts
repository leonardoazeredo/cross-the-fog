import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { hex } from "../../../app/src/sha256.ts";
import {
  type ActivitySummary,
  encode,
  type TrackUnavailableReason,
  type WebToNative,
} from "../../src/bridge/protocol.js";
import { installPageApi } from "../../web-adapter/pageApi.js";
import { parseWebToNative } from "../support/parseWebToNative.js";
import { loadUpstreamDom } from "./support/upstreamDom.js";

const APP = resolve(dirname(fileURLToPath(import.meta.url)), "../../../app");
const evalApp = (file: string) =>
  (window as unknown as { eval(code: string): void }).eval(readFileSync(`${APP}/${file}`, "utf-8"));

interface Layer {
  options: { pane?: string };
  getLatLngs?: unknown;
}
interface LeafletMap {
  setView(c: [number, number], z: number): void;
  getPane(name: string): HTMLElement | undefined;
  eachLayer(fn: (l: Layer) => void): void;
}
interface Route {
  setFixedRoute(pins: unknown[], coords: number[][], stats: object): number;
  _applyRoute(coords: number[][], stats: object): void;
  clear(): void;
  routeRecord(): { id: string; gpx: string } | null;
  hasRoute(): boolean;
  revision: number;
}
interface Panel {
  setActivities(items: ActivitySummary[]): void;
  setTrack(id: string, points: unknown[], route?: { coords: number[][] }): void;
  trackUnavailable(id: string, reason: TrackUnavailableReason): void;
  setUnreadable(count: number): void;
  setStuck(count: number): void;
  setState(state: "ready" | "keyLost" | "openFailed"): void;
  unpairFailed(): void;
  refresh(): void;
}
interface SendControl {
  update(): void;
  routeStatus(msg: { routeId: string; state: string; revision?: string | undefined }): void;
  linkStatus(msg: { paired: boolean; reachable: boolean; unsentRoutes?: number }): void;
}

const A = "11111111-1111-4111-8111-111111111111";
const B = "22222222-2222-4222-8222-222222222222";
const C = "33333333-3333-4333-8333-333333333333";
const ROUTE = "44444444-4444-4444-8444-444444444444";

function summary(id: string, startedAt: string, over: Partial<ActivitySummary> = {}) {
  return {
    id,
    startedAt,
    endedAt: startedAt,
    stats: { durationS: 3725, distanceM: 4321, steps: 5400 },
    ...over,
  } satisfies ActivitySummary;
}

// Typed so the calls into the page's scripts are checked instead of reaching through any.
interface PageGlobals {
  L: { map(holder: HTMLElement): LeafletMap };
  RouteTool: new (map: LeafletMap, opts: { onChange: () => void }) => Route;
  HistoryPanel: {
    install(opts: {
      doc: Document;
      map: LeafletMap;
      getUnits(): string;
      getRecord(): { id: string; gpx: string } | null;
      hasRoute(): boolean;
      revision(): number;
      phone(): unknown;
      onShown: unknown;
    }): { panel: Panel; send: SendControl; linkStatus: SendControl["linkStatus"] };
  };
}

let sent: WebToNative[];
let panel: Panel;
let send: SendControl;
let linkStatus: SendControl["linkStatus"];
let route: Route;
let map: LeafletMap;
let shown: ReturnType<typeof vi.fn>;

const replyTimeoutMs = () =>
  (window as unknown as { HistoryPanel: { REPLY_TIMEOUT_MS: number } }).HistoryPanel
    .REPLY_TIMEOUT_MS;

const $ = (id: string) => document.getElementById(id) as HTMLElement;
const cards = () => Array.from(document.querySelectorAll<HTMLElement>("#historyList .histCard"));
const click = (el: Element | null) => (el as HTMLElement).click();
const button = (text: string) =>
  Array.from($("historyDetail").querySelectorAll("button")).find((b) =>
    b.textContent?.startsWith(text),
  ) as HTMLButtonElement;
const routePaths = () => {
  let n = 0;
  map.eachLayer((l) => {
    // Leaflet also adds a renderer layer per pane; only lines count
    if (l.options?.pane === "routes" && l.getLatLngs) n++;
  });
  return n;
};

beforeEach(() => {
  loadUpstreamDom(document);
  sent = [];
  shown = vi.fn();
  evalApp("vendor/leaflet.js");
  // The built page sets window.Sha256 from this module through engine.ts; esbuild cannot run in jsdom, so the test sets it directly.
  (window as unknown as { Sha256: { hex: typeof hex } }).Sha256 = { hex };
  evalApp("src/history.js");
  evalApp("src/route.js");
  const w = window as unknown as PageGlobals;
  const holder = document.createElement("div");
  document.body.appendChild(holder);
  map = w.L.map(holder);
  map.setView([51, 13.7], 14);
  route = new w.RouteTool(map, { onChange: () => send.update() });
  installPageApi(window, (msg) => sent.push(msg as WebToNative));
  ({ panel, send, linkStatus } = w.HistoryPanel.install({
    doc: document,
    map,
    getUnits: () => "metric",
    getRecord: () => route.routeRecord(),
    hasRoute: () => route.hasRoute(),
    revision: () => route.revision,
    phone: () => window.crossfog ?? null,
    onShown: shown,
  }));
});

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
});

// Word for word as the owner approved it.
const HINT =
  "Walks and routes move while this app and the watch app are both open, on the same Wi-Fi.";

describe("the pairing row", () => {
  const row = () => {
    const shown = $("pairRow").style.display !== "none";
    return shown ? [$("pairStatus").textContent, $("pairBtn").textContent] : null;
  };
  const load = () => window.dispatchEvent(new Event("load"));

  it("stays away without a phone", () => {
    delete window.crossfog;
    load();
    linkStatus({ paired: false, reachable: false });
    expect(row()).toBeNull();
    click($("pairBtn"));
    expect(sent).toEqual([]);
  });

  it("appears once the page has loaded, and says nothing of the pairing until the phone has", () => {
    expect(row()).toBeNull();
    load();
    expect(row()).toEqual(["", "Pair watch"]);
  });

  it("says whether a watch is paired, and offers the pairing either way", () => {
    linkStatus({ paired: false, reachable: false });
    expect(row()).toEqual(["No watch is paired.", "Pair watch"]);
    linkStatus({ paired: true, reachable: false });
    expect(row()).toEqual(["Your watch is paired.", "Pair again"]);
    linkStatus({ paired: false, reachable: false });
    expect(row()).toEqual(["No watch is paired.", "Pair watch"]);
  });

  it("says under a paired watch when walks and routes move, and nowhere else", () => {
    const hint = () => $("pairHint").textContent;
    linkStatus({ paired: false, reachable: false });
    expect(hint()).toBe("");
    linkStatus({ paired: true, reachable: false });
    expect(hint()).toBe(HINT);
    expect($("pairRow").nextElementSibling).toBe($("pairHint"));
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    expect(hint()).toBe("");
    click(document.querySelector(".histBack"));
    expect(hint()).toBe(HINT);
    delete window.crossfog;
    panel.refresh();
    expect(hint()).toBe("");
  });

  it("leaves the chip beside Send as it was", () => {
    linkStatus({ paired: false, reachable: false });
    expect($("sendStatus").textContent).toBe("Not paired");
    linkStatus({ paired: true, reachable: false, unsentRoutes: 2 });
    expect($("sendStatus").textContent).toBe("2 routes could not be sent. Send them again.");
  });

  it("stays away while an activity is open", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    linkStatus({ paired: true, reachable: false });
    click(cards()[0] ?? null);
    linkStatus({ paired: false, reachable: false });
    expect(row()).toBeNull();
    click(document.querySelector(".histBack"));
    expect(row()).toEqual(["No watch is paired.", "Pair watch"]);
  });

  // main.js runs only as a whole page, so its wiring is pinned in the source.
  it("hears the phone through the page, as the chip does", () => {
    const main = readFileSync(`${APP}/src/main.js`, "utf-8");
    expect(main).toMatch(/\{[^{}]*\blinkStatus \} = HistoryPanel\.install\(/);
    expect(main).toMatch(/window\.CrossfogPage = \{[^}]* linkStatus,/);
  });

  it("sends one message for each tap", () => {
    load();
    for (const paired of [false, true]) linkStatus({ paired, reachable: false });
    for (let taps = 1; taps <= 2; taps++) {
      click($("pairBtn"));
      expect(sent).toEqual(Array(taps).fill({ v: 1, type: "openPairing" }));
    }
  });
});

describe("unpairing", () => {
  const FAILED = "Could not unpair. Try again.";
  const btn = () => $("unpairBtn") as HTMLButtonElement;
  const shown = () => $("pairRow").style.display !== "none" && btn().style.display !== "none";
  const line = () =>
    $("unpairError").style.display === "none" ? "" : $("unpairError").textContent;
  const unpairs = () => sent.filter((m) => m.type === "unpair").length;
  const paired = (is = true) => linkStatus({ paired: is, reachable: false });
  const tapTwice = () => {
    click(btn());
    click(btn());
  };
  beforeEach(() => {
    vi.useFakeTimers();
    window.dispatchEvent(new Event("load"));
  });

  it("has a button beside Pair again, only while a watch is paired", () => {
    expect(shown()).toBe(false);
    paired(false);
    expect(shown()).toBe(false);
    paired();
    expect(shown()).toBe(true);
    expect(btn().textContent).toBe("Unpair");
    expect(btn().parentElement).toBe($("pairBtn").parentElement);
    paired(false);
    expect(shown()).toBe(false);
  });

  it("has none without the phone", () => {
    paired();
    delete window.crossfog;
    panel.refresh();
    expect(shown()).toBe(false);
  });

  it("is away while an activity is open, and unarmed on the way back", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    paired();
    click(btn());
    click(cards()[0] ?? null);
    expect(shown()).toBe(false);
    click(document.querySelector(".histBack"));
    expect(btn().textContent).toBe("Unpair");
    click(btn());
    expect(unpairs()).toBe(0);
  });

  it("sends nothing at one tap, and takes the armed button back after 5 s", () => {
    paired();
    click(btn());
    expect(unpairs()).toBe(0);
    expect(btn().textContent).toBe("Confirm unpair");
    expect(btn().classList.contains("armed")).toBe(true);
    vi.advanceTimersByTime(4999);
    expect(btn().textContent).toBe("Confirm unpair");
    vi.advanceTimersByTime(1);
    expect(btn().textContent).toBe("Unpair");
    expect(btn().classList.contains("armed")).toBe(false);
    click(btn());
    expect(unpairs()).toBe(0);
  });

  it("sends one message at the second tap, and no more until the phone has answered", () => {
    paired();
    tapTwice();
    expect(sent).toEqual([{ v: 1, type: "unpair" }]);
    expect(btn().textContent).toBe("Unpair");
    expect(btn().disabled).toBe(true);
    tapTwice();
    panel.setUnreadable(1);
    paired();
    tapTwice();
    expect(unpairs()).toBe(1);
  });

  it("stays armed when the row is drawn again, and is unarmed by a status of the link", () => {
    paired();
    click(btn());
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    expect(btn().textContent).toBe("Confirm unpair");
    paired();
    expect(btn().textContent).toBe("Unpair");
    click(btn());
    expect(unpairs()).toBe(0);
  });

  it("is unarmed by Pair again", () => {
    paired();
    click(btn());
    click($("pairBtn"));
    expect(btn().textContent).toBe("Unpair");
  });

  it("goes with its row once the phone says not paired, and can be used for the next watch", () => {
    paired();
    tapTwice();
    paired(false);
    expect(shown()).toBe(false);
    vi.advanceTimersByTime(replyTimeoutMs());
    expect(line()).toBe("");
    paired();
    expect(btn().disabled).toBe(false);
    expect(line()).toBe("");
  });

  it("shows a failure's line, with the row still saying what is stored", () => {
    paired();
    tapTwice();
    paired();
    panel.unpairFailed();
    expect(line()).toBe(FAILED);
    expect($("unpairError").parentElement).toBe($("pairRow"));
    expect($("pairStatus").textContent).toBe("Your watch is paired.");
    expect(btn().disabled).toBe(false);
    expect(btn().textContent).toBe("Unpair");
    vi.advanceTimersByTime(replyTimeoutMs());
    expect(line()).toBe(FAILED);
  });

  it("takes the line away at the next first tap, at Pair again, and once nothing is paired", () => {
    paired();
    for (const next of [() => click(btn()), () => click($("pairBtn")), () => paired(false)]) {
      vi.advanceTimersByTime(5000);
      paired();
      panel.unpairFailed();
      expect(line()).toBe(FAILED);
      next();
      expect(line()).toBe("");
    }
  });

  it("says nothing of a failure that comes after the phone has said not paired", () => {
    paired();
    tapTwice();
    paired(false);
    panel.unpairFailed();
    expect(line()).toBe("");
    paired();
    expect(line()).toBe("");
  });

  it("takes an old failure's line away at the second tap", () => {
    paired();
    click(btn());
    panel.unpairFailed();
    expect(line()).toBe(FAILED);
    expect(btn().textContent).toBe("Confirm unpair");
    click(btn());
    expect(unpairs()).toBe(1);
    expect(line()).toBe("");
  });

  it("has forgotten the line once nothing was paired", () => {
    paired();
    panel.unpairFailed();
    paired(false);
    paired();
    expect(line()).toBe("");
  });

  it("keeps the line when the status that says paired comes after the failure", () => {
    paired();
    tapTwice();
    panel.unpairFailed();
    paired();
    expect(line()).toBe(FAILED);
    expect($("pairStatus").textContent).toBe("Your watch is paired.");
  });

  it("is read out: the status politely, the failure at once, and neither again at a redraw", async () => {
    expect($("pairStatus").getAttribute("role")).toBe("status");
    expect($("pairStatus").getAttribute("aria-live")).toBe("polite");
    expect($("unpairError").getAttribute("role")).toBe("alert");
    paired();
    panel.unpairFailed();
    let written = 0;
    const watcher = new MutationObserver((changes) => {
      written += changes.length;
    });
    for (const id of ["pairStatus", "unpairError"]) watcher.observe($(id), { childList: true });
    panel.setUnreadable(1);
    panel.refresh();
    await Promise.resolve();
    watcher.disconnect();
    expect(written).toBe(0);
  });

  it("shows the line when the phone never answers", () => {
    paired();
    tapTwice();
    vi.advanceTimersByTime(replyTimeoutMs() - 1);
    expect(line()).toBe("");
    vi.advanceTimersByTime(1);
    expect(line()).toBe(FAILED);
    expect(btn().disabled).toBe(false);
    tapTwice();
    expect(unpairs()).toBe(2);
  });

  it("shows the line when the message cannot be sent, and logs the class only", () => {
    const log = vi.spyOn(console, "error").mockImplementation(() => {});
    paired();
    (window.crossfog as unknown as { unpair(): void }).unpair = () => {
      throw new TypeError("48.1,11.5");
    };
    tapTwice();
    expect(line()).toBe(FAILED);
    expect(btn().disabled).toBe(false);
    expect(JSON.stringify(log.mock.calls)).toContain("TypeError");
    expect(JSON.stringify(log.mock.calls)).not.toContain("48.1");
  });
});

describe("History tab", () => {
  it("shows the empty note until activities arrive", () => {
    panel.setActivities([]);
    expect($("historyEmpty").style.display).toBe("");
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    expect($("historyEmpty").style.display).toBe("none");
  });

  it("says why the list is empty while the history key is lost, with no button", () => {
    expect($("historyState").style.display).toBe("none");
    panel.setState("keyLost");
    expect($("historyState").style.display).toBe("");
    expect($("historyState").textContent).toContain("key");
    expect($("historyState").querySelector("button")).toBeNull();
    expect($("historyEmpty").style.display).toBe("none");
  });

  it("offers Try again when the history could not be opened, and asks the phone to try", () => {
    panel.setState("openFailed");
    expect($("historyState").textContent).toContain("could not be opened");
    click($("historyState").querySelector("button"));
    expect(sent).toEqual([{ v: 1, type: "retryHistory" }]);
  });

  it("takes the line away and brings the empty note back when the history is ready", () => {
    panel.setState("keyLost");
    panel.setState("ready");
    expect($("historyState").style.display).toBe("none");
    expect($("historyEmpty").style.display).toBe("");
  });

  it("hides the line while a card is open and shows it again on the list", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    panel.setState("openFailed");
    expect($("historyState").style.display).toBe("none");
    click(button("←"));
    expect($("historyState").style.display).toBe("");
  });

  it("says a stored walk's waiting copy could not be cleared, and that nothing is lost", () => {
    expect($("historyStuck").style.display).toBe("none");
    panel.setStuck(1);
    expect($("historyStuck").textContent).toBe(
      "1 walk is saved, but the phone could not clear its waiting copy. Nothing is lost; it tries again each time.",
    );
    expect($("historyStuck").style.display).toBe("");
    panel.setStuck(3);
    expect($("historyStuck").textContent).toContain("3 walks are saved");
    expect($("historyStuck").textContent).toContain("their waiting copy");
    panel.setStuck(0);
    expect($("historyStuck").style.display).toBe("none");
  });

  it("hides the stuck line in a walk's detail and shows it again in the list", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    panel.setStuck(2);
    expect($("historyStuck").style.display).toBe("");
    click(cards()[0] ?? null);
    expect($("historyStuck").style.display).toBe("none");
    click(button("← All activities"));
    expect($("historyStuck").style.display).toBe("");
  });

  it("says how many walks could not be read, above the list", () => {
    expect($("historyUnreadable").style.display).toBe("none");
    panel.setUnreadable(1);
    expect($("historyUnreadable").textContent).toBe("1 walk could not be read.");
    expect($("historyUnreadable").style.display).toBe("");
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    panel.setUnreadable(3);
    expect($("historyUnreadable").textContent).toBe("3 walks could not be read.");
    click(cards()[0] ?? null);
    expect($("historyUnreadable").style.display).toBe("none");
    click(button("← All activities"));
    expect($("historyUnreadable").style.display).toBe("");
    panel.setUnreadable(0);
    expect($("historyUnreadable").style.display).toBe("none");
  });

  it("renders one card per activity, newest first", () => {
    panel.setActivities([
      summary(A, "2026-03-01T10:00:00Z"),
      summary(B, "2026-03-03T10:00:00Z"),
      summary(C, "2026-03-02T10:00:00Z"),
    ]);
    expect(cards().map((c) => c.dataset.id)).toEqual([B, C, A]);
    expect(cards()[0]?.textContent).toContain("4.3 km");
    expect(cards()[0]?.textContent).toContain("1 h 02 min");
    expect(cards()[0]?.textContent).toContain("5400 steps");
  });

  it("orders same-second activities by their fractions", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z"), summary(B, "2026-03-01T10:00:00.5Z")]);
    expect(cards().map((c) => c.dataset.id)).toEqual([B, A]);
  });

  it("leaves out the steps line when the summary has no steps", () => {
    panel.setActivities([
      summary(A, "2026-03-01T10:00:00Z", { stats: { durationS: 600, distanceM: 900 } }),
    ]);
    expect(cards()[0]?.textContent).not.toContain("steps");
  });

  it("heads a card with its start time and no travel mode", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    const head = cards()[0]?.querySelector(".histTop");
    expect(head?.textContent).toMatch(/2026/);
    expect(head?.textContent).not.toMatch(/walk|run|bike/i);
  });

  it("asks for the track when a card is tapped and shows the detail", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    expect(sent).toEqual([{ v: 1, type: "needTrack", activityId: A }]);
    expect($("historyDetail").style.display).toBe("");
    expect($("historyList").style.display).toBe("none");
    expect(button("Show on map").disabled).toBe(true);

    panel.setTrack(A, [
      { t: 0, lat: 51, lon: 13.7 },
      { t: 1, lat: 51.001, lon: 13.701 },
    ]);
    expect(button("Show on map").disabled).toBe(false);
  });

  it("ignores a track for an activity that is not open", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    panel.setTrack(B, [{ t: 0, lat: 51, lon: 13.7 }]);
    expect(button("Show on map").disabled).toBe(true);
  });

  it("draws the track and the followed route in the routes pane, and takes them off again", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z", { routeId: ROUTE })]);
    click(cards()[0] ?? null);
    panel.setTrack(
      A,
      [
        { t: 0, lat: 51, lon: 13.7 },
        { t: 1, lat: 51.001, lon: 13.701 },
      ],
      {
        coords: [
          [13.7, 51],
          [13.702, 51.001],
        ],
      },
    );
    click(button("Show on map"));
    expect(routePaths()).toBe(2);
    click(button("Hide from map"));
    expect(routePaths()).toBe(0);

    click(button("Show on map"));
    click(button("← All"));
    expect(routePaths()).toBe(0);
    expect($("historyList").style.display).toBe("");
  });

  it("tells the page once a track is on the map, so it can drop the sheet", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    panel.setTrack(A, [
      { t: 0, lat: 51, lon: 13.7 },
      { t: 1, lat: 51.001, lon: 13.701 },
    ]);
    expect(shown).not.toHaveBeenCalled();
    click(button("Show on map"));
    expect(shown).toHaveBeenCalledTimes(1);
  });

  it("draws only the track when the activity followed no route", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    panel.setTrack(A, [
      { t: 0, lat: 51, lon: 13.7 },
      { t: 1, lat: 51.001, lon: 13.701 },
    ]);
    click(button("Show on map"));
    expect(routePaths()).toBe(1);
  });

  it("deletes on the second tap only, without a dialog", () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const alert = vi.spyOn(window, "alert").mockReturnValue(undefined);
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    sent.length = 0;

    click(button("Delete"));
    expect(sent).toEqual([]);
    expect(button("Confirm").textContent).toBe("Confirm delete");

    click(button("Confirm"));
    expect(sent).toEqual([{ v: 1, type: "deleteActivity", activityId: A }]);
    expect($("historyList").style.display).toBe("");
    expect(confirm).not.toHaveBeenCalled();
    expect(alert).not.toHaveBeenCalled();
  });

  it("does not delete on the first tap after the card re-renders while armed", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    sent.length = 0;
    click(button("Delete"));
    // the track arriving rebuilds the buttons, which show Delete again
    panel.setTrack(A, [{ t: 0, lat: 51, lon: 13.7 }]);
    expect(button("Delete").textContent).toBe("Delete");
    click(button("Delete"));
    expect(sent).toEqual([]);
    expect(button("Confirm").textContent).toBe("Confirm delete");
  });

  it("disarms the delete after a pause", () => {
    vi.useFakeTimers();
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    sent.length = 0;
    click(button("Delete"));
    vi.advanceTimersByTime(5000);
    expect(button("Delete").textContent).toBe("Delete");
    click(button("Delete"));
    expect(sent).toEqual([]);
  });

  it("says the track is gone when the phone no longer has the activity", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    panel.trackUnavailable(A, "notFound");
    expect($("historyDetail").textContent).toContain("no longer on the phone");
    expect($("historyDetail").textContent).not.toContain("Loading the track");
    expect(button("Show on map").disabled).toBe(true);
  });

  it("says the phone could not read the track", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    panel.trackUnavailable(B, "readFailed");
    expect($("historyDetail").textContent).toContain("Loading the track");
    panel.trackUnavailable(A, "readFailed");
    expect($("historyDetail").textContent).toContain("could not read this track");
  });

  it("stops waiting for a track the phone never sends", () => {
    vi.useFakeTimers();
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    vi.advanceTimersByTime(replyTimeoutMs() - 1);
    expect($("historyDetail").textContent).toContain("Loading the track");
    vi.advanceTimersByTime(1);
    expect($("historyDetail").textContent).toContain("did not send the track");
    expect($("historyDetail").textContent).not.toContain("Loading the track");

    // a track that arrives late still shows
    panel.setTrack(A, [{ t: 0, lat: 51, lon: 13.7 }]);
    expect(button("Show on map").disabled).toBe(false);
    expect($("historyDetail").textContent).not.toContain("did not send the track");
  });

  it("does not time out a track that arrived, nor one for a card since closed", () => {
    vi.useFakeTimers();
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z"), summary(B, "2026-03-02T10:00:00Z")]);
    click(cards()[1] ?? null);
    panel.setTrack(A, [{ t: 0, lat: 51, lon: 13.7 }]);
    vi.advanceTimersByTime(replyTimeoutMs());
    expect($("historyDetail").textContent).not.toContain("did not send the track");

    click(button("← All"));
    click(cards()[0] ?? null);
    vi.advanceTimersByTime(replyTimeoutMs() / 2);
    panel.setTrack(B, [{ t: 0, lat: 51, lon: 13.7 }]);
    vi.advanceTimersByTime(replyTimeoutMs());
    expect($("historyDetail").textContent).not.toContain("did not send the track");
  });

  it("says it is not connected instead of loading forever outside the phone app", () => {
    delete (window as { crossfog?: unknown }).crossfog;
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    expect($("historyDetail").textContent).toContain("This page is not running in the app");
    expect($("historyDetail").textContent).not.toContain("Loading the track");
  });

  it("stops waiting when asking the phone for the track throws", () => {
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    (window.crossfog as { needTrack(id: string): void }).needTrack = () => {
      throw new TypeError("bridge gone");
    };
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    expect(() => click(cards()[0] ?? null)).not.toThrow();
    expect($("historyDetail").textContent).toContain("did not send the track");
    expect($("historyDetail").textContent).not.toContain("Loading the track");
    expect(error.mock.calls.join(" ")).toContain("TypeError");
  });

  it("keeps the card open and says why when Delete cannot reach the phone", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z")]);
    click(cards()[0] ?? null);
    delete (window as { crossfog?: unknown }).crossfog;
    click(button("Delete"));
    click(button("Confirm"));
    expect($("historyDetail").style.display).toBe("");
    expect($("historyDetail").textContent).toContain("nothing was deleted");
    expect(button("Delete").textContent).toBe("Delete");
  });

  it("closes the detail when its activity leaves the list", () => {
    panel.setActivities([summary(A, "2026-03-01T10:00:00Z"), summary(B, "2026-03-02T10:00:00Z")]);
    click(cards()[1] ?? null);
    panel.setActivities([summary(B, "2026-03-02T10:00:00Z")]);
    expect($("historyList").style.display).toBe("");
    expect(cards().map((c) => c.dataset.id)).toEqual([B]);
  });
});

const PINS = () => {
  const L = (window as unknown as { L: { latLng(a: number, b: number): unknown } }).L;
  return [L.latLng(51, 13.7), L.latLng(51, 13.71)];
};
const COORDS = [
  [13.7, 51, 120],
  [13.705, 51.001, 121],
  [13.71, 51, 119],
];
const STATS = { km: 0.7, seconds: 520, ascent: 3, descent: 4 };

describe("Send to watch", () => {
  const sendBtn = () => $("sendWatch") as HTMLButtonElement;
  const chip = () => $("sendStatus").textContent;

  it("is off until a route exists", () => {
    expect(sendBtn().disabled).toBe(true);
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    expect(sendBtn().disabled).toBe(false);
    route.clear();
    send.update();
    expect(sendBtn().disabled).toBe(true);
  });

  it("posts a route record that native accepts, with the id in the GPX keywords", () => {
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());

    expect(sent).toHaveLength(1);
    const msg = sent[0] as Extract<WebToNative, { type: "sendRoute" }>;
    expect(msg.type).toBe("sendRoute");
    expect(msg.route.gpx).toContain(`<keywords>crossfog-route:${msg.route.id}</keywords>`);
    expect(msg.route.id).toBe(route.routeRecord()?.id);
    expect(msg.route).not.toHaveProperty("travelMode");
    expect(parseWebToNative(encode(msg))).toEqual(msg);
  });

  it("says under a route that waits when it moves, and no longer once it is on the watch or edited", () => {
    const hint = () => $("sendHint").textContent;
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    expect(hint()).toBe("");
    click(sendBtn());
    const { route: record } = sent[0] as Extract<WebToNative, { type: "sendRoute" }>;
    const status = (state: string) =>
      send.routeStatus({ routeId: record.id, state, revision: record.revision });
    status("waiting");
    expect(chip()).toBe("Queued for the watch");
    expect(hint()).toBe(HINT);
    expect(sendBtn().parentElement?.nextElementSibling).toBe($("sendHint"));
    status("onWatch");
    expect(hint()).toBe("");
    status("waiting");
    route.clear();
    send.update();
    expect(hint()).toBe("");
  });

  it("sends the SHA-256 of the GPX as the route's revision, as the phone and link/ compute it", () => {
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    const { route: record } = sent[0] as Extract<WebToNative, { type: "sendRoute" }>;
    expect(record.revision).toBe(createHash("sha256").update(record.gpx, "utf8").digest("hex"));
    expect(parseWebToNative(encode(sent[0] as WebToNative))).toEqual(sent[0]);
  });

  // The route id is kept through an edit, so only the revision tells v1's answer from v2's.
  it("does not say 'On the watch' for v2 on a late answer for v1 of the same route id", () => {
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    const v1 = (sent[0] as Extract<WebToNative, { type: "sendRoute" }>).route;
    send.routeStatus({ routeId: v1.id, state: "waiting", revision: v1.revision });
    expect(chip()).toBe("Queued for the watch");

    route._applyRoute([...COORDS, [13.72, 51.002, 118]], STATS);
    send.update();
    expect(chip()).toBe("");
    click(sendBtn());
    const v2 = (sent[1] as Extract<WebToNative, { type: "sendRoute" }>).route;
    expect(v2.id).toBe(v1.id);
    expect(v2.revision).not.toBe(v1.revision);

    send.routeStatus({ routeId: v1.id, state: "onWatch", revision: v1.revision });
    expect(chip()).toBe("");
    send.routeStatus({ routeId: v2.id, state: "waiting", revision: v2.revision });
    send.routeStatus({ routeId: v1.id, state: "onWatch", revision: v1.revision });
    expect(chip()).toBe("Queued for the watch");
    send.routeStatus({ routeId: v2.id, state: "onWatch", revision: v2.revision });
    expect(chip()).toBe("On the watch");
  });

  it("takes a status with no revision for the route id alone, as a build from before revisions sends it", () => {
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    const id = (sent[0] as Extract<WebToNative, { type: "sendRoute" }>).route.id;
    send.routeStatus({ routeId: id, state: "onWatch" });
    expect(chip()).toBe("On the watch");
  });

  it("shows what the phone reports for the route it sent", () => {
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    const id = (sent[0] as Extract<WebToNative, { type: "sendRoute" }>).route.id;
    expect(chip()).toBe("");

    send.routeStatus({ routeId: id, state: "waiting" });
    expect(chip()).toBe("Queued for the watch");
    send.routeStatus({ routeId: id, state: "onWatch" });
    expect(chip()).toBe("On the watch");
    send.routeStatus({ routeId: id, state: "failed" });
    expect(chip()).toBe("Could not send");
  });

  it("ignores a status for another route", () => {
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    send.routeStatus({ routeId: ROUTE, state: "onWatch" });
    expect(chip()).toBe("");
  });

  it("says Not paired when the link is not, and Queued for the watch once a route is sent", () => {
    send.linkStatus({ paired: false, reachable: false });
    expect(chip()).toBe("Not paired");

    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    const id = (sent[0] as Extract<WebToNative, { type: "sendRoute" }>).route.id;
    send.routeStatus({ routeId: id, state: "waiting" });
    expect(chip()).toBe("Queued for the watch");

    send.linkStatus({ paired: true, reachable: false });
    expect(chip()).toBe("Queued for the watch");
  });

  it("says a route could not be sent when the phone dropped some, below a route's own status", () => {
    send.linkStatus({ paired: false, reachable: false, unsentRoutes: 1 });
    expect(chip()).toBe("A route could not be sent. Send it again.");
    send.linkStatus({ paired: false, reachable: false, unsentRoutes: 2 });
    expect(chip()).toBe("3 routes could not be sent. Send them again.");

    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    expect(chip()).toBe("Not paired");
    const id = (sent[0] as Extract<WebToNative, { type: "sendRoute" }>).route.id;
    send.routeStatus({ routeId: id, state: "waiting" });
    expect(chip()).toBe("Queued for the watch");
  });

  it("blanks the status when the route is edited or cleared", () => {
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    const id = (sent[0] as Extract<WebToNative, { type: "sendRoute" }>).route.id;
    send.routeStatus({ routeId: id, state: "onWatch" });

    route._applyRoute([...COORDS, [13.72, 51.001, 118]], { ...STATS, km: 0.9 });
    send.update();
    expect(chip()).toBe("");
    send.routeStatus({ routeId: id, state: "onWatch" });
    expect(chip()).toBe("");

    click(sendBtn());
    send.routeStatus({ routeId: id, state: "waiting" });
    expect(chip()).toBe("Queued for the watch");
    route.clear();
    send.update();
    expect(chip()).toBe("");
  });

  it("keeps the button off and does not throw when the page has no crypto for a route id", () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const real = Object.getOwnPropertyDescriptor(window, "crypto");
    Object.defineProperty(window, "crypto", { value: undefined, configurable: true });
    try {
      expect(() => route.setFixedRoute(PINS(), COORDS, STATS)).not.toThrow();
      expect(() => send.update()).not.toThrow();
      expect(sendBtn().disabled).toBe(true);
    } finally {
      if (real) Object.defineProperty(window, "crypto", real);
    }
  });

  it("does not throw when the record cannot be built at the tap", () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    route.routeRecord = () => {
      throw new Error("boom");
    };
    expect(() => click(sendBtn())).not.toThrow();
    expect(sent.some((m) => m.type === "sendRoute")).toBe(false);
  });

  it("says Could not send when handing the route to the phone throws", () => {
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    (window.crossfog as { sendRoute(r: unknown): void }).sendRoute = () => {
      throw new TypeError("bridge gone");
    };
    expect(() => click(sendBtn())).not.toThrow();
    expect(chip()).toBe("Could not send");
    expect(error.mock.calls.join(" ")).toContain("TypeError");
  });

  it("says Could not send when the phone never answers", () => {
    vi.useFakeTimers();
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    vi.advanceTimersByTime(replyTimeoutMs() - 1);
    expect(chip()).toBe("");
    vi.advanceTimersByTime(1);
    expect(chip()).toBe("Could not send");
  });

  it("keeps Queued for the watch once the phone has answered, however long the watch takes", () => {
    vi.useFakeTimers();
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    const id = (sent[0] as Extract<WebToNative, { type: "sendRoute" }>).route.id;
    send.routeStatus({ routeId: id, state: "waiting" });
    vi.advanceTimersByTime(replyTimeoutMs() * 10);
    expect(chip()).toBe("Queued for the watch");
  });

  it("gives a second send its own wait", () => {
    vi.useFakeTimers();
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    vi.advanceTimersByTime(replyTimeoutMs() - 1000);
    click(sendBtn());
    vi.advanceTimersByTime(2000);
    expect(chip()).toBe("");
    vi.advanceTimersByTime(replyTimeoutMs());
    expect(chip()).toBe("Could not send");
    click(sendBtn());
    expect(chip()).toBe("");
  });

  it("does not time out a route that was edited before the phone answered", () => {
    vi.useFakeTimers();
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    click(sendBtn());
    route._applyRoute([...COORDS, [13.72, 51.001, 118]], { ...STATS, km: 0.9 });
    send.update();
    vi.advanceTimersByTime(replyTimeoutMs());
    expect(chip()).toBe("");
  });

  it("does nothing outside the phone app", () => {
    delete (window as { crossfog?: unknown }).crossfog;
    route.setFixedRoute(PINS(), COORDS, STATS);
    send.update();
    expect(sendBtn().disabled).toBe(true);
  });
});
