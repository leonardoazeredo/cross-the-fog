// corrupt: tile files were present but none could be decoded, or the archive's structure is broken. On success,
// corrupt counts the tile files that were damaged beside the ones that decoded, which the phone app needs to keep
// such a copy from replacing the saved one.
export type LoadOutcome =
  | { ok: true; tiles: number; corrupt?: number }
  | { ok: false; reason: "unzip" | "noTiles" | "corrupt" | "memory" | "unknown" };

export interface OutcomeHooks {
  // arm(): arms the hook for one load cycle and returns a promise that settles with what the unzip and the page made
  // of the file, however long they take, or as a failure when unzip is not called within timeoutMs.
  arm(): Promise<LoadOutcome>;
  /** The armed load's promise; null when none is. */
  running(): Promise<LoadOutcome> | null;
  /** Drops the armed cycle, so its timeout cannot end a later one. */
  disarm(): void;
}

export type AssignFiles = (input: HTMLInputElement, file: File) => void;

export const assignFilesWithDataTransfer: AssignFiles = (input, file) => {
  const dt = new DataTransfer();
  dt.items.add(file);
  input.files = dt.files;
};

// The page counts the tile files it could not decode (a damaged deflate stream never reaches addTile, so the addTile
// patch cannot see it) and keeps the count of its latest import on CrossfogPage.lastImport. A page that does not
// publish it counts as no damage.
function damagedTiles(win: Window): number {
  const n: unknown = win.CrossfogPage?.lastImport?.corrupt;
  return typeof n === "number" && Number.isFinite(n) && n > 0 ? n : 0;
}

// What the page says stopped its latest import: lack of memory, or `unknown` for anything else, a refused .zip
// included. Without it a load that ran out of memory partway would read as a success with the tiles so far.
function failedImport(win: Window): "memory" | "unknown" | null {
  const failed: unknown = win.CrossfogPage?.lastImport?.failed;
  return failed === "memory" || failed === "unknown" ? failed : null;
}

// Only the two reasons unzip.ts puts on its own errors are passed on: any other error is not the file's fault, and a
// value outside the bridge's enum would have the message dropped, leaving the import waiting.
function unzipFailure(e: unknown): "memory" | "unzip" | "corrupt" | "unknown" {
  if (e instanceof RangeError) return "memory";
  const reason = (e as { reason?: unknown } | null | undefined)?.reason;
  return reason === "unzip" || reason === "corrupt" ? reason : "unknown";
}

// installOutcomeHooks monkey-patches the app's FogZip.unzip and
// FogParser.FogMap.prototype.addTile globals so the adapter can observe load
// outcomes without being wired directly into the app's source. It is called
// once per window (the patches accumulate); call arm() before each load.
export function installOutcomeHooks(win: Window, timeoutMs = 30_000): OutcomeHooks {
  const winAny = win as unknown as Record<string, unknown>;

  const FogZip = winAny.FogZip as { unzip?: unknown } | undefined;
  if (typeof FogZip?.unzip !== "function") {
    throw new Error("adapter contract: FogZip.unzip missing");
  }

  const FogParser = winAny.FogParser as
    | { FogMap?: { prototype?: { addTile?: unknown } } }
    | undefined;
  if (typeof FogParser?.FogMap?.prototype?.addTile !== "function") {
    throw new Error("adapter contract: FogParser.FogMap.prototype.addTile missing");
  }

  let added = 0;
  // The armed load's; null when none is.
  let settle: ((outcome: LoadOutcome) => void) | null = null;
  let running: Promise<LoadOutcome> | null = null;
  let timer: ReturnType<typeof setTimeout> | undefined;

  const origUnzip = FogZip.unzip as (buf: ArrayBuffer) => unknown[];
  const origAddTile = FogParser.FogMap.prototype.addTile as (
    this: unknown,
    name: string,
    data: Uint8Array,
  ) => boolean;

  FogParser.FogMap.prototype.addTile = function (
    this: unknown,
    name: string,
    data: Uint8Array,
  ): boolean {
    const r = origAddTile.call(this, name, data);
    if (r) added++;
    return r;
  };

  FogZip.unzip = (buf: ArrayBuffer): unknown[] => {
    const mine = settle;
    if (mine == null) return origUnzip(buf);
    // The unzip and the decoding hold the page, so a slow good file would leave the timeout due before its outcome.
    clearTimeout(timer);
    const start = added;
    let entries: unknown[];
    try {
      entries = origUnzip(buf);
    } catch (e) {
      console.warn("crossfog: zip not opened", e instanceof Error ? e.name : typeof e);
      doSettle(mine, { ok: false, reason: unzipFailure(e) });
      throw e;
    }
    setTimeout(() => {
      const failed = failedImport(win);
      const n = added - start;
      const corrupt = damagedTiles(win);
      if (failed) doSettle(mine, { ok: false, reason: failed });
      else if (n > 0)
        doSettle(mine, corrupt > 0 ? { ok: true, tiles: n, corrupt } : { ok: true, tiles: n });
      else doSettle(mine, { ok: false, reason: corrupt > 0 ? "corrupt" : "noTiles" });
    }, 0);
    return entries;
  };

  // Only the load it was meant for: a second unzip call's outcome would otherwise end the next load.
  function doSettle(mine: (outcome: LoadOutcome) => void, outcome: LoadOutcome): void {
    if (settle !== mine) return;
    settle = null;
    running = null;
    mine(outcome);
  }

  return {
    arm(): Promise<LoadOutcome> {
      running = new Promise<LoadOutcome>((resolve) => {
        settle = resolve;
        timer = setTimeout(() => {
          // a file the page could not read never reaches unzip, so only this timeout ends its load
          doSettle(resolve, { ok: false, reason: failedImport(win) ?? "unknown" });
        }, timeoutMs);
      });
      return running;
    },
    running: () => running,
    disarm(): void {
      settle = null;
      running = null;
      clearTimeout(timer);
    },
  };
}

export function loadCopy(
  bytes: Uint8Array,
  name: string,
  deps: {
    zipInput: HTMLInputElement;
    hooks: OutcomeHooks;
    assignFiles: AssignFiles;
  },
): Promise<LoadOutcome> {
  // The hooks cannot tell whose unzip they see, so a second load waits: with the first one's outcome a good backup
  // could be dropped, or a bad one kept.
  const before = deps.hooks.running();
  if (before) return before.then(() => loadCopy(bytes, name, deps));
  const p = deps.hooks.arm();
  try {
    deps.assignFiles(
      deps.zipInput,
      new File([bytes as Uint8Array<ArrayBuffer>], name, { type: "application/zip" }),
    );
    deps.zipInput.dispatchEvent(new Event("change", { bubbles: true }));
  } catch (e) {
    deps.hooks.disarm();
    throw e;
  }
  return p;
}
