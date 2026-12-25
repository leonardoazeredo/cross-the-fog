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
import { type Mark, markOf, type RestoreNotice, setMark } from "../backup/restoredMark.js";
import { NotADatabaseError, type SqlTx } from "../db/driver.js";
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
  KeyUnavailableError,
  keyPresence,
  keyState,
  resetKeys,
} from "./platformModule.js";

let opened: Promise<HistoryDatabase> | undefined;
/** The history that is open now, for a question that cannot wait. */
let ready: ReadyHistory | undefined;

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
 * Whether there is a history to go back to in the copy: "history" when a walk or a route was read, damaged or not, since
 * SQLCipher verifies every page that it reads. A restore on a new phone sets an empty file aside; that is "empty" only
 * when it is intact as well, since then it is deleted. Every other answer is the check's.
 */
async function judgeCopy(): Promise<"history" | "empty" | Verdict | "cannotOpen"> {
  let empty = false;
  try {
    empty = await twice(() => isEmpty(withCopy));
    if (!empty) return "history";
  } catch (e) {
    warnClass("restore", "copy-count", e);
  }
  const verdict = await checkReplacedCopy();
  return empty && verdict === "intact" ? "empty" : verdict;
}

/** For the places where one failed call would cost a file or a text: it is made once more. */
const twice = <R>(fn: () => Promise<R>): Promise<R> => fn().catch(fn);

/** Runs `fn` on the copy, on a new connection each time. */
async function withCopy<R>(fn: (copy: SqlTx) => Promise<R>): Promise<R> {
  const keyHex = await getDatabaseKeyHex();
  const copy = await createExpoSqliteDriver({ name: REPLACED_DB, keyHex, newConnection: true });
  try {
    return await fn(copy);
  } finally {
    // What was read or written stays so, and the log goes where the file goes.
    await copy.close().catch((e: unknown) => warnClass("restore", "copy-close", e));
  }
}

const tell = (db: SqlTx) => setMark(db, "olderHistoryIsBack");

/**
 * Writes into the copy that it is back, for the owner to read. It is done before the copy moves, since a process that is
 * killed on the way must not leave the owner without a word. False when it cannot be written: a full phone may stay full,
 * and a lost text is less than a history that does not come back.
 */
async function tellCopy(): Promise<boolean> {
  try {
    await twice(() => withCopy(tell));
    return true;
  } catch (e) {
    warnClass("restore", "notice", e);
    return false;
  }
}

const hasNoRow = (firstRowOf: (table: string) => string) => async (db: SqlTx) => {
  for (const table of ["activities", "routes"]) {
    if ((await db.all(firstRowOf(table))).length > 0) return false;
  }
  return true;
};

/**
 * Whether there is neither a walk nor a route. It is asked of the tables, and when that fails of the indexes of their ids.
 * The two share no page, so a damaged one does not hide a history whose walks can still be listed. Each way has a new
 * connection, since SQLCipher gives one up for good at the first damaged page that it reads. Rejects when neither way
 * gives an answer: that a file is empty is never taken from a failure.
 */
const isEmpty = (onNewConnection: <R>(fn: (db: SqlTx) => Promise<R>) => Promise<R>) =>
  onNewConnection(hasNoRow((table) => `SELECT 1 FROM ${table} NOT INDEXED LIMIT 1`)).catch(() =>
    onNewConnection(hasNoRow((table) => `SELECT id FROM ${table} ORDER BY id LIMIT 1`)),
  );

/** Store calls run shared; a restore runs exclusive, so none is midway through the file it swaps. */
export const historyGate = createGate();

/** How an open ended. A failure to open is told apart from a rejection, which says that a file could not be handled. */
interface Outcome {
  history: HistoryDatabase | { kind: "failed"; error: unknown };
  /** A replaced copy was seen and stays beside the live file. */
  copyStays: boolean;
  /**
   * What is known of the live file beside a copy; nothing when it did not open and may open one day. "onlyHere": it holds
   * something and has no mark, so that may be nowhere else. "restored": it is in the backup too, also when it is damaged
   * and the owner has read that. "standsIn": it was empty, and what came since is in the staging area. "unusable": this
   * app can never open it.
   */
  live?: "onlyHere" | "restored" | "standsIn" | "unusable" | undefined;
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
    if (history.kind === "ready") ready = history;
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
  const failed = (copyStays: boolean, live?: "unusable"): Outcome => ({
    history: wrongKeyOrFailed(e),
    copyStays,
    live,
  });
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
  return failed(true, afterDamage ? "unusable" : undefined);
}

/** With `afterDamage` the owner has to hear of it, once the copy has opened. */
async function openPutBack(files: DatabaseFiles, afterDamage: boolean): Promise<Outcome> {
  const told = !afterDamage || (await tellCopy());
  putBackReplacedCopy(files);
  const history = await openLive().catch(wrongKeyOrFailed);
  if (afterDamage && history.kind === "ready") {
    history.restoreNotice = "olderHistoryIsBack";
    if (!told) await tell(history.db).catch((e: unknown) => warnClass("restore", "notice", e));
  }
  return { history, copyStays: false };
}

/** A key that is wrong reads as key-lost; any other failure stays one. */
const wrongKeyOrFailed = (e: unknown): Outcome["history"] =>
  e instanceof NotADatabaseError ? { kind: "keyLost" } : { kind: "failed", error: e };

/**
 * Finishes what a restore left unfinished, now that the live file is open: its mark, or a replaced copy beside it, says
 * that there is something. A file that a start made because it did not find the copy is empty and has no mark, and then
 * the copy is the history, whatever a check says of the empty file. When the copy gives no answer, the file is marked as
 * one that stands in: walks are stored in it and stay in the staging area as well, so it gives way to the copy at the
 * first open that gets the answer, whatever it holds by then. A file that cannot be marked is not opened for anyone.
 *
 * Any other file is checked in full, since damage in pages the open and the migration never read shows only later; with
 * no verdict everything stays for the next open. A restored file that is damaged gives way to the copy. A damaged file
 * without a mark may hold walks that are nowhere else, so only an intact copy comes back for it. In every other case both
 * files stay and the live one goes on.
 *
 * The copy is deleted when a file with the mark of a restore is intact, when it holds nothing itself, and when the key
 * does not open it beside a file with that mark.
 */
async function settle(files: DatabaseFiles, history: ReadyHistory): Promise<Outcome> {
  const { db } = history;
  const mark = await markOf(db);
  const restored = mark === "restored";
  const damagedKept = mark === "damagedFileKept" || mark === "damagedFileSeen";
  if (mark === "damagedFileKept" || mark === "olderHistoryIsBack") history.restoreNotice = mark;
  // Missed here, a copy beside an empty file would be left for good with the first walk that is stored in that.
  let copyStays = isThere(files, REPLACED_DB);
  let notCounted: { error: unknown } | undefined;
  const empty =
    mark === null &&
    copyStays &&
    // The app goes on with the main connection, so that one reads no page that may be damaged.
    (await isEmpty((fn) => db.transaction(fn)).catch((error: unknown) => {
      notCounted = { error };
      return false;
    }));
  if (mark === "standsIn" || empty) {
    const copy = copyStays ? await judgeCopy() : "none";
    if (copy === "history") return putBack("put-back", false);
    if (copy === "empty" || copy === "none") {
      if (await finish(copy === "empty", null)) return { history, copyStays };
    } else {
      warnClass("restore", "stands-in", null);
      try {
        if (mark === null) await twice(() => setMark(db, "standsIn"));
      } catch (error) {
        return nobodyGets(error, "standsIn");
      }
    }
    return left("standsIn");
  }
  if (!restored && !copyStays) return { history, copyStays };

  const live = await checkLiveFile();
  if (live === "intact" && restored) {
    // A restore that was killed, had no verdict, or was reported as failed: the log is the only trace of it.
    warnClass("restore", "kept-after-check", null);
    // Not asked whether there is a copy: the look that found none may be the wrong one.
    return (await finish(true, null)) ? { history, copyStays: false } : left("restored");
  }
  if (notCounted && live !== "damaged") return nobodyGets(notCounted.error);
  if (live === "damaged") {
    const copy = copyStays ? await judgeCopy() : "none";
    const fromRestore = restored || damagedKept;
    if (copy === "history" && (fromRestore || (await checkReplacedCopy()) === "intact")) {
      return putBack("put-back-after-integrity-check", true);
    }
    if (restored && copy !== "unknown" && copy !== "intact") {
      warnClass("restore", "kept-although-damaged", null);
      if (copy === "cannotOpen") warnClass("restore", "drop-unreadable-copy", null);
      history.restoreNotice = "damagedFileKept";
      await finish(copy === "cannotOpen" || copy === "empty", "damagedFileKept");
    } else if (copy === "empty") {
      warnClass("restore", "drop-empty-copy", null);
      await finish(true, mark);
    }
  }
  if (restored || damagedKept) return left("restored");
  return left(notCounted ? undefined : "onlyHere");

  async function putBack(what: string, afterDamage: boolean): Promise<Outcome> {
    warnClass("restore", what, null);
    // The open connection is cached by createDatabase, so the put-back needs it closed to be reopened.
    await db.close();
    return openPutBack(files, afterDamage);
  }

  /** Without a mark, a walk that is stored in an empty file would hide the copy for good. The next open asks again. */
  async function nobodyGets(error: unknown, live?: "standsIn"): Promise<Outcome> {
    await db.close();
    return { history: { kind: "failed", error }, copyStays, live };
  }

  function left(live: Outcome["live"]): Outcome {
    history.provisional = true;
    return { history, copyStays, live };
  }

  /** False when it did not get to the end: the next open finds what is left and does it again. */
  async function finish(dropCopy: boolean, next: Mark | null): Promise<boolean> {
    try {
      if (dropCopy) {
        discardReplacedCopy(files);
        copyStays = false;
      }
      if (next !== mark) await twice(() => setMark(db, next));
      return true;
    } catch (e) {
      warnClass("restore", "clean-up", e);
      return false;
    }
  }
}

/**
 * What a restore starts from: everything an earlier one left is settled, and nothing is open. Rejects when a file could
 * not be looked for, moved or deleted, or when the key that says which of two files makes room could not be read; a
 * history that does not open is no reason not to restore one.
 */
export async function prepareRestore(): Promise<MakesRoom> {
  let found = await openAndSettle();
  // One failed open, or one failed read of the key, is no reason to give a file up. A file that is known to be of no use
  // is not asked again: a call that fails then would leave nothing known of it.
  if (found.history.kind !== "ready" && found.copyStays && !found.live) {
    found = await openAndSettle();
  }
  const { history, copyStays, live } = found;
  if (history.kind === "ready") await history.db.close();
  if (!copyStays) return "nothing";
  // No file was opened, so nothing says which of the two makes room. The restore needs that key as well.
  if (history.kind === "failed" && history.error instanceof KeyUnavailableError) {
    throw history.error;
  }
  // A start keeps both, a restore can keep one. A copy that is a history makes room only for a live file that may be the
  // only one too, and a copy that gives no answer also for one of which nothing is known.
  if (live === "onlyHere") return "copy";
  const copy = await judgeCopy();
  if (copy === "empty" || copy === "cannotOpen") return "copy";
  if ((copy === "damaged" || copy === "unknown") && live === undefined) return "copy";
  warnClass("restore", "live-makes-room", history.kind === "failed" ? history.error : null);
  if (live !== "standsIn") await tellCopy();
  return "live";
}

/**
 * Closes the open database and forgets it; the next `createDatabase` opens from the file, and settles what it finds
 * there. Only a restore closes it.
 */
export async function closeDatabase(): Promise<void> {
  const pending = opened;
  opened = undefined;
  const history = await pending?.catch(() => undefined);
  ready = undefined;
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

/** Whether `notice` still is what the owner has to read. A restore since then has put another file here. */
export const restoreNoticeDue = (notice: RestoreNotice): boolean => ready?.restoreNotice === notice;

/**
 * The owner has read what `notice` says. Until then every start says it, so it is said twice rather than never. This waits
 * for a restore that is running, and the history may have something else to say after it.
 */
export async function restoreNoticeRead(notice: RestoreNotice): Promise<void> {
  await historyGate.shared(async () => {
    try {
      const history = await opened;
      // A restore since then has put another file here.
      if (history?.kind !== "ready" || history.restoreNotice !== notice) return;
      // The restore that this text asks for may fail, and an older history beside the damaged file must still be there then.
      const mark = notice === "damagedFileKept" ? "damagedFileSeen" : null;
      delete history.restoreNotice;
      // A transaction has its own connection. SQLCipher gives one up for good at the first damaged page that it reads, and
      // the list of walks may have come upon such a page before the owner has read this.
      await history.db.transaction((tx) => setMark(tx, mark));
    } catch (e) {
      warnClass("restore", "notice", e);
    }
  });
}
