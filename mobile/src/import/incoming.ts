import type { SourceFile } from "../fog/store.js";

export interface ShareFileLike {
  path: string;
  fileName?: string | null;
  mimeType?: string | null;
}

export function acceptIncoming(name: string): boolean {
  return /\.zip$/i.test(name);
}

export function nameFromFileUrl(url: string): string {
  const path = URL.canParse(url) ? new URL(url).pathname : url;
  const last = path.split("/").at(-1) ?? "";
  try {
    return decodeURIComponent(last);
  } catch {
    return last;
  }
}

export function fileFromSystemPath(path: string): SourceFile | null {
  if (!path.startsWith("file://")) return null;
  return { uri: path, name: nameFromFileUrl(path) };
}

export function filesFromShareIntent(files: ShareFileLike[]): SourceFile[] {
  return files.map((f) => {
    // Keep URIs that already have a scheme (e.g. Android content://); prefixing file:// would corrupt them.
    const uri = /^[a-z][a-z0-9+.-]*:\/\//i.test(f.path) ? f.path : `file://${f.path}`;
    const name = f.fileName ?? nameFromFileUrl(uri);
    return { uri, name };
  });
}

/** The name of a file that lies directly in `folder`; null for any other address, and for an unclear one. */
function nameIn(folder: string, uri: string): string | null {
  if (!uri.startsWith(folder)) return null;
  try {
    const name = decodeURIComponent(uri.slice(folder.length));
    return /^[^./\\%?#][^/\\%?#]*$/.test(name) ? name : null;
  } catch {
    return null;
  }
}

/**
 * Where the copy lies that goes once the import is done with it; null for a file that stays. Who made the copy decides,
 * and the address is a second check. `inbox` is the folder iOS copies an opened file into, null elsewhere: such a copy
 * comes with no mark, so its address alone tells it. When in doubt a file stays: a copy too many does less harm than a
 * file too few.
 */
export function disposableCopy(
  file: SourceFile,
  folders: { picked: string; inbox: string | null },
): { folder: string; name: string } | null {
  const folder = file.ownCopy ? folders.picked : folders.inbox;
  if (folder === null) return null;
  const name = nameIn(folder, file.uri);
  return name === null ? null : { folder, name };
}
