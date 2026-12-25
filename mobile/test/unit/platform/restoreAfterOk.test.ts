import { afterAll, beforeAll, describe, expect, it, vi } from "vitest";
import { LIVE_DB } from "../../../src/backup/replace.js";
import {
  type Act,
  DAMAGED,
  everythingThatCanGoWrong,
  FAULTS_OF_TWO_RESTORES,
  FINE,
  type Files,
  goingWrong,
  LISTED,
  old,
  printTotals,
  restore,
  start,
} from "../../support/restoreModel.js";

beforeAll(() => {
  vi.spyOn(console, "warn").mockImplementation(() => {});
});

afterAll(printTotals);

/** The owner presses OK on the text about the first restored file, and does what it asks for. */
const NEXT: Record<string, (files: Files) => Act[]> = {
  "in the same session": (files) => [restore("second", files, "in the test, with OK")],
  "at a later start": (files) => [start(files, "OK"), restore("second", files, "in the test")],
};

describe.each([
  ["is sound", FINE],
  ["is damaged in an index", LISTED],
  ["is so damaged that nothing can be read", DAMAGED],
])("a damaged restored file, and an old history that %s", (_, oldFile) => {
  it.each(Object.keys(NEXT))(
    `loses nothing in the restore that the text asks for, with ${goingWrong(FAULTS_OF_TWO_RESTORES)}, %s`,
    async (when) => {
      const files = { old: oldFile, restored: DAMAGED, second: DAMAGED };
      const { phones, wrong, givenUp } = await everythingThatCanGoWrong({
        before: { disk: { [LIVE_DB]: old() } },
        acts: [restore("restored", files), ...NEXT[when]!(files)],
        later: files,
        faults: FAULTS_OF_TWO_RESTORES,
      });
      expect(wrong).toEqual({});
      expect(givenUp).toEqual({});
      expect(phones).toBeGreaterThan(10);
    },
    180_000,
  );
});
