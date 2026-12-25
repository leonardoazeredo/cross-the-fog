import { beforeAll, vi } from "vitest";
import { describeRestoresOn } from "../../support/restoreGrid.js";

beforeAll(() => {
  vi.spyOn(console, "warn").mockImplementation(() => {});
});

describeRestoresOn([
  "an empty file that a start made beside the copy",
  "a file that never opens, and the history beside it",
  "a file that a restore of an earlier version left beside the old one",
]);
