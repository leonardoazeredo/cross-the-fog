import { join } from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createBackupFlow } from "../../../src/backup/backup.js";
import { checkedKeyHex } from "../../../src/db/keyHex.js";
import { createHarness, type Harness } from "../../support/backupHarness.js";
import {
  copyNodeBackup,
  createNodeSqliteDriver,
  openNodeBackup,
} from "../../support/nodeSqliteDriver.js";

// The native modules and `database.js` are replaced, so the swap runs on real files, and a call to
// the mocked module can only come through the wiring. The wiring, the replacer and the pure key-hex
// helper run as shipped; `restoreFaults.test.ts` runs them over the real `database.js`.
const { calls, state } = vi.hoisted(() => ({
  calls: [] as string[],
  state: { target: undefined as Harness | undefined },
}));
vi.mock("expo-crypto", () => ({ getRandomBytes: () => new Uint8Array(32) }));
vi.mock("../../../src/platform/backupPlatform.js", () => ({
  createDatabaseFiles: () => state.target?.files,
}));
vi.mock("../../../src/platform/database.js", () => ({
  historyGate: { exclusive: <R>(fn: () => Promise<R>) => fn() },
  closeDatabase: async () => {
    calls.push("close");
    await state.target?.db.close();
  },
  prepareRestore: async () => {
    calls.push("prepare");
    return "nothing";
  },
  createDatabase: async (swappedIn?: "swappedIn") => {
    calls.push(`open ${swappedIn}`);
    return { kind: "ready" };
  },
  checkLiveFile: async () => {
    calls.push("check");
    return "intact";
  },
  settleRestored: async () => {
    calls.push("settle");
  },
}));
vi.mock("../../../src/platform/expoSqliteDriver.js", () => ({
  createExpoSqliteDriver: async ({ name }: { name: string }) =>
    createNodeSqliteDriver(state.target?.files.pathOf(name) ?? name),
}));
vi.mock("../../../src/platform/platformModule.js", () => ({
  getDatabaseKeyHex: async () => checkedKeyHex("ab".repeat(32)),
  KeyLostError: class extends Error {},
  keyState: async () => "existing",
  replaceLostDatabaseKey: async () => {},
}));

let source: Harness;
let target: Harness;
beforeEach(async () => {
  source = await createHarness();
  await source.seed();
  target = await createHarness();
  state.target = target;
  calls.length = 0;
});
afterEach(() => {
  source.cleanup();
  target.cleanup();
});

describe("replaceDatabase wiring", () => {
  it("has the database module settle what is there, open the swapped file, check it and settle it", async () => {
    const path = join(source.dir, "b.db");
    await createBackupFlow({
      withDb: (fn) => fn(source.db),
      openBackup: openNodeBackup,
      fogStore: source.fogStore,
      fs: source.fs,
      scratch: source.scratch,
      settings: { request: async () => "{}" },
      askPassphrase: async () => ({ kind: "none" }),
      confirmUnencrypted: async () => true,
      saveAs: async (p, name) => {
        copyNodeBackup(p, path);
        return { name };
      },
      now: () => 0,
    }).run();

    const { replaceDatabase } = await import("../../../src/platform/replaceDatabase.js");
    await replaceDatabase(await openNodeBackup(path, null));

    expect(calls).toEqual(["close", "prepare", "open swappedIn", "check", "settle"]);
  });
});
