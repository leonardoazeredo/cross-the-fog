import type { RestoreNotice } from "../backup/restoredMark.js";
import { COPY } from "../copy.js";
import type { HistoryDatabase } from "../db/openHistory.js";

interface HistoryAtStartDeps {
  open(): Promise<HistoryDatabase>;
  result(text: string): void;
  /** Shows a text that must not be missed, for as long as it is `due`; `read` is called when the owner has closed it. */
  notice(text: string, read: () => void, due: () => boolean): void;
  noticeRead(notice: RestoreNotice): Promise<void>;
  /** Whether the history that is open now still has this to say. */
  noticeDue(notice: RestoreNotice): boolean;
}

const NOTICES: Record<RestoreNotice, string> = {
  olderHistoryIsBack: COPY.restoredHistoryDamagedOlderBack,
  damagedFileKept: COPY.restoredHistoryDamagedKept,
};

/** Opens the history and says what the owner has to know about it: one text at most, and only one about what is open. */
export async function openHistoryAtStart(deps: HistoryAtStartDeps): Promise<void> {
  let history: HistoryDatabase;
  try {
    history = await deps.open();
  } catch (e) {
    // Log the error name only: SQLite messages can include file paths, and logs must not carry location data.
    console.warn(
      "crossfog: history database did not open",
      e instanceof Error ? e.name : "unknown",
    );
    deps.result(COPY.historyOpenFailed);
    return;
  }
  if (history.kind === "keyLost") deps.result(COPY.historyKeyLost);
  else if (history.restoreNotice) {
    const notice = history.restoreNotice;
    deps.notice(
      NOTICES[notice],
      () => void deps.noticeRead(notice),
      () => deps.noticeDue(notice),
    );
  }
}
