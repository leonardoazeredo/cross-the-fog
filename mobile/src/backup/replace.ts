import type { AttachedBackup, SqlDriver } from "../db/driver.js";
import type { DatabaseKeyHex } from "../db/keyHex.js";
import { keyIsLostOrUnreadable } from "../db/keyState.js";
import type { KeyState } from "../platform/platformModule.js";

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
  /** Moves the whole file, or throws and changes nothing: also when `to` is there and when `from` is not. */
  move(from: string, to: string): void;
}

/** For the places where a wrong "no" would cost a file its place or its log: a "no" is asked for again. */
export const isThere = (files: DatabaseFiles, name: string) =>
  files.exists(name) || files.exists(name);

const SIDECARS = ["-wal", "-shm"];

function removeWithSidecars(files: DatabaseFiles, name: string): void {
  files.remove(name);
  for (const s of SIDECARS) files.remove(name + s);
}

/**
 * Puts back the old file when a swap left no live one, and removes a staged RESTORING_DB. Safe at
 * any time: swap() runs its moves with no await between them, so a running process never sees that
 * state; only a killed one, or a rollback that failed, leaves it.
 * The replaced copy is not deleted here: with both files present the new one is unproven.
 */
export function recoverInterruptedReplace(files: DatabaseFiles): void {
  if (!files.exists(LIVE_DB) && files.exists(REPLACED_DB)) {
    files.move(REPLACED_DB, LIVE_DB);
  }
  removeWithSidecars(files, RESTORING_DB);
}

/** Makes the old file live again, discarding the live one; otherwise it only removes a staged RESTORING_DB. */
export function putBackReplacedCopy(files: DatabaseFiles): void {
  if (files.exists(REPLACED_DB)) {
    removeWithSidecars(files, LIVE_DB);
    files.move(REPLACED_DB, LIVE_DB);
  }
  removeWithSidecars(files, RESTORING_DB);
}

/** Drops the old file once the new one has opened and migrated. */
export function discardReplacedCopy(files: DatabaseFiles): void {
  removeWithSidecars(files, REPLACED_DB);
}

export interface ReplaceDeps {
  files: DatabaseFiles;
  /** Nothing else touches the history database while `fn` runs. */
  exclusive<R>(fn: () => Promise<R>): Promise<R>;
  /** Closes the open database, if any, and forgets it so the next open starts from the file. */
  closeLive(): Promise<void>;
  /**
   * Called right after the swap, never before: a restore that fails earlier leaves the files as they were,
   * so a later open must still be able to put a replaced copy back.
   */
  markSwapped(): void;
  /** Opens and migrates the database at `LIVE_DB`; rejects when it cannot be used. */
  reopen(): Promise<void>;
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
}

/** The moves of one swap that returned. A rollback goes by them and never by a look at what is there. */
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
 * Makes the opened backup the history database: a new file keyed with the device key, checked
 * against the backup, then swapped in. The old file is kept until the new one opens, so a failure
 * before the swap, during it, or when the new file does not open or is damaged, leaves the phone as
 * it was (except once a lost or unreadable key is replaced, below). Only what this run did is undone:
 * an old file it set aside is live again; with none set aside, a file it moved in is removed, since the
 * next start must not take the file of a restore that was reported as failed for the history; and a live
 * file it did not move is not touched. A process killed between the two moves in swap() is undone by
 * `recoverInterruptedReplace`; killed after the second, the new file stays live and the next first open
 * decides.
 *
 * The error thrown is always the one that ended the restore. When the clean-up after it fails too, that
 * failure is on its `cleanUpError`, and the files stay as they are for the next open.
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

  function swap(moves: SwapMoves): void {
    // Asked before anything is deleted, so a look that throws leaves an older copy too.
    const found = files.exists(LIVE_DB);
    removeWithSidecars(files, REPLACED_DB);
    if (found) {
      files.move(LIVE_DB, REPLACED_DB);
      moves.setAside = true;
    }
    files.move(RESTORING_DB, LIVE_DB);
    moves.movedIn = true;
    // Only now: a live file that the look missed has made the move throw, and its log may hold rows.
    for (const s of SIDECARS) files.remove(LIVE_DB + s);
  }

  function rollback(moves: SwapMoves): void {
    if (moves.movedIn) {
      // Moved out of the way and not removed: a remove that wrongly finds no file would leave the new
      // one live, and the next start would drop the old one for it.
      files.move(LIVE_DB, RESTORING_DB);
      for (const s of SIDECARS) files.remove(LIVE_DB + s);
    } else if (moves.setAside) {
      // A move that failed can have left part of the new file.
      files.remove(LIVE_DB);
    }
    if (moves.setAside) files.move(REPLACED_DB, LIVE_DB);
    removeWithSidecars(files, RESTORING_DB);
    // A copy that is still there is from before this run, so it goes back only where no file is live.
    if (!moves.setAside && files.exists(REPLACED_DB) && !files.exists(LIVE_DB)) {
      files.move(REPLACED_DB, LIVE_DB);
    }
  }

  /**
   * Runs the clean-up after `first`. When it throws, `first` is thrown with that failure on it, and the
   * caller does not reopen: the old file can still be set aside with none live, and an open that misses it
   * would create an empty history beside it, which the next start could keep, dropping the old one.
   */
  async function cleanUpAfter(first: unknown, cleanUp: () => void | Promise<void>): Promise<void> {
    try {
      await cleanUp();
    } catch (cleanUpError) {
      throw first instanceof Error ? Object.assign(first, { cleanUpError }) : first;
    }
  }

  return (backup) =>
    deps.exclusive(async () => {
      await deps.closeLive();
      let key: DeviceKey;
      try {
        key = await deviceKey();
        await build(backup, key.hex);
      } catch (e) {
        await cleanUpAfter(e, () => removeWithSidecars(files, RESTORING_DB));
        await deps.reopen().catch(() => undefined);
        throw e;
      }
      let keyKept = false;
      const moves: SwapMoves = { setAside: false, movedIn: false };
      try {
        swap(moves);
        deps.markSwapped();
        // Kept before reopen, which reads the key from the device.
        if (key.kind === "replacement") {
          await deps.replaceLostDatabaseKey(key.hex);
          keyKept = true;
        }
        await deps.reopen();
      } catch (e) {
        await cleanUpAfter(e, async () => {
          // An open that answered "key lost" is kept and handed to every later one until it is closed.
          await deps.closeLive();
          // Neither key opens the old file once the new one is kept, so the new file is the only one
          // worth keeping.
          if (keyKept) discardReplacedCopy(files);
          else rollback(moves);
        });
        await deps.reopen().catch(() => undefined);
        throw e;
      }
      const verdict = await deps.verifyLive();
      if (verdict === "damaged") {
        const damaged = new Error("the restored database failed its integrity check");
        await cleanUpAfter(damaged, async () => {
          // With a replacement key kept the old file cannot be opened, so the new one stays whatever it is.
          if (keyKept) return discardReplacedCopy(files);
          await deps.closeLive();
          rollback(moves);
        });
        if (!keyKept) await deps.reopen().catch(() => undefined);
        throw damaged;
      }
      // With no verdict the old file stays beside the new one so the next first open checks again, unless
      // its key is gone: then no open can read it and a later put-back would only trade the new file for
      // an unreadable one.
      if (verdict === "intact" || keyKept) discardReplacedCopy(files);
    });
}
