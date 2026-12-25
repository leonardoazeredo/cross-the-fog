import { Directory, File, Paths } from "expo-file-system";
import * as Sharing from "expo-sharing";
import { safeExportName, utiFor } from "../bridge/exportFile.js";
import type { SourceFile } from "../fog/store.js";
import { disposableCopy } from "../import/incoming.js";

// One name for both, so the cleanup at start cannot miss the folder shareExport writes to.
const SHARE_DIR = "exports";

export async function shareExport(file: {
  filename: string;
  mime: string;
  text: string;
}): Promise<void> {
  const safe = safeExportName(file.filename);
  const exportsDir = new Directory(Paths.cache, SHARE_DIR);
  // `idempotent`, since the look can miss a folder that is there.
  if (!exportsDir.exists) exportsDir.create({ idempotent: true });
  const dest = new File(exportsDir, safe);
  await dest.write(file.text);
  const uti = utiFor(file.filename);
  try {
    await Sharing.shareAsync(dest.uri, {
      mimeType: file.mime,
      ...(uti !== undefined && { UTI: uti }),
      dialogTitle: file.filename,
    });
  } finally {
    // The copy holds the route in plaintext, so it is removed once the share sheet closes; a failure to
    // remove it must not replace the share's own result.
    try {
      if (dest.exists) dest.delete();
    } catch (e) {
      console.warn("crossfog: share copy not removed", e instanceof Error ? e.name : "unknown");
    }
  }
}

/** Removes the share copies a crash left behind. */
export function clearShareCopies(): void {
  try {
    const dir = new Directory(Paths.cache, SHARE_DIR);
    if (dir.exists) dir.delete();
  } catch (e) {
    console.warn("crossfog: share copies not removed", e instanceof Error ? e.name : "unknown");
  }
}

/** Deletes a copy of a file to import once the import is done with it, and nothing else. `os` is `Platform.OS`. */
export function makeReleaseSource(os: string) {
  const folders = {
    // where expo-document-picker puts its copies, each under a new name
    picked: `${Paths.cache.uri}DocumentPicker/`,
    inbox: os === "ios" ? `${Paths.document.uri}Inbox/` : null,
  };
  return async function releaseSource(file: SourceFile): Promise<void> {
    const copy = disposableCopy(file, folders);
    if (copy === null) return;
    // Put together from what was checked, so exactly that file goes. Encoded here: Expo joins a name as it is, and
    // Android then refuses an address with a bracket in it.
    const f = new File(copy.folder + encodeURIComponent(copy.name));
    if (f.exists) f.delete();
  };
}
