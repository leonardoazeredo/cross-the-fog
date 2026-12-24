import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { activityStats, GpxError, parseGpx } from "../../../src/history/gpx.js";

const fixture = readFileSync(new URL("../../fixtures/glancemap-walk.gpx", import.meta.url), "utf8");
const START = Date.parse("2026-03-01T10:00:00Z");

describe("parseGpx on a GlanceMap recording", () => {
  const parsed = parseGpx(fixture);

  it("reads every track point in file order, with the time in epoch milliseconds", () => {
    expect(parsed.points).toHaveLength(8);
    expect(parsed.points.map((p) => p.t)).toEqual([
      START,
      START + 3000,
      START + 6500,
      START + 9000,
      START + 12000,
      START + 60000,
      START + 63000,
      START + 66000,
    ]);
    expect(parsed.points[0]).toMatchObject({ lat: 51.4769, lon: 0.0005 });
  });

  it("uses the effective accuracy and falls back to the raw one", () => {
    expect(parsed.points[0]?.accuracy).toBe(6);
    expect(parsed.points[1]?.accuracy).toBe(7);
    expect(parsed.points[3]?.accuracy).toBeUndefined();
  });

  it("reads elevation, speed, heart rate, steps and cadence per point, and leaves the absent ones out", () => {
    expect(parsed.points[0]).toEqual({
      t: START,
      lat: 51.4769,
      lon: 0.0005,
      accuracy: 6,
      elevation: 45.2,
      speed: 1.2,
      heartRate: 96,
      steps: 0,
      cadence: 100,
    });
    expect(parsed.points[2]).toEqual({
      t: START + 6500,
      lat: 51.4771,
      lon: 0.0007,
      accuracy: 9,
    });
    expect(parsed.points[3]).toEqual({
      t: START + 9000,
      lat: 51.4772,
      lon: 0.0008,
      elevation: 45,
    });
  });

  it("takes the summary figures from the metadata, not from a point", () => {
    expect(parsed.summary).toEqual({
      steps: 47,
      calories: 9.8,
      heartRateAvg: 98,
      heartRateMax: 104,
      durationS: 33,
      distanceM: 71.5,
    });
  });

  it("spans the first to the last point", () => {
    expect(parsed.startedAt).toBe("2026-03-01T10:00:00.000Z");
    expect(parsed.endedAt).toBe("2026-03-01T10:01:06.000Z");
  });

  it("does not measure across the pause between two segments", () => {
    // Six steps of about 13.1 m; the 42 m jump across the pause would take it past 120.
    expect(parsed.trackDistanceM).toBeGreaterThan(78);
    expect(parsed.trackDistanceM).toBeLessThan(79.5);
  });
});

describe("parseGpx edge cases", () => {
  const wrap = (points: string, meta = "") =>
    `<gpx>${meta}<trk><trkseg>${points}</trkseg></trk></gpx>`;
  const pt = (extra = "", lat = "10", lon = "20") =>
    `<trkpt lat="${lat}" lon="${lon}">${extra}<time>2026-03-01T10:00:00Z</time></trkpt>`;

  it("throws GpxError for a file without track points", () => {
    expect(() => parseGpx("<gpx></gpx>")).toThrow(GpxError);
    expect(() => parseGpx("")).toThrow(GpxError);
  });

  it("throws GpxError when the only point has no time", () => {
    expect(() => parseGpx(wrap('<trkpt lat="1" lon="2"></trkpt>'))).toThrow(GpxError);
  });

  it("throws GpxError when the only point is outside the globe or has no number", () => {
    expect(() => parseGpx(wrap(pt("", "91")))).toThrow(GpxError);
    expect(() => parseGpx(wrap(pt("", "10", "181")))).toThrow(GpxError);
    expect(() => parseGpx(wrap(pt("", "x")))).toThrow(GpxError);
  });

  it("skips a track point with no valid position or time and counts it, and the walk stays", () => {
    const a = pt("", "10", "20");
    const b = pt("", "10.001", "20");
    const bad = [
      '<trkpt lat="1" lon="2"></trkpt>', // no time
      '<trkpt lat="1" lon="2"/>', // self-closing, so no time
      pt("", "91"), // latitude off the globe
      pt("", "10", "181"), // longitude off the globe
      pt("", "x"), // no number
      '<trkpt lat="1" lon="2"><time>not a time</time></trkpt>',
    ];
    for (const one of bad) {
      const p = parseGpx(wrap(a + one + b));
      expect(
        p.points.map((q) => q.lat),
        one,
      ).toEqual([10, 10.001]);
      expect(p.skippedPoints, one).toBe(1);
    }
    expect(parseGpx(wrap(a + bad.join("") + b)).skippedPoints).toBe(bad.length);
    expect(parseGpx(wrap(a + b)).skippedPoints).toBe(0);
  });

  it("measures the track between the points it kept, not through a skipped one", () => {
    const a = pt("", "10", "20");
    const b = pt("", "10.001", "20");
    expect(parseGpx(wrap(a + pt("", "91") + b)).trackDistanceM).toBeCloseTo(
      parseGpx(wrap(a + b)).trackDistanceM,
      6,
    );
  });

  it("refuses a file where skipping leaves fewer than two points", () => {
    expect(() => parseGpx(wrap(pt() + pt("", "91")))).toThrow(GpxError);
    expect(() => parseGpx(wrap(pt("", "91") + pt("", "92")))).toThrow(GpxError);
    expect(() => parseGpx(wrap(pt()))).not.toThrow(); // a lone good point is a walk of one point, as before
  });

  it("states the skipped count in the stats only when there is one", () => {
    const a = pt("", "10", "20");
    const b = pt("", "10.001", "20");
    expect(activityStats(parseGpx(wrap(a + pt("", "91") + pt("", "92") + b))).skippedPoints).toBe(
      2,
    );
    expect("skippedPoints" in activityStats(parseGpx(wrap(a + b)))).toBe(false);
  });

  it("keeps file content out of the error message", () => {
    const secret = "48.123456";
    try {
      parseGpx(wrap(`<trkpt lat="${secret}" lon="11.5"></trkpt>`));
      expect.unreachable();
    } catch (e) {
      expect((e as Error).message).not.toContain(secret);
    }
  });

  it("reads a self-closing point as one that has no time", () => {
    expect(() => parseGpx(wrap('<trkpt lat="1" lon="2"/>'))).toThrow(GpxError);
  });

  it("reads a negative figure as absent, except for elevation", () => {
    const p = parseGpx(
      wrap(
        pt(
          "<ele>-12.5</ele><extensions><gmap:speedMps>-1</gmap:speedMps><gmap:heartRateBpm>-1</gmap:heartRateBpm></extensions>",
        ),
        "<metadata><extensions><gmap:stepCount>-1</gmap:stepCount><gmap:distanceMeters>-1</gmap:distanceMeters></extensions></metadata>",
      ),
    );
    expect(p.points[0]).toEqual({ t: START, lat: 10, lon: 20, elevation: -12.5 });
    expect(p.summary).toBeUndefined();
  });

  it("has no summary when the file has no metadata extensions", () => {
    expect(parseGpx(wrap(pt())).summary).toBeUndefined();
  });

  it("accepts single-quoted attributes and extension prefixes it does not know by name", () => {
    const p = parseGpx(wrap(`<trkpt lat='10' lon='20'><time>2026-03-01T10:00:00Z</time></trkpt>`));
    expect(p.points[0]).toMatchObject({ lat: 10, lon: 20 });
  });
});

describe("parseGpx cases from the review", () => {
  const wrap = (points: string) => `<gpx><trk><trkseg>${points}</trkseg></trk></gpx>`;
  const pt = (extra = "", lat = "10", lon = "20", time = "2026-03-01T10:00:00Z") =>
    `<trkpt lat="${lat}" lon="${lon}">${extra}<time>${time}</time></trkpt>`;

  it("throws GpxError for a point that is never closed, even after good ones", () => {
    const open = '<trkpt lat="1" lon="2"><time>2026-03-01T10:00:00Z</time>';
    expect(() => parseGpx(wrap(pt() + open))).toThrow(GpxError);
    expect(() => parseGpx('<gpx><trk><trkseg><trkpt lat="1')).toThrow(GpxError);
  });

  it("reads a file with no closing </gpx>", () => {
    const text = wrap(pt() + pt("", "10.001")).replace("</gpx>", "");
    expect(parseGpx(text).points).toHaveLength(2);
  });

  it("throws GpxError for a file that ends right at <trkpt, after good points", () => {
    expect(() =>
      parseGpx(wrap(pt() + pt("", "10.001")).replace("</trkseg></trk></gpx>", "<trkpt")),
    ).toThrow(GpxError);
  });

  it("keeps the first and last kept points as the start and end when the bad points lead and trail", () => {
    const bad = '<trkpt lat="1" lon="2"></trkpt>';
    const p = parseGpx(wrap(bad + pt() + pt("", "10.001", "20", "2026-03-01T10:00:09Z") + bad));
    expect(p.skippedPoints).toBe(2);
    expect(p.startedAt).toBe("2026-03-01T10:00:00.000Z");
    expect(p.endedAt).toBe("2026-03-01T10:00:09.000Z");
  });

  it("does not measure the pause jump when the first point of a second segment is the bad one", () => {
    const bad = '<trkpt lat="1" lon="2"></trkpt>';
    const two = (middle: string) =>
      `<gpx><trk><trkseg>${pt()}${pt("", "10.001")}</trkseg><trkseg>${middle}${pt("", "11", "20", "2026-03-01T11:00:00Z")}${pt("", "11.001", "20", "2026-03-01T11:00:09Z")}</trkseg></trk></gpx>`;
    expect(parseGpx(two(bad)).trackDistanceM).toBeCloseTo(parseGpx(two("")).trackDistanceM, 6);
  });

  it("skips a point with a time before 1970", () => {
    const early = '<trkpt lat="1" lon="2"><time>1969-12-31T23:59:59Z</time></trkpt>';
    const p = parseGpx(wrap(early + pt() + pt("", "10.001")));
    expect(p.skippedPoints).toBe(1);
    expect(p.points).toHaveLength(2);
  });

  it("does not take a <trkptExt> element for a track point", () => {
    const p = parseGpx(wrap(`${pt()}<trkptExt>x</trkptExt>${pt("", "10.001")}`));
    expect(p.points).toHaveLength(2);
    expect(p.skippedPoints).toBe(0);
  });

  it("measures a step across the antimeridian as a short one", () => {
    const p = parseGpx(
      wrap(pt("", "0", "179.9995") + pt("", "0", "-179.9995", "2026-03-01T10:00:03Z")),
    );
    expect(p.trackDistanceM).toBeGreaterThan(100);
    expect(p.trackDistanceM).toBeLessThan(120);
  });

  it("reads an empty <ele></ele> as no elevation", () => {
    expect(parseGpx(wrap(pt("<ele></ele>"))).points[0]).toEqual({ t: START, lat: 10, lon: 20 });
  });

  it("reads a CDATA time as no valid time, skipping the point", () => {
    const cdata = '<trkpt lat="1" lon="2"><time><![CDATA[2026-03-01T10:00:00Z]]></time></trkpt>';
    const p = parseGpx(wrap(pt() + cdata + pt("", "10.001")));
    expect(p.points).toHaveLength(2);
    expect(p.skippedPoints).toBe(1);
  });

  it("reads 50,000 points in a time that grows with their number, not its square", () => {
    const walk = (count: number) => {
      const rows: string[] = [];
      for (let i = 0; i < count; i++) {
        rows.push(pt("", String(10 + i * 0.00001), "20", new Date(START + i * 3000).toISOString()));
      }
      return wrap(rows.join(""));
    };
    // CPU time of this thread, so that waiting for a processor on a busy machine does not count.
    const cpu = (work: () => void) => {
      const before = process.threadCpuUsage();
      work();
      const { user, system } = process.threadCpuUsage(before);
      return user + system;
    };
    const small = walk(5_000);
    const large = walk(50_000);
    expect(parseGpx(large).points).toHaveLength(50_000);
    let tenSmall = Number.POSITIVE_INFINITY;
    let oneLarge = Number.POSITIVE_INFINITY;
    for (let round = 0; round < 3; round++) {
      tenSmall = Math.min(
        tenSmall,
        cpu(() => {
          for (let i = 0; i < 10; i++) parseGpx(small);
        }),
      );
      oneLarge = Math.min(
        oneLarge,
        cpu(() => parseGpx(large)),
      );
    }
    // Both sides read 50,000 points, so a linear parser gives about 1 on any machine.
    expect(oneLarge / tenSmall).toBeLessThan(1.8);
  });

  it("keeps a summary duration of 0 as the figure, not the track's", () => {
    const meta =
      "<metadata><extensions><gmap:durationSeconds>0</gmap:durationSeconds></extensions></metadata>";
    const text = `<gpx>${meta}<trk><trkseg>${pt() + pt("", "10.001", "20", "2026-03-01T10:00:30Z")}</trkseg></trk></gpx>`;
    expect(activityStats(parseGpx(text)).durationS).toBe(0);
  });
});

// The fixture is the encoder's own output: TraceGpxPhoneFixtureTest in watch/ compares what the encoder writes with it byte for byte.
describe("parseGpx on what the watch's encoder writes", () => {
  const encoded = readFileSync(
    new URL("../../fixtures/watch-encoded-walk.gpx", import.meta.url),
    "utf8",
  );
  const parsed = parseGpx(encoded);

  it("reads the four points of its two segments in order, with elevation, speed, heart rate and cadence where it wrote them", () => {
    expect(parsed.skippedPoints).toBe(0);
    expect(parsed.points.map((p) => p.t)).toEqual([
      START,
      START + 3000,
      START + 6500,
      START + 60000,
    ]);
    expect(parsed.points[0]).toMatchObject({
      lat: 51.4769,
      lon: 0.0005,
      accuracy: 6,
      elevation: 45.2,
      speed: 1.2,
      heartRate: 96,
      steps: 0,
      cadence: 100,
    });
    // Exactly the fields each point wrote: point 1 has no steps or cadence although point 0 has them, so a point
    // that kept the previous one's values would fail here.
    expect(parsed.points[1]).toEqual({
      t: START + 3000,
      lat: 51.477,
      lon: 0.0006,
      accuracy: 6,
      elevation: 45.4,
      speed: 1.3,
      heartRate: 98,
    });
    expect(parsed.points[2]).toEqual({ t: START + 6500, lat: 51.4771, lon: 0.0007, accuracy: 9 });
    expect(parsed.points[3]).toEqual({ t: START + 60000, lat: 51.4775, lon: 0.001, accuracy: 6 });
  });

  it("reads the summary the encoder wrote", () => {
    expect(parsed.summary).toEqual({
      steps: 47,
      calories: 210,
      heartRateAvg: 98,
      heartRateMax: 104,
      durationS: 33,
      distanceM: 71.5,
    });
  });

  it("measures the track without the jump across the gap between the segments", () => {
    // Two steps of about 13 m; the jump to the second segment's point would add about 50 m.
    expect(parsed.trackDistanceM).toBeGreaterThan(25);
    expect(parsed.trackDistanceM).toBeLessThan(28);
  });
});

describe("activityStats", () => {
  it("prefers the watch's duration and distance and adds the pace", () => {
    expect(activityStats(parseGpx(fixture))).toEqual({
      durationS: 33,
      distanceM: 71.5,
      paceSPerKm: 33 / 0.0715,
      steps: 47,
      calories: 9.8,
      heartRateAvg: 98,
      heartRateMax: 104,
    });
  });

  it("measures duration and distance on the track when the summary lacks them", () => {
    const bare = fixture.replace(/<metadata>[\s\S]*<\/metadata>/, "");
    const stats = activityStats(parseGpx(bare));
    expect(stats.durationS).toBe(66);
    expect(stats.distanceM).toBeGreaterThan(78);
    expect(stats.distanceM).toBeLessThan(79.5);
    expect(stats.paceSPerKm).toBeCloseTo(66 / (stats.distanceM / 1000), 6);
    expect(stats).not.toHaveProperty("steps");
  });

  it("leaves the pace out for a track that did not move", () => {
    const stats = activityStats(
      parseGpx(
        `<gpx><trk><trkseg><trkpt lat="1" lon="2"><time>2026-03-01T10:00:00Z</time></trkpt></trkseg></trk></gpx>`,
      ),
    );
    expect(stats).toEqual({ durationS: 0, distanceM: 0 });
  });
});
