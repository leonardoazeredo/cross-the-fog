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

// The native modules and `database.js` are replaced, so the swap runs on real files, and since
// nothing else calls the mocked `markSwapped`, a call can only come through the wiring. The
// wiring, the replacer and the pure key-hex helper run as shipped.
const { markSwapped, state } = vi.hoisted(() => ({
  markSwapped: vi.fn(),
  state: { target: undefined as Harness | undefined },
}));
vi.mock("expo-crypto", () => ({ getRandomBytes: () => new Uint8Array(32) }));
vi.mock("../../../src/platform/backupPlatform.js", () => ({
  createDatabaseFiles: () => state.target?.files,
}));
vi.mock("../../../src/platform/database.js", () => ({
  historyGate: { exclusive: <R>(fn: () => Promise<R>) => fn() },
  closeDatabase: async () => state.target?.db.close(),
  createDatabase: async () => ({ kind: "ready" }),
  checkLiveFile: async () => "intact",
  markSwapped,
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
  markSwapped.mockClear();
});
afterEach(() => {
  source.cleanup();
  target.cleanup();
});

describe("replaceDatabase wiring", () => {
  it("tells the database module the file was swapped, once, on a successful restore", async () => {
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

    expect(markSwapped).toHaveBeenCalledTimes(1);
  });
});
