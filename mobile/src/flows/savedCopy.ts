import type { CopyMeta, FogStore } from "../fog/store.js";
import { warnClass } from "./warn.js";

/**
 * Whether the saved fog is the staged copy, asked after a promote failed: `promotePending` writes the new
 * pointer before it removes the old pointer and pending.json, so a failure in those leaves the new copy as
 * the saved fog. An unreadable store is not an answer, so it reads as no. The savedAt tells the copy from an
 * older one of the same file.
 */
export async function isSavedCopy(
  store: FogStore,
  staged: CopyMeta | null,
  scope: string,
): Promise<boolean> {
  if (!staged) return false;
  try {
    const current = await store.current();
    return current?.sha256 === staged.sha256 && current.savedAt === staged.savedAt;
  } catch (e) {
    warnClass(scope, "could not read the saved fog after a failed promote", e);
    return false;
  }
}
