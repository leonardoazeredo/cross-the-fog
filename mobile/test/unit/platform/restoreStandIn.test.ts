import { beforeAll, describe, expect, it, vi } from "vitest";
import { LIVE_DB, REPLACED_DB } from "../../../src/backup/replace.js";
import {
  COUNTS,
  DAMAGED,
  everythingThatCanGoWrong,
  FINE,
  old,
  restore,
  STUCK,
  start,
  UNCHECKED,
} from "../../support/restoreModel.js";

beforeAll(() => {
  vi.spyOn(console, "warn").mockImplementation(() => {});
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
