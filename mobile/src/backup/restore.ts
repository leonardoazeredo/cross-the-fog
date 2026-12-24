import { type AttachedBackup, NotADatabaseError, type OpenBackup } from "../db/driver.js";
import { isSavedCopy } from "../flows/savedCopy.js";
import { warnClass } from "../flows/warn.js";
import type { CopyMeta, FogStore, SourceFile } from "../fog/store.js";
import { BLOB_IMPORT, BLOB_SETTINGS, classifyBackupFile, isBackupDatabase } from "./format.js";
import { parseSettings } from "./settings.js";
import type { PassphraseAnswer, Scratch } from "./types.js";

/**
 * `restoredFogStays`, `restoredNoFog`: the backup holds no fog, and the phone has a saved copy, or has none or cannot tell.
 * `fogNotReplaced`: the history is the backup's but the store does not show the saved fog import as swapped.
 * `settingsNotApplied`: all else that the backup holds is restored, but the page never confirmed its settings.
 * `noSpace`: refused before the live database changed; a copy already made is removed.
 */
export type RestoreResult =
  | "restored"
  | "restoredFogStays"
  | "restoredNoFog"
  | "fogNotReplaced"
  | "settingsNotApplied"
  | "cancelled"
  | "wrongPassphrase"
  | "notABackup"
  | "noSpace";

/**
 * A restore failed after it staged the fog store's pending copy and discarded it again. A page the renderer's
 * death had served that copy is still showing it, so the caller reloads the page; `cause` is the original failure.
 * The message is the cause's when that is an `Error` (callers only ever log the class).
 */
export class RestoreFailedAfterStagingError extends Error {
  override readonly cause: unknown;
  constructor(cause: unknown) {
    super(cause instanceof Error ? cause.message : "restore failed after staging");
    this.name = "RestoreFailedAfterStagingError";
    this.cause = cause;
  }
}

// At its peak a restore holds, beside the live database: the cache copy of the backup (`tmpDb`),
// the import zip in the cache (`tmpZip`), the fog store's pending copy of it, the database the
// replacer builds from the backup (blobs still in it), and the second copy its VACUUM writes.
// Each is at most the backup's size.
const RESTORE_SPACE_FACTOR = 5;

// NaN and undefined compare false, so a free size that is not a number is refused.
const roomFor = (free: number, bytes: number) => free >= bytes;

export interface RestoreDeps {
  /** `size` is the provider's figure for the document, when it gives one. */
  pickFile(): Promise<(SourceFile & { size?: number }) | null>;
  /** Streams the picked document into `destPath`; `head` is the file's first 16 bytes as hex. */
  copyFromUri(uri: string, destPath: string): Promise<{ size: number; head: string }>;
  scratch: Scratch;
  openBackup: OpenBackup;
  /** Makes the opened backup the history database. */
  replaceDatabase(backup: AttachedBackup): Promise<void>;
  fogStore: FogStore;
  /** "Replace everything on this phone with this backup?" */
  confirm(): Promise<boolean>;
  askPassphrase(): Promise<PassphraseAnswer | null>;
  settings: { apply(json: string): Promise<void> };
}

interface BlobRow {
  name: string;
  bytes: Uint8Array;
}

async function blob(backup: AttachedBackup, kind: string): Promise<BlobRow | null> {
  const [row] = await backup.all<BlobRow>("SELECT name, bytes FROM backup.blobs WHERE kind = ?", [
    kind,
  ]);
  return row ?? null;
}

export function createRestoreFlow(deps: RestoreDeps): { run(): Promise<RestoreResult> } {
  const { scratch, fogStore } = deps;

  // The import is staged as a pending copy before the database is replaced, so a failed replace can discard it.
  async function stageImport(backup: AttachedBackup, tmpZip: string): Promise<CopyMeta | null> {
    const zip = await blob(backup, BLOB_IMPORT);
    if (zip === null) return null;
    await scratch.writeBytes(tmpZip, new Uint8Array(zip.bytes));
    return fogStore.beginImport({ uri: scratch.uri(tmpZip), name: zip.name }, "picker");
  }

  // A backup without fog cannot say whether none was saved or it was left out, so the phone's own copy stays.
  async function withoutFog(): Promise<"restoredFogStays" | "restoredNoFog"> {
    try {
      return (await fogStore.current()) === null ? "restoredNoFog" : "restoredFogStays";
    } catch (e) {
      warnClass("restore", "could not tell whether fog is saved", e);
      return "restoredNoFog";
    }
  }

  return {
    async run() {
      const picked = await deps.pickFile();
      if (picked === null) return "cancelled";

      const tmpDb = scratch.path("restore-backup.db");
      const tmpZip = scratch.path("restore-import.zip");
      let backup: AttachedBackup | null = null;
      // A size the provider reports lets a restore that cannot fit be refused before the copy fills
      // the disk; one it does not report is checked once the copy says how big the file is.
      if (
        typeof picked.size === "number" &&
        !roomFor(await scratch.freeBytes(), RESTORE_SPACE_FACTOR * picked.size)
      ) {
        return "noSpace";
      }
      try {
        const { size, head } = await deps.copyFromUri(picked.uri, tmpDb);
        // The copy has taken its share of the space by now.
        if (!roomFor(await scratch.freeBytes(), (RESTORE_SPACE_FACTOR - 1) * size))
          return "noSpace";
        const kind = classifyBackupFile(head, size);
        if (kind === "notABackup") return "notABackup";

        let key: string | null = null;
        if (kind === "maybeEncrypted") {
          const answer = await deps.askPassphrase();
          if (answer === null) return "cancelled";
          if (answer.kind === "passphrase") key = answer.passphrase;
        }
        try {
          backup = await deps.openBackup(tmpDb, key);
        } catch (e) {
          if (!(e instanceof NotADatabaseError)) throw e;
          // SQLite cannot tell a wrong passphrase from a file that is no database; only a file that
          // looked encrypted can be blamed on the passphrase.
          return kind === "maybeEncrypted" ? "wrongPassphrase" : "notABackup";
        }
        if (!(await isBackupDatabase(backup))) return "notABackup";
        if (!(await deps.confirm())) return "cancelled";

        const settingsRow = await blob(backup, BLOB_SETTINGS);
        const settings =
          settingsRow === null ? null : new TextDecoder().decode(new Uint8Array(settingsRow.bytes));
        let staged: CopyMeta | null = null;
        try {
          staged = await stageImport(backup, tmpZip);
          await deps.replaceDatabase(backup);
        } catch (e) {
          await fogStore.discardPending().catch(() => undefined);
          // Only a copy that was staged can have been served to a page.
          throw staged ? new RestoreFailedAfterStagingError(e) : e;
        }
        // After a promote, a pending.json that stays names the saved zip: it is served as a pending copy and dropped on the
        // page's verdict. A leftover import's zip can be gone by then, and the page waits for it until the next start.
        const dropLeftover = () =>
          fogStore.discardPending().catch((e: unknown) => {
            warnClass("restore", "could not clear a leftover import", e);
          });
        if (staged) {
          try {
            await fogStore.promotePending();
          } catch (e) {
            warnClass("restore", "could not replace the saved fog", e);
            // The history is already the backup's; the page must reload even though the fog could not follow. A promote
            // can throw after it has taken effect, so the store is asked what is saved now.
            if (!(await isSavedCopy(fogStore, staged, "restore"))) return "fogNotReplaced";
            await dropLeftover();
          }
        } else await dropLeftover();

        if (settings !== null && parseSettings(settings) !== null) {
          // The history and the fog are already back; a page that does not answer only keeps its
          // old settings, which the owner is told rather than left to find out.
          const applied = await deps.settings.apply(settings).then(
            () => true,
            (e: unknown) => {
              warnClass("restore", "settings-apply", e);
              return false;
            },
          );
          if (!applied) return "settingsNotApplied";
        }
        return staged ? "restored" : await withoutFog();
      } finally {
        // Cleanup runs after the outcome is known and must not turn it into a failure.
        await backup?.close().catch(() => undefined);
        await scratch.remove(tmpDb).catch(() => undefined);
        await scratch.remove(tmpZip).catch(() => undefined);
      }
    },
  };
}
