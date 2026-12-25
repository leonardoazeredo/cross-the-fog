import { z } from "zod";
import { warnClass } from "../flows/warn.js";
import type { FileStore } from "./fileStore.js";

export interface SourceFile {
  uri: string;
  name: string;
  /** The app made this copy itself, for this one import, so it is the app's to delete. */
  ownCopy?: true;
}

export interface CopyMeta {
  name: string;
  sha256: string;
  size: number;
  savedAt: string;
  source: "picker" | "share";
}

/** Whether a copy is saved could not be told, so none may be taken for lost. The message names no file. */
class SavedFogUnreadError extends Error {
  override readonly name = "SavedFogUnreadError";
  constructor() {
    super("the saved fog could not be read");
  }
}

export interface FogStore {
  /** Does not reject when it cannot tell what is saved: every file stays, and an import left among them is `untold`. */
  recover(): Promise<{ discardedPending: boolean }>;
  /**
   * Null when nothing is saved, and also when no list since the start has shown a pointer; rejects when a copy may be
   * saved, but cannot be told.
   */
  current(): Promise<CopyMeta | null>;
  /** Null also when pending.json could not be looked at. */
  pending(): Promise<CopyMeta | null>;
  beginImport(file: SourceFile, source: CopyMeta["source"]): Promise<CopyMeta>;
  promotePending(): Promise<void>;
  /**
   * `untold`: the import that went was left by an earlier start, `recover` could not tell of it, and it was not seen to be
   * the saved copy.
   */
  discardPending(): Promise<"untold" | undefined>;
  clear(): Promise<void>;
}

export function zipName(meta: CopyMeta): string {
  return `${meta.sha256}.zip`;
}

const copyMetaSchema = z.object({
  name: z.string(),
  sha256: z.string().regex(/^[0-9a-f]{64}$/),
  size: z.number().int().min(0),
  savedAt: z.string(),
  source: z.enum(["picker", "share"]),
});

const PENDING = "pending.json";
const POINTER_RE = /^current-(\d{6})\.json$/;

interface Pointer {
  name: string;
  num: number;
}

/** The pointers a list names, the newest first. */
function pointersIn(names: string[]): Pointer[] {
  return names
    .flatMap((name) => {
      const m = POINTER_RE.exec(name);
      return m ? [{ name, num: Number(m[1]) }] : [];
    })
    .sort((a, b) => b.num - a.num);
}

const zipsIn = (names: string[]) => names.filter((n) => n.endsWith(".zip"));

/** The zips of a list that may go when `saved` stays and `dropped` does not. With no pointer listed, only the dropped one. */
function unneededZips(names: string[], saved: CopyMeta | null, dropped: CopyMeta | null): string[] {
  if (pointersIn(names).length === 0)
    return zipsIn(names).filter((z) => dropped !== null && z === zipName(dropped));
  return zipsIn(names).filter((z) => saved === null || z !== zipName(saved));
}

/** The same file imported twice is two copies: the time tells them apart. */
const isSameCopy = (a: CopyMeta | null, b: CopyMeta | null) =>
  a !== null && b !== null && a.sha256 === b.sha256 && a.savedAt === b.savedAt;

function pointerName(n: number): string {
  return `current-${String(n).padStart(6, "0")}.json`;
}

function parseMeta(text: string): CopyMeta | null {
  try {
    const result = copyMetaSchema.safeParse(JSON.parse(text));
    return result.success ? result.data : null;
  } catch {
    return null;
  }
}

export function createFogStore(
  fs: FileStore,
  deps: { sha256Hex(bytes: Uint8Array): Promise<string>; now(): number },
): FogStore {
  // Android answers a folder it cannot list with no names, which is what a new phone has. The store remembers that it has
  // seen or written a pointer, so that an empty list after it is known for a failed one.
  let pointerSeen = false;
  // An import that an earlier start left can still be staged, and `recover` could not tell. Known here, since a restore
  // stages its copy without the import flow.
  let untoldLeft = false;

  /** One list for each change: what it names decides what is saved and what may be deleted. */
  async function look(): Promise<string[]> {
    const names = await fs.list();
    if (pointersIn(names).length > 0) pointerSeen = true;
    else if (names.length === 0 && pointerSeen) throw new SavedFogUnreadError();
    return names;
  }

  /** Null when the text was read and does not parse; a file the list names and that gives no text was not read. */
  async function readListed(name: string): Promise<CopyMeta | null> {
    const text = await fs.readText(name);
    if (text == null) throw new SavedFogUnreadError();
    return parseMeta(text);
  }

  async function readPending(): Promise<CopyMeta | null> {
    const text = await fs.readText(PENDING);
    return text != null ? parseMeta(text) : null;
  }

  // A damaged newest pointer is no answer: the start after this one decides what is left of it.
  async function savedIn(names: string[]): Promise<CopyMeta | null> {
    const [newest] = pointersIn(names);
    if (!newest) return null;
    const meta = await readListed(newest.name);
    if (!meta) throw new SavedFogUnreadError();
    return meta;
  }

  async function removeAll(names: string[]): Promise<void> {
    for (const name of names) await fs.remove(name);
  }

  /** Its record goes in any case, and the zips that nothing names only when the folder says which those are. */
  async function dropImport(
    readDropped: () => Promise<CopyMeta | null>,
  ): Promise<"untold" | undefined> {
    let unneeded: string[] = [];
    let kept = false;
    try {
      const names = await look();
      const saved = await savedIn(names);
      const dropped = await readDropped();
      unneeded = unneededZips(names, saved, dropped);
      kept = isSameCopy(saved, dropped);
    } catch (e) {
      // Its zip can be the saved one, so it stays.
      warnClass("fog store", "could not tell which zips to clear", e);
    }
    try {
      await removeAll(unneeded);
    } finally {
      await fs.remove(PENDING);
    }
    const untold = untoldLeft && !kept;
    untoldLeft = false;
    return untold ? "untold" : undefined;
  }

  // The changes run one after the other; reads do not wait. They delete the zips that nothing names any more (the end of
  // beginImport only when it fails), so two at once can delete the copy one of them is about to name, and the saved one.
  // Nor may another change take the zip of beginImport between the rename and pending.json.
  //
  // While no pointer is listed a zip that nothing names stays, since it may be all that is left of the saved fog. So a
  // change that can end with no pointer deletes a zip before the file that names it: cut short, it leaves a name without a
  // zip, which the next start clears. With nothing saved, a zip can still stay until the start after the next import
  // that is kept: when the app is killed in beginImport, whose zip comes before pending.json, and when a staged import
  // could not be read for the page. The next beginImport replaces its pending.json, and dropping the new import takes
  // only the new zip.
  let lastChange: Promise<unknown> = Promise.resolve();
  function inTurn<T>(change: () => Promise<T>): Promise<T> {
    const done = lastChange.then(change);
    lastChange = done.catch(() => undefined);
    return done;
  }

  return {
    // Not in the queue, so a promote can take the pointer away between the list and the read: the folder is then listed
    // again. The same pointer unread twice is no race.
    async current() {
      let unread: string | undefined;
      for (;;) {
        const names = await look();
        const newest = pointersIn(names)[0]?.name;
        try {
          return await savedIn(names);
        } catch (e) {
          if (newest === unread) throw e;
          unread = newest;
        }
      }
    },

    pending: readPending,

    async beginImport(file, source) {
      await fs.remove("incoming.tmp");
      await fs.importFrom(file.uri, "incoming.tmp");
      const bytes = await fs.readBytes("incoming.tmp");
      const sha256 = await deps.sha256Hex(bytes);
      const zName = `${sha256}.zip`;
      const meta: CopyMeta = {
        name: file.name,
        sha256,
        size: bytes.length,
        savedAt: new Date(deps.now()).toISOString(),
        source,
      };
      // Only from here: copying a large file must not hold up the changes behind it.
      await inTurn(async () => {
        if (await fs.exists(zName)) {
          await fs.remove("incoming.tmp");
        } else {
          await fs.rename("incoming.tmp", zName);
        }
        try {
          await fs.remove(PENDING);
          await fs.createText(PENDING, JSON.stringify(meta));
          untoldLeft = false;
        } catch (e) {
          // With nothing saved no later start would clear a zip that nothing names. That `exists` found none does not
          // say that this one is new: it can be the saved one, and a rename whose looks fail too replaces it.
          await dropImport(async () => meta).catch((e2: unknown) => {
            warnClass("fog store", "could not clear a failed import", e2);
          });
          throw e;
        }
      });
      return meta;
    },

    promotePending: () =>
      inTurn(async () => {
        const meta = await readPending();
        if (!meta) throw new Error("no pending import");
        const names = await look();
        // The staged zip is there, so a list without it did not work: a pointer numbered by it could end up below the
        // old one, and the import be lost after it was told as kept.
        if (!names.includes(zipName(meta))) throw new SavedFogUnreadError();
        const [old] = pointersIn(names);
        await fs.createText(pointerName((old?.num ?? 0) + 1), JSON.stringify(meta));
        pointerSeen = true;
        if (old) await fs.remove(old.name);
        await fs.remove(PENDING);
        // With no old pointer listed, the zips that nothing names are left to the next start, as in every change.
        if (old) await removeAll(zipsIn(names).filter((z) => z !== zipName(meta)));
      }),

    discardPending: () => inTurn(() => dropImport(readPending)),

    clear: () =>
      inTurn(async () => {
        const names = await look();
        const [newest, ...older] = pointersIn(names).map((p) => p.name);
        // The newest last: a delete that fails must not leave an older leftover pointer to name the saved copy.
        await removeAll([...older, ...zipsIn(names)]);
        if (names.includes(PENDING)) await fs.remove(PENDING);
        if (newest) await fs.remove(newest);
        pointerSeen = false;
      }),

    recover: () =>
      inTurn(async () => {
        let names: string[];
        let kept: string | undefined;
        let keptMeta: CopyMeta | null = null;
        let pendingMeta: CopyMeta | null = null;
        try {
          names = await look();
          for (const { name } of pointersIn(names)) {
            const meta = await readListed(name);
            if (!meta || !names.includes(zipName(meta))) continue;
            kept = name;
            keptMeta = meta;
            break;
          }
          if (names.includes(PENDING)) pendingMeta = await readListed(PENDING);
        } catch (e) {
          warnClass("fog store", "left every file for the next start", e);
          untoldLeft = true;
          return { discardedPending: false };
        }

        const pointers = pointersIn(names).map((p) => p.name);
        await removeAll(names.filter((n) => n.endsWith(".tmp")));
        await removeAll(unneededZips(names, keptMeta, pendingMeta));
        await removeAll(pointers.filter((name) => name !== kept));
        if (names.includes(PENDING)) await fs.remove(PENDING);
        pointerSeen = kept !== undefined;
        // No names at all can be a list that failed.
        untoldLeft = names.length === 0;

        // promotePending writes the new pointer before it removes pending.json, so a pending copy that is the saved one
        // was promoted and only its removal failed: that import worked.
        return {
          discardedPending: names.includes(PENDING) && !isSameCopy(pendingMeta, keptMeta),
        };
      }),
  };
}
