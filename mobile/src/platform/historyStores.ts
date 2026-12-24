import type { SqlDriver } from "../db/driver.js";
import {
  type HistoryDatabase,
  HistoryKeyLostError,
  HistoryOpenFailedError,
} from "../db/openHistory.js";
import { createActivityStore } from "../history/activityStore.js";
import { createRouteStore } from "../history/routeStore.js";
import type { ActivityStore, RouteStore } from "../history/types.js";
import { createDatabase, historyGate } from "./database.js";

// The database opens asynchronously and may be unavailable (lost key, failed open). Every call waits
// for it and rejects when there is none (HistoryKeyLostError, HistoryOpenFailedError), so a flow leaves its
// work where it was and never writes to a database it created empty.
async function open(): Promise<Extract<HistoryDatabase, { kind: "ready" }>> {
  let history: HistoryDatabase;
  try {
    history = await createDatabase();
  } catch (e) {
    throw new HistoryOpenFailedError(e);
  }
  if (history.kind === "keyLost") throw new HistoryKeyLostError();
  return history;
}

/** Runs `fn` on the open database while a restore cannot swap the file away. */
export function withHistoryDb<R>(fn: (db: SqlDriver) => Promise<R>): Promise<R> {
  return historyGate.shared(async () => fn((await open()).db));
}

export function createHistoryStores(): { activities: ActivityStore; routes: RouteStore } {
  return {
    activities: {
      add: (a) =>
        historyGate.shared(async () => {
          const { db, provisional = false } = await open();
          return { ...(await createActivityStore(db).add(a)), provisional };
        }),
      list: () => withHistoryDb((db) => createActivityStore(db).list()),
      listReadable: () => withHistoryDb((db) => createActivityStore(db).listReadable()),
      get: (id) => withHistoryDb((db) => createActivityStore(db).get(id)),
      gpx: (id) => withHistoryDb((db) => createActivityStore(db).gpx(id)),
      delete: (id) => withHistoryDb((db) => createActivityStore(db).delete(id)),
    },
    routes: {
      save: (r) => withHistoryDb((db) => createRouteStore(db).save(r)),
      get: (id) => withHistoryDb((db) => createRouteStore(db).get(id)),
      list: () => withHistoryDb((db) => createRouteStore(db).list()),
      listReadable: () => withHistoryDb((db) => createRouteStore(db).listReadable()),
      markSent: (id) => withHistoryDb((db) => createRouteStore(db).markSent(id)),
    },
  };
}
