import { expect, it, vi } from "vitest";
import {
  type HistoryDatabase,
  HistoryKeyLostError,
  HistoryOpenFailedError,
} from "../../../src/db/openHistory.js";

let openFails = false;
let history: HistoryDatabase = { kind: "keyLost" };

// The real module opens SQLCipher through expo; only the open's outcome matters here.
vi.mock("../../../src/platform/database.js", async () => {
  const { createGate } = await import("../../../src/db/gate.js");
  return {
    createDatabase: async () => {
      if (openFails) throw new Error("disk at /data/user/0 is full");
      return history;
    },
    historyGate: createGate(),
  };
});

const { activity } = await import("../history/fixtures.js");
const { createNodeSqliteDriver } = await import("../../support/nodeSqliteDriver.js");
const { migrate } = await import("../../../src/db/schema.js");
const { createHistoryStores } = await import("../../../src/platform/historyStores.js");

it("rejects every store call with HistoryKeyLostError while the key is lost", async () => {
  const { activities, routes } = createHistoryStores();
  await expect(activities.list()).rejects.toBeInstanceOf(HistoryKeyLostError);
  await expect(activities.delete("a")).rejects.toBeInstanceOf(HistoryKeyLostError);
  await expect(routes.save({} as never)).rejects.toBeInstanceOf(HistoryKeyLostError);
});

it("rejects with HistoryOpenFailedError, carrying the failure as its cause, when the open fails", async () => {
  openFails = true;
  try {
    const { activities } = createHistoryStores();
    const error = await activities.list().then(
      () => undefined,
      (e: unknown) => e,
    );
    expect(error).toBeInstanceOf(HistoryOpenFailedError);
    expect((error as Error).message).not.toContain("/data");
    expect(((error as Error).cause as Error).message).toContain("disk");
  } finally {
    openFails = false;
  }
});

it("says of a stored walk whether an older history can still take the place of this one", async () => {
  const db = createNodeSqliteDriver(":memory:");
  try {
    await migrate(db);
    const { activities } = createHistoryStores();
    history = { kind: "ready", db, provisional: true };
    expect(await activities.add(activity())).toEqual({ stored: true, provisional: true });
    // The restore that is running has settled it meanwhile.
    history.provisional = false;
    expect(await activities.add(activity())).toEqual({ stored: false, provisional: false });
  } finally {
    history = { kind: "keyLost" };
    await db.close();
  }
});
