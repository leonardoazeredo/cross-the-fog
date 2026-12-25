import type { SqlTx } from "../db/driver.js";

// SQLite keeps this number in the file's header and gives it no meaning of its own. 0 is what every other file has.
const NUMBERS = {
  /** A restore has built the file, and it was not checked in full yet or an older one is still beside it. */
  restored: 0x43665263,
  /** The file came back in place of a restored one that was damaged, and the owner has not read that yet. */
  olderHistoryIsBack: 0x43665264,
  /** A restored file that is damaged and stays, and the owner has not read that yet. */
  damagedFileKept: 0x43665265,
  /** The same file once the owner has read that. It still gives way to an older one. */
  damagedFileSeen: 0x43665267,
  /** It was empty beside an older file that gave no answer, and takes walks until that one does. */
  standsIn: 0x43665266,
} as const;

/**
 * What a history file says about its restore. It is in the file and not beside it, so it moves with the file and no look
 * for it can fail. `sqlcipher_export` does not copy it, so no backup carries it, and `VACUUM` keeps it.
 */
export type Mark = keyof typeof NUMBERS;

/** What the owner has to read about a restored file that a start found damaged. */
export type RestoreNotice = Exclude<Mark, "restored" | "damagedFileSeen" | "standsIn">;

export async function setMark(db: SqlTx, mark: Mark | null): Promise<void> {
  await db.exec(`PRAGMA application_id = ${mark === null ? 0 : NUMBERS[mark]}`);
}

export async function markOf(db: SqlTx): Promise<Mark | null> {
  const [row] = await db.all<{ application_id: number }>("PRAGMA application_id");
  const marks = Object.keys(NUMBERS) as Mark[];
  return marks.find((mark) => NUMBERS[mark] === row?.application_id) ?? null;
}
