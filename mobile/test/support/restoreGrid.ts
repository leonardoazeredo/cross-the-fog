import { afterAll, describe, expect, it } from "vitest";
import { LIVE_DB, REPLACED_DB } from "../../src/backup/replace.js";
import type { Behaviour } from "./memoryPhone.js";
import {
  type Case,
  DAMAGED,
  everythingThatCanGoWrong,
  FAULTS,
  FINE,
  goingWrong,
  type Limit,
  NO_DATABASE,
  old,
  oldLog,
  printTotals,
  READABLE,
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
  /** The file that a restore of an earlier version has left. */
  today?: Behaviour;
  /** What its cases may give up besides `LOST_TEXT`. */
  limits?: Limit[];
  /** It goes the way of another phone, and has only the kills in the ordinary run. */
  likeAnother?: true;
};

/** On any phone with an old history that a start puts back. It costs no walk. */
const LOST_TEXT: Limit = "a text could not be written into the old copy twice";
const NOT_OPENED_TWICE: Limit = "the live file did not open twice while a restore began";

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
    old: { now: READABLE, later: READABLE },
    likeAnother: true,
  },
  "an empty file that a start made beside the copy": {
    disk: { [LIVE_DB]: made, [REPLACED_DB]: old() },
    notOpened: true,
    limits: [NOT_OPENED_TWICE],
  },
  "an empty file beside a copy in which nothing can be read": {
    disk: { [LIVE_DB]: made, [REPLACED_DB]: old() },
    notOpened: true,
    old: { now: DAMAGED, later: DAMAGED },
    limits: [NOT_OPENED_TWICE],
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
    old: { now: READABLE, later: READABLE },
    likeAnother: true,
  },
  "a file that the key does not open, and a history beside it that gives no answer at first": {
    disk: { [LIVE_DB]: old({ of: "strange", walks: [] }), [REPLACED_DB]: old() },
    old: { now: STUCK, later: FINE },
    limits: [NOT_OPENED_TWICE],
  },
  "a file that a restore of an earlier version left beside the old one": {
    disk: { [LIVE_DB]: old({ of: "today", walks: ["a walk of today"] }), [REPLACED_DB]: old() },
    limits: [NOT_OPENED_TWICE],
  },
  "a damaged file that a restore of an earlier version left beside the old one": {
    disk: { [LIVE_DB]: old({ of: "today", walks: ["a walk of today"] }), [REPLACED_DB]: old() },
    today: READABLE,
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
  afterAll(printTotals);
  describe.each(phones)("a restore on a phone with %s", (phone) => {
    const {
      notOpened,
      old: oldFile,
      today = FINE,
      limits = [],
      likeAnother,
      ...before
    }: Before = BEFORE[phone];
    const faults = likeAnother && FAULTS === 1 ? 0 : FAULTS;
    // Every limit takes two faults.
    const nothing = limits.length > 0 && faults > 1 ? "nothing but what a limit names" : "nothing";

    it.each(Object.keys(RESTORED))(
      `loses ${nothing}, with ${goingWrong(faults)}, when the restored file %s`,
      async (file) => {
        const restored = RESTORED[file]!;
        const later = { old: oldFile?.later ?? FINE, restored: restored.later, today };
        const {
          phones: left,
          wrong,
          givenUp,
        } = await everythingThatCanGoWrong({
          before,
          acts: [
            restore(
              "restored",
              { ...later, old: oldFile?.now ?? FINE, restored: restored.now },
              notOpened ? "did not open" : "went well",
            ),
            start(later),
          ],
          later,
          faults,
        });
        expect(wrong).toEqual({});
        expect([LOST_TEXT, ...limits]).toEqual(expect.arrayContaining(Object.keys(givenUp)));
        // Or the faults were not found, and nothing was tested.
        expect(left).toBeGreaterThan(10);
      },
      180_000,
    );
  });
}
