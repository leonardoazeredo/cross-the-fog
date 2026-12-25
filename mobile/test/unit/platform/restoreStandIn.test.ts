import { afterAll, beforeAll, describe, expect, it, vi } from "vitest";
import { LIVE_DB, REPLACED_DB } from "../../../src/backup/replace.js";
import {
  DAMAGED,
  everythingThatCanGoWrong,
  FAULTS,
  FINE,
  goingWrong,
  old,
  printTotals,
  READABLE,
  restore,
  STUCK,
  start,
  UNCHECKED,
} from "../../support/restoreModel.js";

beforeAll(() => {
  vi.spyOn(console, "warn").mockImplementation(() => {});
});

afterAll(printTotals);

describe("starts with an empty file beside the old history, a walk after each, and then a restore", () => {
  it.each([
    ["the old one is sound", FINE, FINE, FINE],
    ["the old one is sound, and nothing can check the empty one", FINE, FINE, UNCHECKED],
    ["the old one opens, and nothing can check it", UNCHECKED, UNCHECKED, FINE],
    ["the old one has a damaged page", READABLE, READABLE, FINE],
    ["nothing can be read in the old one", DAMAGED, DAMAGED, FINE],
    ["the old one never answers", STUCK, STUCK, FINE],
    ["the old one gives no answer at first", STUCK, FINE, FINE],
  ])(
    `lose nothing, with ${goingWrong(FAULTS)}, when %s`,
    async (_, atFirst, oldFile, made) => {
      const later = { old: oldFile, made, second: DAMAGED };
      const { phones, wrong, givenUp } = await everythingThatCanGoWrong({
        before: { disk: { [LIVE_DB]: old({ of: "made", walks: [] }), [REPLACED_DB]: old() } },
        acts: [start({ ...later, old: atFirst }), restore("second", later, "in the test")],
        later,
        faults: FAULTS,
      });
      expect(wrong).toEqual({});
      expect(givenUp).toEqual({});
      expect(phones).toBeGreaterThan(10);
    },
    180_000,
  );
});
