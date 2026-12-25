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
  /**
   * Clears what an earlier run of the app left. Does not reject: when it cannot tell what is saved every file stays, and a
   * file that cannot be deleted stays alone. `discardedPending`: an import was left that is not the saved copy, and its
   * pending.json is gone, so no later start tells of it. After a Clear that was cut short it is false, and a log line is
   * all that is left of such an import.
   */
  recover(): Promise<{ discardedPending: boolean }>;
  /**
   * Null when nothing is saved, also while a pointer stays whose zip a start has found gone, as after a Clear that was cut
   * short, and when no list since the start has shown a pointer; rejects when a copy may be saved, but cannot be told.
   */
  current(): Promise<CopyMeta | null>;
  /**
   * Null also when pending.json could not be looked at. No import need be running: a copy that could not be dropped, or that
   * no start could tell of, stays until a start that can.
   */
  pending(): Promise<CopyMeta | null>;
  beginImport(file: SourceFile, source: CopyMeta["source"]): Promise<CopyMeta>;
  promotePending(): Promise<void>;
  discardPending(): Promise<void>;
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

  // What a start found named by a pointer whose zip was gone, as after a Clear that was cut short. The pointer can
  // stay for many starts, and its copy is no saved fog, also when the same file is staged again and its zip is back. The
  // copies and not the pointers' names, which the next import can get again.
  let goneCopies: CopyMeta[] = [];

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

  // The newest pointer whose zip is there, as a start keeps it. When none has its zip, the newest that had one at the start:
  // a zip that is gone since then does not say that nothing is saved. A damaged newest pointer is no answer: the start
  // after this one decides what is left of it.
  async function savedIn(names: string[]): Promise<CopyMeta | null> {
    let newest: CopyMeta | null = null;
    for (const [i, { name }] of pointersIn(names).entries()) {
      const meta = await readListed(name);
      if (!meta && i === 0) throw new SavedFogUnreadError();
      if (!meta || goneCopies.some((gone) => isSameCopy(gone, meta))) continue;
      if (names.includes(zipName(meta))) return meta;
      newest ??= meta;
    }
    return newest;
  }

  async function removeAll(names: string[]): Promise<void> {
    for (const name of names) await fs.remove(name);
  }

  /** At a start one file that cannot be deleted must stop neither the others nor the app. Gives those that stay. */
  async function clearLeftovers(names: string[]): Promise<string[]> {
    const stay: string[] = [];
    for (const name of names) {
      try {
        await fs.remove(name);
      } catch (e) {
        warnClass("fog store", "could not delete a leftover", e);
        stay.push(name);
      }
    }
    return stay;
  }

  /** Its record goes in any case, and the zips that nothing names only when the folder says which those are. */
  async function dropImport(readDropped: () => Promise<CopyMeta | null>): Promise<void> {
    let unneeded: string[] = [];
    try {
      const names = await look();
      const saved = await savedIn(names);
      const dropped = await readDropped();
      // Its own zip first, since one that cannot be deleted ends this: when it is the file of a cleared copy, the pointer
      // that a Clear left would name a saved fog again.
      const own = (zip: string) => Number(dropped !== null && zip === zipName(dropped));
      unneeded = unneededZips(names, saved, dropped).sort((a, b) => own(b) - own(a));
    } catch (e) {
      // Its zip can be the saved one, so it stays.
      warnClass("fog store", "could not tell which zips to clear", e);
    }
    try {
      await removeAll(unneeded);
    } finally {
      await fs.remove(PENDING);
    }
  }

  /**
   * An import can still be staged that was told as failed, or that no start could tell of. With nothing saved its zip goes
   * before its record is replaced, or nothing would name it any more.
   */
  async function dropReplacedZip(): Promise<void> {
    try {
      const replaced = await readPending();
      const names = await look();
      if (pointersIn(names).length > 0) return;
      await removeAll(unneededZips(names, null, replaced));
    } catch (e) {
      warnClass("fog store", "could not clear the import before this one", e);
    }
  }

  // The changes run one after the other; reads do not wait. They delete the zips that nothing names any more, so two at once
  // can delete the copy one of them is about to name, and the saved one. Nor may another change take the zip of beginImport
  // between the rename and pending.json.
  //
  // While no pointer is listed a zip that nothing names stays, since it may be all that is left of the saved fog. So a
  // change that can end with no pointer deletes a zip before the file that names it: cut short, it leaves a name without a
  // zip, which the next start clears. With nothing saved, a zip can still stay until the start after the next import
  // that is kept: when the app is killed in beginImport, whose zip comes before pending.json, and when an import is dropped
  // or replaced while pending.json cannot be read or does not parse, the folder cannot be listed or its zip cannot be
  // deleted.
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
        await dropReplacedZip();
        if (await fs.exists(zName)) {
          await fs.remove("incoming.tmp");
        } else {
          await fs.rename("incoming.tmp", zName);
        }
        try {
          await fs.remove(PENDING);
          await fs.createText(PENDING, JSON.stringify(meta));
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
        const gone: CopyMeta[] = [];
        try {
          names = await look();
          for (const { name } of pointersIn(names)) {
            const meta = await readListed(name);
            if (!meta) continue;
            if (names.includes(zipName(meta))) {
              kept = name;
              keptMeta = meta;
              break;
            }
            gone.push(meta);
          }
          // Set only once the pointers were read: a clean-up that cannot tell forgets nothing that an earlier one found.
          // Nor is a copy forgotten whose pointer is gone since: a read does not wait, and can still hold that pointer's text.
          goneCopies = [...goneCopies.filter((copy) => !isSameCopy(copy, keptMeta)), ...gone];
          if (names.includes(PENDING)) pendingMeta = await readListed(PENDING);
        } catch (e) {
          warnClass("fog store", "left every file for the next start", e);
          return { discardedPending: false };
        }

        await clearLeftovers(names.filter((n) => n.endsWith(".tmp")));
        const zips = await clearLeftovers(unneededZips(names, keptMeta, pendingMeta));
        const pointers = pointersIn(names).map((p) => p.name);
        // pending.json first: after a Clear that was cut short only the pointer still says so.
        const records = [PENDING, ...pointers].filter((n) => names.includes(n) && n !== kept);
        // With no pointer kept they stay beside a zip that cannot be deleted, or no later start would clear it.
        const stay =
          kept === undefined && zips.length > 0 ? records : await clearLeftovers(records);
        pointerSeen = kept !== undefined || stay.some((n) => n !== PENDING);

        // promotePending writes the new pointer before it removes pending.json, so a pending copy that is the saved one
        // was promoted and only its removal failed: that import worked.
        const dropped =
          names.includes(PENDING) && !stay.includes(PENDING) && !isSameCopy(pendingMeta, keptMeta);
        // Clear deletes the zips before the pointer: with none kept, one whose zip is gone was cut short. There is no saved
        // fog then that could be told of as unchanged.
        const untold = dropped && kept === undefined && gone.length > 0;
        if (untold)
          console.warn("crossfog: fog store dropped an import after a Clear that was cut short");
        return { discardedPending: dropped && !untold };
      }),
  };
}
