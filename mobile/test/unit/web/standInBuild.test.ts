import { createRequire } from "node:module";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { buildWebHtml } from "../../../scripts/build-web.js";
import { buildCsp } from "../../../scripts/web/csp.js";
import { HOST_POLICY } from "../../../scripts/web/hostPolicy.js";
import { standInOrigin } from "../../../scripts/web/standIn.cjs";
import { standInScript } from "../../../src/bridge/pageConfig.js";

const require = createRequire(import.meta.url);
const { applyStandIn } = require("../../../plugins/withE2eStandIn.cjs");

describe("standInOrigin", () => {
  it("is nothing without CROSSFOG_E2E_STANDIN", () => {
    expect(standInOrigin({})).toBeUndefined();
    expect(standInOrigin({ CROSSFOG_E2E: "1" })).toBeUndefined();
  });
  it("refuses a stand-in outside an e2e build", () => {
    expect(() => standInOrigin({ CROSSFOG_E2E_STANDIN: "http://10.0.2.2:8787" })).toThrow(
      /CROSSFOG_E2E=1/,
    );
  });
  it("accepts only the emulator host or loopback over http with a port", () => {
    const e2e = (o: string) => standInOrigin({ CROSSFOG_E2E: "1", CROSSFOG_E2E_STANDIN: o });
    expect(e2e("http://10.0.2.2:8787")).toBe("http://10.0.2.2:8787");
    expect(e2e("http://localhost:9000")).toBe("http://localhost:9000");
    for (const bad of [
      "https://10.0.2.2:8787",
      "http://example.com:8787",
      "http://10.0.2.2",
      "http://10.0.2.2:8787/x",
    ])
      expect(() => e2e(bad)).toThrow(/must be http/);
  });
});

describe("the content security policy", () => {
  it("names the stand-in only when given one", () => {
    expect(buildCsp(["'sha256-a'"])).not.toContain("10.0.2.2");
    expect(buildCsp(["'sha256-a'"], ["http://10.0.2.2:8787"])).toContain("http://10.0.2.2:8787");
  });
});

// The page the release bundle is made of: no stand-in is passed, since build-web.ts passes one only for CROSSFOG_E2E=1.
describe("the built page", () => {
  const appDir = resolve(import.meta.dirname, "../../../../app");
  const connectSrc = (html: string) => /connect-src ([^;"]*)/.exec(html)?.[1] ?? "";

  it("names only the real hosts, with or without dev tools, when no stand-in is given", async () => {
    for (const devTools of [false, true]) {
      const html = await buildWebHtml({ appDir, devTools });
      expect(connectSrc(html).split(" ").sort()).toEqual([
        "https://elevation-tiles-prod.s3.amazonaws.com",
        "https://overpass-api.de",
        "https://overpass.nextgis.com",
      ]);
      expect(html).not.toContain("10.0.2.2");
      expect(html).not.toContain("http://127.0.0.1");
    }
  });

  it("adds the stand-in's origin to connect-src and nowhere else, and keeps the real hosts", async () => {
    const standIn = "http://10.0.2.2:8787";
    const html = await buildWebHtml({ appDir, devTools: true, standIn });
    expect(connectSrc(html).split(" ")).toContain(standIn);
    expect(connectSrc(html).split(" ")).toContain("https://overpass-api.de");
    expect(html.split(standIn)).toHaveLength(2);
  });
});

describe("the app config", () => {
  const config = async (env: Record<string, string | undefined>) => {
    const saved = { ...process.env };
    try {
      for (const k of ["CROSSFOG_E2E", "CROSSFOG_E2E_STANDIN"]) delete process.env[k];
      Object.assign(process.env, env);
      const mod = await import("../../../app.config.js");
      return mod.default({ config: {} } as never);
    } finally {
      process.env = saved;
    }
  };

  it("has no stand-in in a build made without CROSSFOG_E2E_STANDIN", async () => {
    expect((await config({ CROSSFOG_E2E: "1" })).extra?.e2eStandIn).toBeNull();
    expect((await config({})).extra?.e2eStandIn).toBeNull();
  });

  it("refuses a stand-in without CROSSFOG_E2E=1, so a release config never carries one", async () => {
    await expect(config({ CROSSFOG_E2E_STANDIN: "http://10.0.2.2:8787" })).rejects.toThrow(
      /set CROSSFOG_E2E=1/,
    );
  });
});

describe("the manifest plugin", () => {
  const app = (attrs: Record<string, string>) => ({ manifest: { application: [{ $: attrs }] } });

  it("allows cleartext on the application with the stand-in on", () => {
    expect(applyStandIn(app({ "android:name": ".A" }), true).manifest.application[0].$).toEqual({
      "android:name": ".A",
      "android:usesCleartextTraffic": "true",
    });
  });
  it("removes cleartext with the stand-in off, since the android folder outlives the e2e build", () => {
    const kept = app({ "android:name": ".A", "android:usesCleartextTraffic": "true" });
    expect(applyStandIn(kept, false).manifest.application[0].$).toEqual({ "android:name": ".A" });
  });
  it("registers its manifest mod whether or not the variable is set, and refuses it outside an e2e build", () => {
    const plugin = require("../../../plugins/withE2eStandIn.cjs");
    const saved = { ...process.env };
    try {
      delete process.env.CROSSFOG_E2E_STANDIN;
      expect(typeof plugin({ mods: {} }).mods.android.manifest).toBe("function");
      process.env.CROSSFOG_E2E_STANDIN = "http://10.0.2.2:8787";
      process.env.CROSSFOG_E2E = "1";
      expect(typeof plugin({ mods: {} }).mods.android.manifest).toBe("function");
      delete process.env.CROSSFOG_E2E;
      expect(() => plugin({ mods: {} })).toThrow(/CROSSFOG_E2E=1/);
    } finally {
      process.env = saved;
    }
  });
});

describe("the registered manifest mod", () => {
  const plugin = require("../../../plugins/withE2eStandIn.cjs");
  const withCleartext = () => ({
    manifest: {
      application: [{ $: { "android:name": ".A", "android:usesCleartextTraffic": "true" } }],
    },
  });
  const runMod = async (env: Record<string, string | undefined>) => {
    const saved = { ...process.env };
    try {
      for (const k of ["CROSSFOG_E2E", "CROSSFOG_E2E_STANDIN"]) delete process.env[k];
      Object.assign(process.env, env);
      const mods = plugin({ mods: {} }).mods;
      const res = await mods.android.manifest({
        modResults: withCleartext(),
        modRequest: { platform: "android", modName: "manifest" },
      });
      return res.modResults.manifest.application[0].$;
    } finally {
      process.env = saved;
    }
  };

  it("removes cleartext from a kept manifest when the variable is unset", async () => {
    expect(await runMod({})).toEqual({ "android:name": ".A" });
  });
  it("keeps cleartext when the variable is set beside CROSSFOG_E2E=1", async () => {
    const attrs = await runMod({ CROSSFOG_E2E: "1", CROSSFOG_E2E_STANDIN: "http://10.0.2.2:8787" });
    expect(attrs["android:usesCleartextTraffic"]).toBe("true");
  });
});

describe("standInScript", () => {
  it("is nothing without an origin", () => {
    expect(standInScript(null)).toBeUndefined();
    expect(standInScript("")).toBeUndefined();
  });

  function run() {
    const calls: Array<[unknown, unknown]> = [];
    const win = {
      fetch: (u: unknown, o: unknown) => {
        calls.push([u, o]);
        return Promise.resolve("ok");
      },
    };
    new Function("window", standInScript("http://10.0.2.2:8787") as string)(win);
    return { win, calls };
  }

  it("sends Overpass requests, keyed or not, and elevation tiles to the stand-in with the options unchanged", async () => {
    const { win, calls } = run();
    const opts = { method: "POST" };
    await win.fetch("https://overpass-api.de/api/interpreter", opts);
    await win.fetch("https://overpass.nextgis.com/KEY/api/interpreter", opts);
    await win.fetch(
      "https://elevation-tiles-prod.s3.amazonaws.com/terrarium/12/1/2.png",
      undefined,
    );
    expect(calls.map((c) => c[0])).toEqual([
      "http://10.0.2.2:8787/overpass/api/interpreter",
      "http://10.0.2.2:8787/overpass/KEY/api/interpreter",
      "http://10.0.2.2:8787/elevation/terrarium/12/1/2.png",
    ]);
    expect(calls[0]?.[1]).toBe(opts);
  });

  it("takes every host the page may connect to, so a new one cannot go live in an e2e run", async () => {
    const { win, calls } = run();
    for (const host of HOST_POLICY.connect) await win.fetch(`https://${host}/x`, undefined);
    expect(calls.map((c) => c[0])).toHaveLength(HOST_POLICY.connect.length);
    for (const [url] of calls) expect(String(url)).toMatch(/^http:\/\/10\.0\.2\.2:8787\//);
  });

  it("leaves every other request alone", async () => {
    const { win, calls } = run();
    await win.fetch("https://tile.openstreetmap.org/1/2/3.png", undefined);
    await win.fetch("https://overpass-api.de.evil.example/x", undefined);
    expect(calls.map((c) => c[0])).toEqual([
      "https://tile.openstreetmap.org/1/2/3.png",
      "https://overpass-api.de.evil.example/x",
    ]);
  });
});
