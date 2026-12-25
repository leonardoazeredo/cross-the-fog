import { spawnSync } from "node:child_process";
import { basename, join, resolve } from "node:path";
import { benchTests } from "./benchTests.js";

const repo = resolve(import.meta.dirname, "../..");
// a folder given as the first argument stands in for bench/ (the script's own test does that)
const benchDir = process.argv[2] ?? join(repo, "bench");
const tests = benchTests(benchDir);
if (tests.length === 0) {
  console.error(`bench-test: no *.test.js in ${benchDir}`);
  process.exit(1);
}

function say(text: string): void {
  console.log(`${new Date().toISOString().slice(11, 19)} bench-test: ${text}`);
}

say(
  `running ${tests.length} tests one after the other, about 20 s in all; a failing or unfinished test stops the run`,
);
const started = Date.now();
// Node ends with status 0 when nothing is left to do, so a test whose promise never settles exits like a passing one.
// Only its ok line says it got to the end, so that line must be the last statement of the async body: one printed
// outside of it would slip through.
function endsWithOkLine(file: string, stdout: string): boolean {
  const last = stdout.trimEnd().split("\n").at(-1) ?? "";
  const named = /^(\S+?):? ok(?: \(.*\))?$/.exec(last)?.[1];
  return named === basename(file) || named === basename(file, ".test.js");
}

for (const [i, file] of tests.entries()) {
  const run = spawnSync(process.execPath, [file], { cwd: repo, encoding: "utf8" });
  const failed = run.status !== 0;
  if (failed || !endsWithOkLine(file, run.stdout)) {
    const place = `(${i + 1} of ${tests.length})`;
    say(
      failed
        ? `${basename(file)} failed ${place}, its output follows`
        : `${basename(file)} did not finish ${place}: its last line is not its ok line, its output follows`,
    );
    process.stdout.write(run.stdout);
    process.stderr.write(run.stderr);
    process.exit(1);
  }
}
say(`${tests.length} tests passed in ${Math.round((Date.now() - started) / 1000)} s`);
