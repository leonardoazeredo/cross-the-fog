import { File, Paths } from "expo-file-system";
import {
  discardReplacedCopy,
  LIVE_DB,
  putBackReplacedCopy,
  REPLACED_DB,
  recoverInterruptedReplace,
} from "../backup/replace.js";
import { NotADatabaseError } from "../db/driver.js";
import { createGate } from "../db/gate.js";
import { type HistoryDatabase, openHistory, wrongKeyAsKeyLost } from "../db/openHistory.js";
import { migrate, NewerSchemaError } from "../db/schema.js";
import { warnClass } from "../flows/warn.js";
import { createDatabaseFiles } from "./backupPlatform.js";
import { checkFileIntegrity, createExpoSqliteDriver } from "./expoSqliteDriver.js";
import {
  databaseFileIsShort,
  getDatabaseKeyHex,
  KeyLostError,
  keyPresence,
  keyState,
  resetKeys,
} from "./platformModule.js";

let opened: Promise<HistoryDatabase> | undefined;
// Only the first open of the process keeps, puts back or discards a replaced copy; a missing live file is recovered on every open.
let recovered = false;

/**
 * Whether a failure of the first open (the driver's open or the migration) proves this build can
 * never use the restored live file, so putting the replaced copy back (which deletes the restored
 * live file and its sidecars) loses nothing a later open could read. Two typed outcomes are proof
 * as they are: a key that does not open it (NotADatabaseError; the key is the same on every open,
 * and a Keystore that cannot answer throws KeyUnavailableError instead) and a schema from a newer
 * app. Anything else is decided by the database's own integrity check of the file, never by the
 * error's wording: only "damaged" counts. A check that cannot run, or that answers with something
 * other than a page report (no key, a wrong key, a failed read, a file it cannot read at all), is
 * no verdict, so both files stay and the next open decides again, as for a full disk or a bug.
 */
async function restoredFileUnusable(e: unknown): Promise<boolean> {
  if (e instanceof NotADatabaseError || e instanceof NewerSchemaError) return true;
  return (await checkLiveFile()) === "damaged";
}

/**
 * The database's own verdict on the live file: the page checks of `checkFileIntegrity` plus whether the
 * file is shorter than the page count in its header. "unknown" when the check cannot run (no key, a wrong
 * key, a failed read), which is never taken for either answer.
 */
export async function checkLiveFile(): Promise<"intact" | "damaged" | "unknown"> {
  try {
    const keyHex = await getDatabaseKeyHex();
    return await checkFileIntegrity({
      name: LIVE_DB,
      keyHex,
      isShort: () => databaseFileIsShort(LIVE_DB),
    });
  } catch (checkError) {
    warnClass("restore", "integrity-check", checkError);
    return "unknown";
  }
}

/**
 * Whether the current key opens the replaced copy. A crash inside a restore's kept-key window leaves a
 * copy keyed with a key that was discarded, and putting that back would trade the restored file for one
 * nobody can read. "unknown" when the check cannot run, which is never taken for either answer.
 */
async function replacedCopyOpens(): Promise<"opens" | "cannot" | "unknown"> {
  try {
    await checkFileIntegrity({ name: REPLACED_DB, keyHex: await getDatabaseKeyHex() });
    return "opens";
  } catch (checkError) {
    if (checkError instanceof NotADatabaseError) return "cannot";
    warnClass("restore", "copy-check", checkError);
    return "unknown";
  }
}

/** Store calls run shared; a restore runs exclusive, so none is midway through the file it swaps. */
export const historyGate = createGate();

/** Opens the history database once; later callers share the result, and a failed open is retried by the next caller. */
export function createDatabase(): Promise<HistoryDatabase> {
  opened ??= (async () => {
    const files = createDatabaseFiles();
    // A swap that left no live file must never be answered with a fresh empty one; this is safe at any time.
    recoverInterruptedReplace(files);
    const open = () =>
      openHistory({
        keyPresence,
        keyState,
        getDatabaseKeyHex,
        // expo-sqlite's default directory is `SQLite` under the document directory. The replaced copy
        // counts too, as in the native resetKeys check, which also leaves out RESTORING_DB.
        databaseExists: () =>
          [LIVE_DB, REPLACED_DB].some((name) => new File(Paths.document, "SQLite", name).exists),
        resetKeys,
        openDriver: (keyHex) => createExpoSqliteDriver({ name: LIVE_DB, keyHex }),
        migrate,
        isKeyLostError: (e) => e instanceof KeyLostError,
      });
    if (recovered) return open().catch(wrongKeyAsKeyLost);
    // First open of the process: a replaced copy still beside the live file means a restore did not
    // finish, so it is kept until the live file has opened and migrated. If the live file's open
    // returns key-lost, the copy stays beside it. Only a live file restoredFileUnusable condemns (a typed
    // outcome or an integrity check that answers "damaged") is
    // deleted with its sidecars, and the copy moved back onto the live path and opened instead, so
    // the old file still gets its chance; that one reads as key-lost when the key is wrong. Any
    // other throw rejects with both files left in place and the next open decides again.
    // With no copy, a key that is wrong reads as key-lost at once and any other throw rejects as itself.
    let history: HistoryDatabase;
    try {
      history = await open();
    } catch (e) {
      if (!files.exists(REPLACED_DB)) {
        history = wrongKeyAsKeyLost(e);
      } else if (await restoredFileUnusable(e)) {
        const copy = await replacedCopyOpens();
        if (copy === "opens") {
          // The restore is undone here with no word to the owner, so the log is the only trace of why.
          warnClass("restore", "put-back", e);
          putBackReplacedCopy(files);
          history = await open().catch(wrongKeyAsKeyLost);
        } else if (copy === "cannot" && !(e instanceof NotADatabaseError)) {
          // The restored file failed for a reason other than the key, and the copy needs another key:
          // no open can read the copy, so only the restored file is worth keeping.
          warnClass("restore", "drop-unreadable-copy", e);
          discardReplacedCopy(files);
          throw e;
        } else {
          // Both files stay: a key that opens neither is key-lost, anything else is decided again next open.
          history = wrongKeyAsKeyLost(e);
        }
      } else {
        throw e;
      }
    }
    // Damage in pages the open and the migration never read shows only later, when the copy is gone, so a
    // restored file that opened is checked in full before the copy is dropped. A check with no verdict keeps
    // the copy for the next first open.
    if (history.kind === "ready" && files.exists(REPLACED_DB)) {
      const verdict = await checkLiveFile();
      if (verdict === "damaged") {
        const copy = await replacedCopyOpens();
        if (copy === "opens") {
          warnClass("restore", "put-back-after-integrity-check", null);
          // The open connection is cached by createDatabase, so the put-back needs it closed to be reopened.
          await history.db.close();
          putBackReplacedCopy(files);
          history = await open().catch(wrongKeyAsKeyLost);
        } else if (copy === "cannot") {
          warnClass("restore", "drop-unreadable-copy", null);
          discardReplacedCopy(files);
        }
      } else if (verdict === "intact") {
        discardReplacedCopy(files);
      }
    }
    recovered = true;
    return history;
  })();
  const attempt = opened;
  attempt.catch(() => {
    // A newer open may have replaced this one already; only a failed open that is still current is forgotten.
    if (opened === attempt) opened = undefined;
  });
  return attempt;
}

/**
 * Closes the open database and forgets it; the next `createDatabase` opens from the file. Only a restore
 * closes it. It does not mark the process as past its first open: a restore can still fail before it
 * swaps, leaving the files as they were, and a replaced copy beside an unusable live file must then
 * still be put back by a later open.
 */
export async function closeDatabase(): Promise<void> {
  const pending = opened;
  opened = undefined;
  const history = await pending?.catch(() => undefined);
  if (history?.kind === "ready") await history.db.close();
}

/**
 * Called by a restore right after its swap: from then on the replacer decides about the copy it left
 * beside the live file (through `verifyLive`), so the next open must not run the first-open handling,
 * which would put the old file back and leave the restore reporting success with it live; that holds
 * when the process's first open failed too.
 */
export function markSwapped(): void {
  recovered = true;
}
