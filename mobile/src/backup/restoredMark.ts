import type { SqlTx } from "../db/driver.js";

// SQLite keeps this number in the file's header and gives it no meaning of its own. 0 is what every other file has.
const RESTORED = 0x43665263;

/**
 * Marks a file that a restore has built, until it was checked in full and nothing is left to go back to. The mark is in
 * the file and not beside it, so it moves with the file and no look for it can fail. `sqlcipher_export` does not copy
 * it, so no backup carries it, and `VACUUM` keeps it.
 */
export async function markRestored(db: SqlTx): Promise<void> {
  await db.exec(`PRAGMA application_id = ${RESTORED}`);
}

export async function hasRestoredMark(db: SqlTx): Promise<boolean> {
  const [row] = await db.all<{ application_id: number }>("PRAGMA application_id");
  return row?.application_id === RESTORED;
}

export async function clearRestoredMark(db: SqlTx): Promise<void> {
  await db.exec("PRAGMA application_id = 0");
}
