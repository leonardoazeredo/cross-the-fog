import { existsSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { expect, it } from "vitest";
import appConfig from "../../../app.config.js";

const MOBILE = resolve(fileURLToPath(import.meta.url), "../../../..");
const PLUGIN = "./plugins/withE2eStandIn.cjs";

// With the variable unset, as a release prebuild runs: the plugin must still be listed, or the cleartext attribute
// an earlier e2e build left in android/ would never be removed.
const saved = { ...process.env };
for (const k of ["CROSSFOG_E2E", "CROSSFOG_E2E_STANDIN"]) delete process.env[k];
const plugins = (appConfig({ config: {} } as never).plugins ?? []).map((p) =>
  Array.isArray(p) ? p[0] : p,
);
process.env = saved;

it("registers the stand-in plugin with no e2e variable set", () => {
  expect(plugins).toContain(PLUGIN);
});

it("names a file that exists", () => {
  expect(existsSync(resolve(MOBILE, PLUGIN))).toBe(true);
});
