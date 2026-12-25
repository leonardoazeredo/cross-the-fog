import { beforeAll, describe, expect, it, vi } from "vitest";
import { LIVE_DB, RESTORING_DB } from "../../../src/backup/replace.js";
import type { Fault, PhoneState } from "../../support/memoryPhone.js";
import { describeRestoresOn } from "../../support/restoreGrid.js";
import { DAMAGED, KEY, newProcess, old, start, WAL } from "../../support/restoreModel.js";

beforeAll(() => {
  vi.spyOn(console, "warn").mockImplementation(() => {});
});

describeRestoresOn([
  "a history",
  "no history",
  "a history with a log, which did not open",
  "a history with a damaged page",
  "a history whose key is lost",
]);

describe("a start that finds what is left of a file that a restore was building", () => {
  const left = JSON.stringify({
    disk: {
      [LIVE_DB]: old(),
      [RESTORING_DB]: old({ of: "restored" }),
      [WAL(RESTORING_DB)]: { log: "restored", walks: [] },
    },
    arrived: [],
    waiting: [],
    told: {},
    key: KEY,
  } satisfies PhoneState);
  const startWith = async (name: string, fault: Fault) => {
    const { steps } = await start({}).run(left, []);
    const at = steps.findIndex(({ call }) => call === `delete ${name}`);
    const { opens, end } = await start({}).run(left, [{ at, fault }]);
    return [opens, Object.keys((JSON.parse(end) as PhoneState).disk).includes(name)];
  };

  it.each([RESTORING_DB, WAL(RESTORING_DB)])(
    "opens the history although the delete of %s misses it once, and not when that is refused",
    async (name) => {
      expect(await startWith(name, "wrong")).toEqual([true, false]);
      expect(await startWith(name, "throws")).toEqual([false, true]);
    },
  );
});

it("tells of a damaged file until that was read, also when the list had come upon the damage before", async () => {
  let left = JSON.stringify({
    disk: { [LIVE_DB]: old({ of: "restored", mark: 0x43665263 }) },
    arrived: [],
    waiting: [],
    told: {},
    key: KEY,
  } satisfies PhoneState);
  const startAndList = async (press?: "OK") => {
    const { phone, open, restoreNoticeRead } = await newProcess(left, { restored: DAMAGED });
    const history = await open();
    if (history.kind !== "ready") throw new Error("the history did not open");
    const { restoreNotice, db } = history;
    await expect(db.all("SELECT * FROM activities")).rejects.toThrow("SQL logic error");
    if (press) await restoreNoticeRead("damagedFileKept");
    left = JSON.stringify(phone.state);
    return restoreNotice;
  };
  expect(await startAndList()).toBe("damagedFileKept");
  expect(await startAndList("OK")).toBe("damagedFileKept");
  expect(await startAndList()).toBeUndefined();
});
