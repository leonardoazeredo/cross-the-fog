import { spawnSync } from "node:child_process";
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  realpathSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import { benchTests } from "../../../scripts/benchTests.js";

const REPO = resolve(fileURLToPath(import.meta.url), "../../../../..");
const SCRIPT = join(REPO, "mobile/scripts/bench-test.ts");

function runScript(dir: string) {
  return spawnSync("pnpm", ["exec", "tsx", SCRIPT, dir], {
    cwd: join(REPO, "mobile"),
    encoding: "utf8",
  });
}

const ok = (name: string) => `console.log(${JSON.stringify(`${name} ok`)});`;

function folder(files: Record<string, string>): string {
  const dir = mkdtempSync(join(tmpdir(), "bench-test-"));
  for (const [name, text] of Object.entries(files)) writeFileSync(join(dir, name), text);
  return dir;
}

describe("the bench test runner", () => {
  it("lists every bench/*.test.js and nothing else, in name order", () => {
    const listed = benchTests(join(REPO, "bench")).map((p) => p.slice(p.lastIndexOf("/") + 1));
    const onDisk = readdirSync(join(REPO, "bench"))
      .filter((n) => n.endsWith(".test.js"))
      .sort();
    expect(listed).toEqual(onDisk);
    expect(listed.length).toBeGreaterThan(30);
    expect(listed).not.toContain("run.js");
    expect(listed).not.toContain("compare.js");
  });

  it("sorts by name whatever order the folder is read in, and keeps only the tests", () => {
    const names = ["b.test.js", "run.js", "a.test.js", "c.test.json", "d.test.js.bak", "c.test.js"];
    expect(benchTests("/bench", () => names)).toEqual([
      "/bench/a.test.js",
      "/bench/b.test.js",
      "/bench/c.test.js",
    ]);
  });

  it("runs each test from the repo root, in its own process", () => {
    const dir = folder({
      "a.test.js": `${ok("a.test.js")} process.exit(process.cwd() === ${JSON.stringify(realpathSync(REPO))} ? 0 : 1)`,
      "b.test.js": `${ok("b.test.js")} globalThis.shared = 1; process.exit(typeof globalThis.shared === 'number' ? 0 : 1)`,
      "c.test.js": `${ok("c.test.js")} process.exit(typeof globalThis.shared === 'undefined' ? 0 : 1)`,
    });
    try {
      expect(runScript(dir).status).toBe(0);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("passes when every test exits 0 with its ok line last", () => {
    const dir = folder({ "a.test.js": ok("a.test.js"), "b.test.js": ok("b.test.js") });
    try {
      const out = runScript(dir);
      expect(out.status).toBe(0);
      expect(out.stdout).toContain("2 tests passed");
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("stops at the first failing test, names it and shows its output", () => {
    const marker = join(tmpdir(), `bench-test-ran-${process.pid}`);
    const dir = folder({
      "a.test.js": ok("a.test.js"),
      "b.test.js": `console.log('on stdout'); console.error('the reason'); ${ok("b.test.js")} process.exit(3)`,
      "c.test.js": `require('fs').writeFileSync(${JSON.stringify(marker)}, 'ran')`,
    });
    try {
      const out = runScript(dir);
      expect(out.status).toBe(1);
      expect(out.stdout).toContain("b.test.js failed (2 of 3)");
      expect(out.stderr).toContain("the reason");
      expect(out.stdout).toContain("on stdout");
      expect(existsSync(marker)).toBe(false);
    } finally {
      rmSync(dir, { recursive: true, force: true });
      rmSync(marker, { force: true });
    }
  });

  it("accepts each form of the ok line the bench tests use", () => {
    const dir = folder({
      "a.test.js": ok("a.test.js"),
      "b.test.js": ok("b"),
      "c.test.js": ok("c:"),
      "d.test.js": ok("d.test.js:"),
      "e.test.js": "console.log('e.test.js ok (skipped: no cache (yet))')",
      "f.test.js": `console.log('a line before'); ${ok("f")} console.log(); console.error('a warning')`,
    });
    try {
      const out = runScript(dir);
      expect(out.status).toBe(0);
      expect(out.stdout).toContain("6 tests passed");
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("stops at a test whose promise never settles, though Node exits 0", () => {
    const marker = join(tmpdir(), `bench-test-unfinished-${process.pid}`);
    const dir = folder({
      "a.test.js": `console.log('got this far'); (async () => { await new Promise(() => {}); ${ok("a.test.js")} })()`,
      "b.test.js": `require('fs').writeFileSync(${JSON.stringify(marker)}, 'ran')`,
    });
    try {
      const out = runScript(dir);
      expect(out.status).toBe(1);
      expect(out.stdout).toContain(
        "a.test.js did not finish (1 of 2): its last line is not its ok line",
      );
      expect(out.stdout).toContain("got this far");
      expect(existsSync(marker)).toBe(false);
    } finally {
      rmSync(dir, { recursive: true, force: true });
      rmSync(marker, { force: true });
    }
  });

  it.each([
    ["an ok line for another name", ok("b.test.js")],
    ["a longer name that ends in its own", ok("not a.test.js")],
    ["a word that only begins with ok", "console.log('a.test.js okay')"],
    ["something printed after the ok line", `${ok("a.test.js")} console.log('more')`],
  ])("does not take %s", (_, source) => {
    const dir = folder({ "a.test.js": source });
    try {
      const out = runScript(dir);
      expect(out.status).toBe(1);
      expect(out.stdout).toContain("a.test.js did not finish (1 of 1)");
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it("fails when the folder holds no test, so an empty run cannot pass", () => {
    const dir = folder({ "run.js": "" });
    mkdirSync(join(dir, "sub"));
    try {
      const out = runScript(dir);
      expect(out.status).toBe(1);
      expect(out.stderr).toContain("no *.test.js");
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
