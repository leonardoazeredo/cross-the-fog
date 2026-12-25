import * as DocumentPicker from "expo-document-picker";
import { Directory, File, Paths } from "expo-file-system";
import { type DatabaseFiles, isThere, LIVE_DB } from "../backup/replace.js";
import type { Scratch } from "../backup/types.js";
import type { SourceFile } from "../fog/store.js";
import { copyToUri, createDocument, displayNameOf } from "./platformModule.js";

const FILE_SCHEME = /^file:\/\//;
const toPath = (uri: string) => decodeURIComponent(uri.replace(FILE_SCHEME, ""));
const toUri = (path: string) => `file://${path}`;

/** The SQLite directory expo-sqlite opens databases from. */
const sqliteDir = () => new Directory(Paths.document, "SQLite");

export function createDatabaseFiles(): DatabaseFiles {
  const fileAt = (name: string) => new File(sqliteDir(), name);
  const files: DatabaseFiles = {
    pathOf: (name) => toPath(fileAt(name).uri),
    exists: (name) => fileAt(name).exists,
    remove(name) {
      // Tried first, since a look that finds nothing does not mean that nothing is there.
      try {
        fileAt(name).delete();
      } catch {
        // Expo's delete looks too and throws when that finds nothing, also wrongly. What is refused is refused here again.
        if (isThere(files, name)) fileAt(name).delete();
      }
    },
    // Not `moveSync`: where a rename does not work that copies and then deletes, and dies with a part of the file or with
    // both. In one folder `rename` is a rename or a throw. Both refuse a target they find.
    move(from, to) {
      fileAt(from).rename(to);
    },
  };
  return files;
}

const scratchDir = () => new Directory(Paths.cache, "backup");

export function createScratch(): Scratch & { clear(): void } {
  const dir = scratchDir();
  return {
    // Every file in the folder is named here first. One that cannot be made fails the backup or the restore, not the start.
    // `idempotent`, since the look can miss a folder that is there.
    path(name) {
      if (!dir.exists) dir.create({ intermediates: true, idempotent: true });
      return toPath(new File(dir, name).uri);
    },
    uri: toUri,
    async writeBytes(path, bytes) {
      await new File(toUri(path)).write(bytes);
    },
    async remove(path) {
      const f = new File(toUri(path));
      if (f.exists) f.delete();
    },
    async freeBytes() {
      return Paths.availableDiskSpace;
    },
    async databaseBytes() {
      const live = new File(sqliteDir(), LIVE_DB);
      const wal = new File(sqliteDir(), `${LIVE_DB}-wal`);
      return (live.size || 0) + (wal.size || 0);
    },
    // A crash mid-backup leaves a copy of the history in the cache; the next start removes it.
    clear() {
      if (dir.exists) dir.delete();
    },
  };
}

/** Asks where to save, then streams the file there; null when the user backs out of the picker. */
export async function saveFileAs(
  path: string,
  name: string,
  mime: string,
): Promise<{ name: string } | null> {
  // A backup is never empty, so a size that is not a positive number means it could not be read. It is read
  // before the picker creates the document, so that failure leaves nothing in the user's folder.
  const size = new File(toUri(path)).size;
  if (!(size > 0)) throw new Error("the saved copy is incomplete");
  const uri = await createDocument(name, mime);
  if (uri === null) return null;
  // When the native copy fails, or writes a byte count other than the source's length, it tries to delete a document
  // that it began to write or that is empty, as the dialog's new one is (a delete that itself fails leaves it), so a
  // throw from it normally leaves nothing new in the folder. A file the user chose to replace stays when the copy fails
  // with its old content still there and no byte written, unless it is empty.
  // A count that disagrees with the size read here is reported rather than shown as saved, and that document
  // is not deleted.
  if ((await copyToUri(path, uri)) !== size) throw new Error("the saved copy is incomplete");
  // The file is written by now; failing to learn its name must not report the backup as failed.
  const shown = await displayNameOf(uri).catch(() => null);
  return { name: shown ?? name };
}

/**
 * Picks a backup file without copying it; the restore has the native side stream it into the
 * cache later (`copyFromUri`). `size` is the
 * provider's `OpenableColumns.SIZE`, absent when it reports none, a negative one or one that is
 * not finite.
 */
export async function pickRestoreFile(): Promise<(SourceFile & { size?: number }) | null> {
  const result = await DocumentPicker.getDocumentAsync({
    type: "*/*",
    copyToCacheDirectory: false,
    multiple: false,
  });
  if (result.canceled) return null;
  const asset = result.assets[0];
  if (!asset) return null;
  return typeof asset.size === "number" && Number.isFinite(asset.size) && asset.size >= 0
    ? { uri: asset.uri, name: asset.name, size: asset.size }
    : { uri: asset.uri, name: asset.name };
}
