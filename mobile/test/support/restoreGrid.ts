import { describe, expect, it } from "vitest";
import { LIVE_DB, REPLACED_DB } from "../../src/backup/replace.js";
import type { Behaviour } from "./memoryPhone.js";
import {
  type Case,
  COUNTS,
  DAMAGED,
  everythingThatCanGoWrong,
  FINE,
  NO_DATABASE,
  old,
  oldLog,
  restore,
  STUCK,
  start,
  UNCHECKED,
  WAL,
} from "./restoreModel.js";

type Before = Case["before"] & {
  /** The start before the restore did not get as far as to open the history. */
  notOpened?: true;
  /** The old file in the process of the restore, and in the ones after it. */
  old?: { now: Behaviour; later: Behaviour };
};

const made = old({ of: "made", walks: [] });
const stuck = old({ of: "stuck", walks: [] });

const BEFORE = {
  "a history": { disk: { [LIVE_DB]: old() } },
  "no history": { disk: {} },
  "only the replaced copy": { disk: { [REPLACED_DB]: old() }, notOpened: true },
  "only the replaced copy, its log at the live name": {
    disk: { [REPLACED_DB]: old(), [WAL(LIVE_DB)]: oldLog },
    notOpened: true,
  },
  "only the replaced copy and its log": {
    disk: { [REPLACED_DB]: old(), [WAL(REPLACED_DB)]: oldLog },
    notOpened: true,
  },
  "a history with a log, which did not open": {
    disk: { [LIVE_DB]: old(), [WAL(LIVE_DB)]: oldLog },
    notOpened: true,
    old: { now: { ...FINE, opens: false }, later: FINE },
  },
  "a history with a damaged page": {
    disk: { [LIVE_DB]: old() },
    old: { now: COUNTS, later: COUNTS },
  },
  "an empty file that a start made beside the copy": {
    disk: { [LIVE_DB]: made, [REPLACED_DB]: old() },
    notOpened: true,
  },
  "a file that never opens, and the history beside it": {
    disk: {
      [LIVE_DB]: stuck,
      [REPLACED_DB]: old(),
      [WAL(REPLACED_DB)]: oldLog,
    },
  },
  "a file that never opens, and a history with a damaged page beside it": {
    disk: { [LIVE_DB]: stuck, [REPLACED_DB]: old() },
    old: { now: COUNTS, later: COUNTS },
  },
  "a file that the key does not open, and a history beside it that gives no answer at first": {
    disk: { [LIVE_DB]: old({ of: "strange", walks: [] }), [REPLACED_DB]: old() },
    old: { now: STUCK, later: FINE },
  },
  "a file that a restore of an earlier version left beside the old one": {
    disk: { [LIVE_DB]: old({ of: "today", walks: ["a walk of today"] }), [REPLACED_DB]: old() },
  },
  "a history whose key is lost": { disk: { [LIVE_DB]: old({ key: "11".repeat(32) }) }, key: null },
} satisfies Record<string, Before>;

/** The restored file, in the process of the restore and in the ones after it. */
const RESTORED: Record<string, { now: Behaviour; later: Behaviour }> = {
  "is fine": { now: FINE, later: FINE },
  "is damaged": { now: DAMAGED, later: DAMAGED },
  "does not open at first": { now: STUCK, later: FINE },
  "never opens": {
    now: { opens: false, verdict: "damaged" },
    later: { opens: false, verdict: "damaged" },
  },
  "never opens, and cannot be checked": { now: STUCK, later: STUCK },
  "is no database once it is there": { now: NO_DATABASE, later: NO_DATABASE },
  "cannot be checked at first": { now: UNCHECKED, later: FINE },
  "cannot be checked at first and is damaged": { now: UNCHECKED, later: DAMAGED },
  "opens, and can never be checked": { now: UNCHECKED, later: UNCHECKED },
};

/** A restore and the start after it, on each of these phones and with each kind of restored file. In slices, so that they run beside each other. */
export function describeRestoresOn(phones: Array<keyof typeof BEFORE>): void {
  describe.each(phones)("a restore on a phone with %s", (phone) => {
    const { notOpened, old: oldFile, ...before }: Before = BEFORE[phone];

    it.each(Object.keys(RESTORED))(
      "loses nothing, with a kill or up to two faults at any step, when the restored file %s",
      async (file) => {
        const restored = RESTORED[file]!;
        const later = { old: oldFile?.later ?? FINE, restored: restored.later };
        const { phones: left, wrong } = await everythingThatCanGoWrong({
          before,
          acts: [
            restore(
              "restored",
              { old: oldFile?.now ?? FINE, restored: restored.now },
              notOpened ? "did not open" : "went well",
            ),
            start(later),
          ],
          later,
          faults: 2,
        });
        expect(wrong).toEqual({});
        // Or the faults were not found, and nothing was tested.
        expect(left).toBeGreaterThan(10);
      },
      180_000,
    );
  });
}
