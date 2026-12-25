import { beforeAll, vi } from "vitest";
import { describeRestoresOn } from "../../support/restoreGrid.js";

beforeAll(() => {
  vi.spyOn(console, "warn").mockImplementation(() => {});
});

describeRestoresOn([
  "only the replaced copy",
  "only the replaced copy, its log at the live name",
  "only the replaced copy and its log",
]);
