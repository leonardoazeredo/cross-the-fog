import { afterEach, beforeEach, expect, it, type MockInstance, vi } from "vitest";
import { COPY } from "../../../src/copy.js";
import type { SqlDriver } from "../../../src/db/driver.js";
import type { HistoryDatabase } from "../../../src/db/openHistory.js";
import { openHistoryAtStart } from "../../../src/flows/historyAtStart.js";

let warn: MockInstance;
beforeEach(() => {
  warn = vi.spyOn(console, "warn").mockImplementation(() => {});
});
afterEach(() => {
  warn.mockRestore();
});

const db = {} as SqlDriver;

async function start(open: () => Promise<HistoryDatabase>) {
  const told: string[] = [];
  const reads: Array<() => void> = [];
  const dues: Array<() => boolean> = [];
  const noticeRead = vi.fn(async () => {});
  const noticeDue = vi.fn((notice: string) => notice === "damagedFileKept");
  await openHistoryAtStart({
    open,
    result: (text) => told.push(text),
    notice: (text, read, due) => {
      told.push(text);
      reads.push(read);
      dues.push(due);
    },
    noticeRead,
    noticeDue,
  });
  return { told, reads, dues, noticeRead, noticeDue };
}

it.each([
  [
    "olderHistoryIsBack",
    "The restored history was damaged, so your earlier history is back. Restore your backup again.",
  ],
  [
    "damagedFileKept",
    "The restored history is damaged. Some or all walks may be missing. Restore your backup again.",
  ],
] as const)(
  "tells of %s in the owner's words, and that it was read only then",
  async (notice, text) => {
    const { told, reads, dues, noticeRead, noticeDue } = await start(async () => ({
      kind: "ready",
      db,
      provisional: true,
      restoreNotice: notice,
    }));
    expect(told).toEqual([text]);
    expect(noticeRead).not.toHaveBeenCalled();
    reads[0]?.();
    expect(noticeRead.mock.calls).toEqual([[notice]]);
    // Asked anew at each showing, about this very notice.
    expect(noticeDue).not.toHaveBeenCalled();
    expect(dues[0]?.()).toBe(notice === "damagedFileKept");
    expect(noticeDue.mock.calls).toEqual([[notice]]);
  },
);

it("says nothing of a history that opens and has nothing to say", async () => {
  expect((await start(async () => ({ kind: "ready", db }))).told).toEqual([]);
  // A restored file that is not settled yet is no reason to say anything either.
  expect((await start(async () => ({ kind: "ready", db, provisional: true }))).told).toEqual([]);
});

it("says only that the key is lost, or only that the history did not open", async () => {
  expect((await start(async () => ({ kind: "keyLost" }))).told).toEqual([COPY.historyKeyLost]);

  const failed = await start(async () => {
    throw new RangeError("disk I/O error at /data/x");
  });
  expect(failed.told).toEqual([COPY.historyOpenFailed]);
  expect(warn.mock.calls).toEqual([["crossfog: history database did not open", "RangeError"]]);
});
