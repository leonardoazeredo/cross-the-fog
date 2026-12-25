import { type Directory, File } from "expo-file-system";
import { FileExistsError, type FileStore } from "../fog/fileStore.js";

function baseName(uri: string): string {
  const parts = uri.split("/");
  return decodeURIComponent(parts[parts.length - 1] ?? "");
}

/** For a file that must not stay unseen: a "no" is asked for again. */
const isThere = (f: File) => f.exists || f.exists;

export function createExpoFileStore(dir: Directory): FileStore {
  // `idempotent`: the look can miss a folder that is there, and a `create` that throws then would end the start.
  if (!dir.exists) dir.create({ intermediates: true, idempotent: true });

  function fileAt(name: string): File {
    return new File(dir, name);
  }

  return {
    async list() {
      return dir
        .list()
        .filter((item) => !item.uri.endsWith("/"))
        .map((item) => baseName(item.uri));
    },

    async exists(name) {
      return fileAt(name).exists;
    },

    async readText(name) {
      const f = fileAt(name);
      if (!f.exists) return null;
      return f.text();
    },

    async createText(name, text) {
      const f = fileAt(name);
      if (f.exists) throw new FileExistsError(name);
      const tmp = fileAt(`${name}.tmp`);
      await tmp.write(text);
      await tmp.move(f);
    },

    async readBytes(name) {
      return fileAt(name).bytes();
    },

    async readRange(name, offset, length) {
      const all = await fileAt(name).bytes();
      return all.subarray(offset, offset + length);
    },

    async size(name) {
      return fileAt(name).size;
    },

    async importFrom(sourceUri, name) {
      await new File(sourceUri).copy(fileAt(name));
    },

    async rename(from, to) {
      const toFile = fileAt(to);
      if (toFile.exists) throw new FileExistsError(to);
      await fileAt(from).move(toFile);
    },

    async remove(name) {
      const f = fileAt(name);
      // Expo's delete looks first and throws when it finds nothing, and that look can be wrong: a file that is there all
      // the same is deleted again, which throws when the delete is really refused.
      try {
        f.delete();
      } catch {
        if (isThere(f)) f.delete();
      }
    },
  };
}
