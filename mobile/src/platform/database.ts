import { File, Paths } from "expo-file-system";
import {
  type DatabaseFiles,
  discardReplacedCopy,
  isThere,
  LIVE_DB,
  type MakesRoom,
  putBackReplacedCopy,
  REPLACED_DB,
  recoverInterruptedReplace,
} from "../backup/replace.js";
import { type Mark, markOf, setMark } from "../backup/restoredMark.js";
import { NotADatabaseError, type SqlDriver } from "../db/driver.js";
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

/**
 * Whether a failure of an open (the driver's open or the migration) proves this build can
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
export async function checkLiveFile(): Promise<Verdict> {
  try {
    return await fullCheck(LIVE_DB);
  } catch (checkError) {
    warnClass("restore", "integrity-check", checkError);
    return "unknown";
  }
}

type Verdict = "intact" | "damaged" | "unknown";

const fullCheck = async (name: string) =>
  checkFileIntegrity({
    name,
    keyHex: await getDatabaseKeyHex(),
    isShort: () => databaseFileIsShort(name),
  });

/**
 * The same check of the replaced copy, which also says whether the current key opens it. A crash inside a restore's
 * kept-key window leaves a copy keyed with a key that was discarded, and putting that back would trade the restored
 * file for one nobody can read. "unknown" when the check cannot run, which is never taken for any other answer.
 */
async function checkReplacedCopy(): Promise<Verdict | "cannotOpen"> {
  try {
    return await fullCheck(REPLACED_DB);
  } catch (checkError) {
    if (checkError instanceof NotADatabaseError) return "cannotOpen";
    warnClass("restore", "copy-check", checkError);
    return "unknown";
  }
}

/**
 * Whether there is a history to go back to in the copy: "history" is one that is intact and holds something, since a
 * restore on a new phone sets an empty file aside.
 */
async function judgeCopy(): Promise<
  "history" | "empty" | Exclude<Awaited<ReturnType<typeof checkReplacedCopy>>, "intact">
> {
  const verdict = await checkReplacedCopy();
  if (verdict !== "intact") return verdict;
  try {
    return (await withCopy(isEmpty)) ? "empty" : "history";
  } catch (e) {
    warnClass("restore", "copy-check", e);
    return "unknown";
  }
}

async function withCopy<R>(fn: (copy: SqlDriver) => Promise<R>): Promise<R> {
  const keyHex = await getDatabaseKeyHex();
  const copy = await createExpoSqliteDriver({ name: REPLACED_DB, keyHex });
  try {
    return await fn(copy);
  } finally {
    await copy.close();
  }
}

async function isEmpty(db: SqlDriver): Promise<boolean> {
  for (const table of ["activities", "routes"]) {
    const [row] = await db.all<{ n: number }>(`SELECT count(*) AS n FROM ${table}`);
    if (row?.n !== 0) return false;
  }
  return true;
}

/** Store calls run shared; a restore runs exclusive, so none is midway through the file it swaps. */
export const historyGate = createGate();

/** How an open ended. A failure to open is told apart from a rejection, which says that a file could not be handled. */
interface Outcome {
  history: HistoryDatabase | { kind: "failed"; error: unknown };
  /** A replaced copy was seen and stays beside the live file. */
  copyStays: boolean;
}

type ReadyHistory = Extract<HistoryDatabase, { kind: "ready" }>;

/**
 * Opens the history database once; later callers share the result, and a failed open is retried by the next caller.
 * What a restore left unfinished is settled first, from what is on disk and in the files. Only a restore passes
 * `swappedIn`, for its own open right after its swap: it decides about the two files itself. It is an argument and not a
 * state of this module, so a restore that never gets to that open cannot leave it to the next caller.
 */
export function createDatabase(swappedIn?: "swappedIn"): Promise<HistoryDatabase> {
  opened ??= (swappedIn ? openSwappedIn() : openAndSettle()).then(({ history }) => {
    if (history.kind === "failed") throw history.error;
    return history;
  });
  const attempt = opened;
  attempt.catch(() => {
    // A newer open may have replaced this one already; only a failed open that is still current is forgotten.
    if (opened === attempt) opened = undefined;
  });
  return attempt;
}

const openLive = (): Promise<HistoryDatabase> =>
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

async function openSwappedIn(): Promise<Outcome> {
  const history = await openLive().catch(wrongKeyAsKeyLost);
  if (history.kind === "ready") history.provisional = true;
  return { history, copyStays: true };
}

async function openAndSettle(): Promise<Outcome> {
  const files = createDatabaseFiles();
  // A swap that left no live file must never be answered with a fresh empty one; this is safe at any time.
  recoverInterruptedReplace(files);
  let history: HistoryDatabase;
  try {
    history = await openLive();
  } catch (e) {
    return openInstead(files, e);
  }
  // With the key lost nothing is known of either file, and both stay for a restore to replace.
  if (history.kind === "keyLost") return { history, copyStays: files.exists(REPLACED_DB) };
  try {
    return await settle(files, history);
  } catch (e) {
    // Nobody gets this connection, and the file must not be moved under it. It may be closed already.
    await history.db.close().catch(() => undefined);
    throw e;
  }
}

/**
 * The live file did not open. A replaced copy beside it is put back only over a live file that `restoredFileUnusable`
 * condemns (a typed outcome or an integrity check that answers "damaged"), and only when the key opens the copy and it
 * is not empty. Any other failure leaves both files in place and the next open decides again; a key that opens neither
 * file reads as key-lost. With no copy, a key that is wrong reads as key-lost at once.
 */
async function openInstead(files: DatabaseFiles, e: unknown): Promise<Outcome> {
  const failed = (copyStays: boolean): Outcome => ({ history: wrongKeyOrFailed(e), copyStays });
  if (!files.exists(REPLACED_DB)) return failed(false);
  if (!(await restoredFileUnusable(e))) return failed(true);
  // A file from a newer app is not damaged, so the owner is not told that it is.
  const afterDamage = !(e instanceof NewerSchemaError);
  const copy = await judgeCopy();
  if (copy === "history" || copy === "damaged") {
    warnClass("restore", "put-back", e);
    return openPutBack(files, afterDamage);
  }
  if (copy === "cannotOpen" && !(e instanceof NotADatabaseError)) {
    // The live file failed for a reason other than the key, and the copy needs another key:
    // no open can read the copy, so only the live file is worth keeping.
    warnClass("restore", "drop-unreadable-copy", e);
    discardReplacedCopy(files);
    return failed(false);
  }
  // A key that opens neither is key-lost, what could not be checked is decided again next open, and an empty copy in
  // the place of a history that does not open would hide that from the owner.
  return failed(true);
}

/**
 * With `afterDamage` the owner has to hear of it, once the copy has opened. The copy is told so before it moves, since a
 * process that is killed on the way must not leave the owner without a word, and again when that did not work.
 */
async function openPutBack(files: DatabaseFiles, afterDamage: boolean): Promise<Outcome> {
  const tell = (db: SqlDriver) => setMark(db, "olderHistoryIsBack");
  const failed = (e: unknown) => {
    warnClass("restore", "notice", e);
    return "failed";
  };
  const told = afterDamage && (await withCopy(tell).catch(failed));
  putBackReplacedCopy(files);
  const history = await openLive().catch(wrongKeyOrFailed);
  if (afterDamage && history.kind === "ready") {
    history.restoreNotice = "olderHistoryIsBack";
    if (told === "failed") await tell(history.db).catch(failed);
  }
  return { history, copyStays: false };
}

/** A key that is wrong reads as key-lost; any other failure stays one. */
const wrongKeyOrFailed = (e: unknown): Outcome["history"] =>
  e instanceof NotADatabaseError ? { kind: "keyLost" } : { kind: "failed", error: e };

/**
 * Finishes what a restore left unfinished, now that the live file is open: its mark, or a replaced copy beside it, says
 * that there is something. Damage in pages the open and the migration never read shows only later, so the file is
 * checked in full. A check with no verdict leaves everything for the next open.
 *
 * The copy is deleted only for a file that carries the mark and is intact. A file without it can be one that a start made
 * because it did not find the copy, and then the copy is the history. So the copy comes back when the live file is
 * empty, and when it is damaged, but only a copy that is intact and holds something. In every other case both files stay
 * and the live one goes on. What cannot be opened, or holds nothing, is no history and is deleted.
 */
async function settle(files: DatabaseFiles, history: ReadyHistory): Promise<Outcome> {
  const { db } = history;
  const mark = await markOf(db);
  const restored = mark === "restored";
  if (mark !== null && !restored) history.restoreNotice = mark;
  // Missed here, a copy beside an empty file would be left for good with the first walk that is stored in that.
  let copyStays = isThere(files, REPLACED_DB);
  if (!restored && !copyStays) return { history, copyStays };

  const live = await checkLiveFile();
  if (live === "intact" && restored) {
    // A restore that was killed, had no verdict, or was reported as failed: the log is the only trace of it.
    warnClass("restore", "kept-after-check", null);
    // Not asked whether there is a copy: the look that found none may be the wrong one.
    return (await finish(true, null)) ? { history, copyStays: false } : left();
  }
  const damaged = live === "damaged";
  if (damaged || (live === "intact" && (await isEmpty(db)))) {
    const copy = copyStays ? await judgeCopy() : "none";
    if (copy === "history") {
      warnClass("restore", damaged ? "put-back-after-integrity-check" : "put-back", null);
      // The open connection is cached by createDatabase, so the put-back needs it closed to be reopened.
      await db.close();
      return openPutBack(files, damaged);
    }
    if (restored && copy !== "unknown") {
      warnClass("restore", "kept-although-damaged", null);
      if (copy === "cannotOpen") warnClass("restore", "drop-unreadable-copy", null);
      history.restoreNotice = "damagedFileKept";
      await finish(copy === "cannotOpen" || copy === "empty", "damagedFileKept");
    } else if (copy === "empty") {
      await finish(true, mark);
    }
  }
  return left();

  function left(): Outcome {
    history.provisional = true;
    return { history, copyStays };
  }

  /** False when it did not get to the end: the next open finds what is left and does it again. */
  async function finish(dropCopy: boolean, next: Mark | null): Promise<boolean> {
    try {
      if (dropCopy) {
        discardReplacedCopy(files);
        copyStays = false;
      }
      if (next !== mark) await setMark(db, next);
      return true;
    } catch (e) {
      warnClass("restore", "clean-up", e);
      return false;
    }
  }
}

/**
 * What a restore starts from: everything an earlier one left is settled, and nothing is open. Rejects when a file could
 * not be looked for, moved or deleted; a history that does not open is no reason not to restore one.
 */
export async function prepareRestore(): Promise<MakesRoom> {
  const { history, copyStays } = await openAndSettle();
  if (history.kind === "ready") await history.db.close();
  if (!copyStays) return "nothing";
  // A start keeps both, since the live file may open one day. A restore can keep one, and only the copy opens today.
  return history.kind === "failed" && (await judgeCopy()) === "history" ? "live" : "copy";
}

/**
 * Closes the open database and forgets it; the next `createDatabase` opens from the file, and settles what it finds
 * there. Only a restore closes it.
 */
export async function closeDatabase(): Promise<void> {
  const pending = opened;
  opened = undefined;
  const history = await pending?.catch(() => undefined);
  if (history?.kind === "ready") await history.db.close();
}

/**
 * The restored file that is open was checked and no older file is left: its mark goes, and what is stored in it from
 * now on is there for good.
 */
export async function settleRestored(): Promise<void> {
  const history = await opened;
  if (history?.kind !== "ready") return;
  await setMark(history.db, null);
  history.provisional = false;
}

/** The owner has read what `restoreNotice` says. Until then every start says it, so it is said twice rather than never. */
export async function restoreNoticeRead(): Promise<void> {
  await historyGate.shared(async () => {
    const history = await opened;
    // A restore since then has put another file here.
    if (history?.kind !== "ready" || history.restoreNotice === undefined) return;
    delete history.restoreNotice;
    try {
      // A transaction has its own connection. SQLCipher gives one up for good at the first damaged page that it reads, and
      // the list of walks may have come upon such a page before the owner has read this.
      await history.db.transaction((tx) => setMark(tx, null));
    } catch (e) {
      warnClass("restore", "notice", e);
    }
  });
}
