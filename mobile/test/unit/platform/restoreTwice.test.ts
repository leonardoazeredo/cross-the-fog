import { afterAll, beforeAll, describe, expect, it, vi } from "vitest";
import { LIVE_DB } from "../../../src/backup/replace.js";
import type { Behaviour } from "../../support/memoryPhone.js";
import {
  DAMAGED,
  everythingThatCanGoWrong,
  FAULTS_OF_TWO_RESTORES,
  FINE,
  goingWrong,
  LISTED,
  NO_DATABASE,
  old,
  printTotals,
  restore,
  UNCHECKED,
} from "../../support/restoreModel.js";

beforeAll(() => {
  vi.spyOn(console, "warn").mockImplementation(() => {});
});

afterAll(printTotals);

/** The first restored file, in the process of its restore and in the ones after it. */
const FIRST: Record<string, { now: Behaviour; later: Behaviour }> = {
  "was fine": { now: FINE, later: FINE },
  "was damaged": { now: DAMAGED, later: DAMAGED },
  "could not be checked": { now: UNCHECKED, later: FINE },
  "could not be checked and is damaged": { now: UNCHECKED, later: DAMAGED },
  "can never be checked": { now: UNCHECKED, later: UNCHECKED },
  "is no database once it is there": { now: NO_DATABASE, later: NO_DATABASE },
};
const SECOND: Record<string, Behaviour> = {
  "is damaged": DAMAGED,
  "cannot be checked and is damaged": UNCHECKED,
};

describe.each([
  ["sound", FINE],
  ["damaged in an index", LISTED],
  ["so damaged that nothing can be read", DAMAGED],
])("a second restore, over an old history that is %s", (_, oldFile) => {
  describe.each(Object.keys(FIRST))("and a first restored file that %s", (first) => {
    it.each(Object.keys(SECOND))(
      `loses nothing, with ${goingWrong(FAULTS_OF_TWO_RESTORES)} of each, when its own file %s`,
      async (second) => {
        const { now, later: restored } = FIRST[first]!;
        const later = { old: oldFile, restored, second: DAMAGED };
        const { phones, wrong, givenUp } = await everythingThatCanGoWrong({
          before: { disk: { [LIVE_DB]: old() } },
          acts: [
            restore("restored", { ...later, restored: now }),
            restore("second", { ...later, second: SECOND[second]! }, "in the test"),
          ],
          later,
          faults: FAULTS_OF_TWO_RESTORES,
        });
        expect(wrong).toEqual({});
        expect(givenUp).toEqual({});
        expect(phones).toBeGreaterThan(10);
      },
      180_000,
    );
  });
});
