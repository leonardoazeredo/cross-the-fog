import { beforeAll, describe, expect, it, vi } from "vitest";
import { LIVE_DB, REPLACED_DB } from "../../../src/backup/replace.js";
import type { Behaviour } from "../../support/memoryPhone.js";
import {
  COUNTS,
  DAMAGED,
  everythingThatCanGoWrong,
  FINE,
  NO_DATABASE,
  old,
  restore,
  STUCK,
  start,
  UNCHECKED,
} from "../../support/restoreModel.js";

beforeAll(() => {
  vi.spyOn(console, "warn").mockImplementation(() => {});
});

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
  ["damaged", COUNTS],
])("a second restore, over an old history that is %s", (_, oldFile) => {
  describe.each(Object.keys(FIRST))("and a first restored file that %s", (first) => {
    it.each(Object.keys(SECOND))(
      "loses nothing, with a kill at any step of each and a fault, when its own file %s",
      async (second) => {
        const { now, later: restored } = FIRST[first]!;
        const later = { old: oldFile, restored, second: DAMAGED };
        const { phones, wrong } = await everythingThatCanGoWrong({
          before: { disk: { [LIVE_DB]: old() } },
          acts: [
            restore("restored", { ...later, restored: now }),
            restore("second", { ...later, second: SECOND[second]! }, "in the test"),
          ],
          later,
          faults: 1,
        });
        expect(wrong).toEqual({});
        expect(phones).toBeGreaterThan(10);
      },
      180_000,
    );
  });
});

describe("starts with an empty file beside the old history, a walk after each, and then a restore", () => {
  it.each([
    ["the old one is sound", FINE, FINE],
    ["the old one is sound, and nothing can check the empty one", FINE, UNCHECKED],
    ["the old one opens, and nothing can check it", UNCHECKED, FINE],
    ["the old one has a damaged page", COUNTS, FINE],
    ["the old one never answers", STUCK, FINE],
  ])(
    "lose nothing, with a kill or up to two faults at any step, when %s",
    async (_, oldFile, made) => {
      const later = { old: oldFile, made, second: DAMAGED };
      const { phones, wrong } = await everythingThatCanGoWrong({
        before: { disk: { [LIVE_DB]: old({ of: "made", walks: [] }), [REPLACED_DB]: old() } },
        acts: [start(later), restore("second", later, "in the test")],
        later,
        faults: 2,
      });
      expect(wrong).toEqual({});
      expect(phones).toBeGreaterThan(10);
    },
    180_000,
  );
});
