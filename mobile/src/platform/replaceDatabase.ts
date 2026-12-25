import { getRandomBytes } from "expo-crypto";
import { createDatabaseReplacer } from "../backup/replace.js";
import { newDatabaseKeyHex } from "../db/keyHex.js";
import { createDatabaseFiles } from "./backupPlatform.js";
import {
  checkLiveFile,
  closeDatabase,
  createDatabase,
  historyGate,
  prepareRestore,
  settleRestored,
} from "./database.js";
import { createExpoSqliteDriver } from "./expoSqliteDriver.js";
import {
  getDatabaseKeyHex,
  KeyLostError,
  keyState,
  replaceLostDatabaseKey,
} from "./platformModule.js";

export const replaceDatabase = createDatabaseReplacer({
  files: createDatabaseFiles(),
  exclusive: historyGate.exclusive,
  closeLive: closeDatabase,
  prepare: prepareRestore,
  async reopen(swappedIn) {
    const history = await createDatabase(swappedIn);
    if (history.kind !== "ready") throw new Error("history is unavailable");
  },
  databaseKeyHex: getDatabaseKeyHex,
  keyState,
  newDatabaseKeyHex: () => newDatabaseKeyHex(getRandomBytes),
  replaceLostDatabaseKey,
  isKeyLost: (e) => e instanceof KeyLostError,
  openFile: (name, keyHex) => createExpoSqliteDriver({ name, keyHex }),
  verifyLive: () => checkLiveFile(),
  settle: settleRestored,
});
