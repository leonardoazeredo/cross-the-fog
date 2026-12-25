import type { AttachedBackup, SqlDriver } from "../db/driver.js";
import type { DatabaseKeyHex } from "../db/keyHex.js";
import { keyIsLostOrUnreadable } from "../db/keyState.js";
import { warnClass } from "../flows/warn.js";
import type { KeyState } from "../platform/platformModule.js";
import { setMark } from "./restoredMark.js";

// The native DATABASE_FILES (Keys.kt) lists LIVE_DB and REPLACED_DB. RESTORING_DB is not in it: a
// restore deletes and rebuilds it, so no state worth guarding ever lives there.
export const LIVE_DB = "crossfog.db";
export const RESTORING_DB = "crossfog.restoring.db";
export const REPLACED_DB = "crossfog.replaced.db";

/** The SQLite directory, by file name. A database may have `-wal` and `-shm` sidecars next to it. */
export interface DatabaseFiles {
  pathOf(name: string): string;
  /** Also false when the look itself fails: a "yes" is a fact, a "no" is none. */
  exists(name: string): boolean;
  /** Nothing to do when the file is not there; throws when it still is. */
  remove(name: string): void;
  /**
   * Moves the whole file, or throws and changes nothing: also when `from` is not there, and when `to` is. That last look
   * is the platform's own (Java's `Files.move`), and a file that it misses would be replaced.
   */
  move(from: string, to: string): void;
}

const WAL = "-wal";
const SIDECARS = [WAL, "-shm"];

// The sidecars first: a process killed in between must not leave a log that a later file would take for its own.
function removeWithSidecars(files: DatabaseFiles, name: string): void {
  for (const s of SIDECARS) files.remove(name + s);
  files.remove(name);
}

/** For the places where a wrong "no" would cost a file its place or its log: a "no" is asked for again. */
export const isThere = (files: DatabaseFiles, name: string) =>
  files.exists(name) || files.exists(name);

/**
 * Moves a file by trying to, since a look that finds nothing does not mean that nothing is there. False when there was
 * no such file: the move failed, and then no look found it.
 */
function moveIfThere(files: DatabaseFiles, from: string, to: string): boolean {
  try {
    files.move(from, to);
    return true;
  } catch (e) {
    if (isThere(files, from)) throw e;
    return false;
  }
}

/**
 * Makes the old file live again where no file is; false when there is no old file. Its log goes first: a log at the live
 * name with no live file is the old file's own (one that a swap had not moved yet, or that came back here before the
 * process was killed), so the two find each other again wherever this stops. `-shm` never moves, SQLite rebuilds it.
 */
function moveCopyBack(files: DatabaseFiles): boolean {
  const log = !files.exists(LIVE_DB + WAL) && moveIfThere(files, REPLACED_DB + WAL, LIVE_DB + WAL);
  try {
    return moveIfThere(files, REPLACED_DB, LIVE_DB);
  } catch (e) {
    // The move is refused where a live file is that no look found; it must not keep another file's log.
    if (log) files.move(LIVE_DB + WAL, REPLACED_DB + WAL);
    throw e;
  }
}

const notBack = () => new Error("the old file is not back");

/**
 * Puts back the old file when there is no live one, and removes a staged RESTORING_DB. Safe at any time but between the
 * moves of a swap, which run with no await between them: only a process that was killed there, or a rollback that
 * failed, leaves no live file. The replaced copy is not deleted here: with both files present the new one is unproven.
 */
export function recoverInterruptedReplace(files: DatabaseFiles): void {
  if (!isThere(files, LIVE_DB)) moveCopyBack(files);
  removeWithSidecars(files, RESTORING_DB);
}

/**
 * Makes the old file live again in place of the live one, which is deleted once a look has found the old one. Throws when
 * the old one is not live after it.
 */
export function putBackReplacedCopy(files: DatabaseFiles): void {
  if (!files.exists(REPLACED_DB)) throw notBack();
  removeWithSidecars(files, LIVE_DB);
  if (!moveCopyBack(files)) throw notBack();
}

/** Drops the old file once the new one is known to be sound. */
export function discardReplacedCopy(files: DatabaseFiles): void {
  removeWithSidecars(files, REPLACED_DB);
}

/**
 * Which file a swap deletes, since only one older file can be kept beside the new one. "live" when the copy may be the
 * only history and the live file is not (`prepareRestore` in `database.ts`). "copy" is for every other copy that was seen,
 * and does not say that anything has judged it. "nothing" when no copy was seen.
 */
export type MakesRoom = "live" | "copy" | "nothing";

export interface ReplaceDeps {
  files: DatabaseFiles;
  /** Nothing else touches the history database while `fn` runs. */
  exclusive<R>(fn: () => Promise<R>): Promise<R>;
  /** Closes the open database, if any, and forgets it so the next open starts from the file. */
  closeLive(): Promise<void>;
  /**
   * Settles what an earlier restore left, as every start does, and leaves nothing open. Rejects when a file could not be
   * looked for, moved or deleted, and not when the history does not open.
   */
  prepare(): Promise<MakesRoom>;
  /**
   * Opens and migrates the database at `LIVE_DB`; rejects when it cannot be used. With `swappedIn` the file is the one
   * this restore has just moved in, and the open decides nothing about the old one beside it: `verifyLive` comes next.
   */
  reopen(swappedIn?: "swappedIn"): Promise<void>;
  /**
   * The device key, as hex; rejects with the key-lost error when it cannot be read (only `keyState`
   * says whether it may be replaced), or with the key-unavailable error when the read failed otherwise.
   */
  databaseKeyHex(): Promise<DatabaseKeyHex>;
  /** The native key state; only `lost` and `unreadable` let `replaceLostDatabaseKey` keep a new key. */
  keyState(): Promise<KeyState>;
  /** A new random device key as hex; nothing is kept until `replaceLostDatabaseKey`. */
  newDatabaseKeyHex(): DatabaseKeyHex;
  /** Keeps `keyHex` as the device key in place of a lost or unreadable one. */
  replaceLostDatabaseKey(keyHex: DatabaseKeyHex): Promise<void>;
  isKeyLost(e: unknown): boolean;
  /** Opens a database file in the SQLite directory with the device key. */
  openFile(name: string, keyHex: DatabaseKeyHex): Promise<SqlDriver>;
  /**
   * The database's own verdict on the live file after it reopened, a full read of it: damage in pages the
   * open and the migration never touch shows only once the old file is gone. "unknown" when the check
   * cannot run.
   */
  verifyLive(): Promise<"intact" | "damaged" | "unknown">;
  /** Clears the mark of the open restored file: it was checked, and nothing is left to go back to. */
  settle(): Promise<void>;
}

/**
 * What one swap has done so far, each noted directly after it returned. What this run moved is undone by the moves, never
 * by a look.
 */
interface SwapMoves {
  /** The old file is at REPLACED_DB. */
  setAside: boolean;
  /** The new file is at LIVE_DB. */
  movedIn: boolean;
}

/** The key a restore builds with: the device's own, or a new one that replaces a lost one after the swap. */
type DeviceKey =
  | { kind: "existing"; hex: DatabaseKeyHex }
  | { kind: "replacement"; hex: DatabaseKeyHex };

async function count(db: { all<T>(sql: string): Promise<T[]> }, table: string): Promise<number> {
  const [row] = await db.all<{ n: number }>(`SELECT count(*) AS n FROM ${table}`);
  return row?.n ?? 0;
}

/**
 * Makes the opened backup the history database: a new file keyed with the device key, checked against the backup, then
 * swapped in. The old file is kept until the new one was opened and checked, so a failure before the swap, during it, or
 * when the new file does not open or is damaged, leaves the phone as it was (except once a lost or unreadable key is
 * replaced, below). What this run did is undone by what it did: an old file it set aside is live again; with none set
 * aside, a file it moved in is removed, since the next start must not take the file of a restore that was reported as
 * failed for the history; and a live file it did not move is not touched. Where an earlier restore was left unfinished,
 * the old file can be the copy beside the live one, and then the live one goes when the new one comes in (`MakesRoom`).
 *
 * It begins as a start does: with no live file the old one is moved back first, and a restore that cannot do that ends
 * there. The new file is marked as restored (`restoredMark.ts`) from its build until it is checked and the old file is
 * gone, so the next open can finish what a killed process or a failed step left.
 *
 * The error thrown is always the one that ended the restore. A clean-up that fails after it is logged, and the files stay
 * as they are for the next open. A restored file that is sound is not reported as failed when the old one cannot be
 * deleted: that is logged too, and the next open tries again.
 *
 * When the device key was lost or is unreadable for good, the new file is built with a new key that
 * is kept only after the swap, so a restore that fails before then leaves the old key as well as
 * the old file (a failure inside `replaceLostDatabaseKey` may leave no usable key; the native
 * `Keys` says how it reads). A failure after the key is kept leaves the new file live and drops
 * the old one, which neither key can open, so the next open may still succeed. A process killed
 * after the swap and before the key is kept leaves the key lost or unreadable beside a live file
 * nothing can read, which a second restore replaces.
 */
export function createDatabaseReplacer(
  deps: ReplaceDeps,
): (backup: AttachedBackup) => Promise<void> {
  const { files } = deps;

  async function deviceKey(): Promise<DeviceKey> {
    try {
      return { kind: "existing", hex: await deps.databaseKeyHex() };
    } catch (e) {
      if (!deps.isKeyLost(e)) throw e;
      // Only a key in the native `lost` state (one of alias and key file gone) or `unreadable` state
      // (both there, unwrapping fails for good) is replaced: the current file cannot be read by
      // anyone, so a new key costs nothing more. A key that failed in a way that may pass (`existing`)
      // is not replaced, so a file built for a new one would be thrown away after the swap.
      // The state call's own failure rides along, so a broken call is not read as a key that exists: as the cause
      // when the key error has none, else on `keyStateError`, so the key error's own cause is never overwritten.
      const state = await deps.keyState().catch((stateError: unknown) => {
        const keyError = e instanceof Error ? e : new Error("the database key is lost");
        throw Object.assign(
          keyError,
          keyError.cause === undefined ? { cause: stateError } : { keyStateError: stateError },
        );
      });
      if (!keyIsLostOrUnreadable(state)) throw e;
      return { kind: "replacement", hex: deps.newDatabaseKeyHex() };
    }
  }

  async function build(backup: AttachedBackup, keyHex: DatabaseKeyHex): Promise<void> {
    removeWithSidecars(files, RESTORING_DB);
    await backup.exportTo(files.pathOf(RESTORING_DB), `x'${keyHex}'`);
    const built = await deps.openFile(RESTORING_DB, keyHex);
    try {
      const [{ user_version: version } = { user_version: -1 }] = await built.all<{
        user_version: number;
      }>("PRAGMA user_version");
      const [{ user_version: expected } = { user_version: -2 }] = await backup.all<{
        user_version: number;
      }>("PRAGMA backup.user_version");
      const same =
        version === expected &&
        (await count(built, "activities")) === (await count(backup, "backup.activities")) &&
        (await count(built, "routes")) === (await count(backup, "backup.routes"));
      if (!same) throw new Error("the restored database does not match the backup");
      // Blobs hold the import and the settings only inside a backup; the live database keeps none.
      await built.run("DELETE FROM blobs");
      await setMark(built, "restored");
      // The DELETE only frees the blob pages; without VACUUM the file keeps the import zip in them
      // and stays the backup's size. VACUUM writes a second copy of the file meanwhile, which the
      // restore's space check allows for.
      await built.exec("VACUUM");
    } finally {
      await built.close();
    }
    // The delete may have left a journal behind; a file moved without it would lose the change.
    for (const s of SIDECARS)
      if (files.exists(RESTORING_DB + s)) throw new Error("journal left behind");
  }

  function swap(moves: SwapMoves, makesRoom: MakesRoom): void {
    if (makesRoom === "live") {
      removeWithSidecars(files, LIVE_DB);
      moves.setAside = true;
    } else {
      // A copy that was not seen is not deleted: it may be the only history, and the move below is refused by it.
      if (makesRoom === "copy") removeWithSidecars(files, REPLACED_DB);
      moves.setAside = moveIfThere(files, LIVE_DB, REPLACED_DB);
      // The move is refused where a copy is, so sidecars at this name belong to no file.
      if (moves.setAside) for (const s of SIDECARS) files.remove(REPLACED_DB + s);
      // The log goes with its file, and before the new file comes in, which would take it for its own.
      moveIfThere(files, LIVE_DB + WAL, REPLACED_DB + WAL);
    }
    files.move(RESTORING_DB, LIVE_DB);
    moves.movedIn = true;
  }

  function rollback(moves: SwapMoves): void {
    if (moves.movedIn) {
      // The new file's own logs go before it does: with no live file a log here is the old file's.
      for (const s of SIDECARS) files.remove(LIVE_DB + s);
      files.move(LIVE_DB, RESTORING_DB);
    }
    if (moves.setAside && !moveCopyBack(files)) throw notBack();
    removeWithSidecars(files, RESTORING_DB);
  }

  /** Opens what is live after a restore that failed, or leaves nothing open so that the next caller looks anew. */
  async function reopenOrForget(): Promise<void> {
    try {
      await deps.reopen();
    } catch (e) {
      warnClass("restore", "reopen", e);
      // An open that answered "key lost" is kept and handed to every later caller until it is closed.
      await deps.closeLive().catch(() => undefined);
    }
  }

  /**
   * Cleans up after `first`, opens what is live then, and throws `first`. A clean-up that fails leaves nothing open: the
   * files are as an unfinished restore leaves them, and the next caller's open settles that before it hands them out.
   */
  async function failWith(first: unknown, cleanUp: () => void | Promise<void>): Promise<never> {
    try {
      await cleanUp();
    } catch (e) {
      warnClass("restore", "clean-up", e);
      throw first;
    }
    await reopenOrForget();
    throw first;
  }

  return (backup) =>
    deps.exclusive(async () => {
      await deps.closeLive();
      let key: DeviceKey;
      let makesRoom: MakesRoom;
      try {
        makesRoom = await deps.prepare();
        key = await deviceKey();
        await build(backup, key.hex);
      } catch (e) {
        return failWith(e, () => removeWithSidecars(files, RESTORING_DB));
      }
      let keyKept = false;
      const moves: SwapMoves = { setAside: false, movedIn: false };
      const undo = async () => {
        // First, so no connection is on a file that moves, and the open after it starts from the file.
        await deps.closeLive();
        // Neither key opens the old file once the new one is kept, so the new file is the only one
        // worth keeping.
        if (keyKept) discardReplacedCopy(files);
        else rollback(moves);
      };
      try {
        swap(moves, makesRoom);
        // Kept before reopen, which reads the key from the device.
        if (key.kind === "replacement") {
          await deps.replaceLostDatabaseKey(key.hex);
          keyKept = true;
        }
        await deps.reopen("swappedIn");
      } catch (e) {
        return failWith(e, undo);
      }
      const verdict = await deps.verifyLive();
      const damaged = new Error("the restored database failed its integrity check");
      if (verdict === "damaged" && !keyKept) return failWith(damaged, undo);
      // With no verdict the old file stays beside the new one so the next open checks again, unless
      // its key is gone: then no open can read it and a later put-back would only trade the new file for
      // an unreadable one.
      try {
        if (verdict === "intact" || keyKept) discardReplacedCopy(files);
        if (verdict === "intact") await deps.settle();
      } catch (e) {
        // The restored file is live and sound all the same; its mark has the next open do this again.
        warnClass("restore", "clean-up", e);
      }
      // With a replacement key kept the old file cannot be opened, so the new one stays whatever it is.
      if (verdict === "damaged") throw damaged;
    });
}
