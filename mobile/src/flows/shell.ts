import type { FileStore } from "../fog/fileStore.js";
import { createReloadGuard, type ReloadGuard } from "../fog/reloadGuard.js";
import { createFogStore, type FogStore } from "../fog/store.js";
import { createRestoreHold, type RestoreHold } from "./handOff.js";
import { warnClass } from "./warn.js";

export interface ShellDeps {
  /** Opens the folder of the saved fog. */
  openFolder(): FileStore;
  sha256Hex(bytes: Uint8Array): Promise<string>;
  now(): number;
}

/** What the flows of every screen share. */
export interface Shell {
  fs: FileStore;
  store: FogStore;
  guard: ReloadGuard;
  hold: RestoreHold;
  /**
   * Clears the temporary folders for the first screen. A later one clears nothing, since a backup, a restore or an export
   * of the screen before it can still be using them. A task that fails is logged and stops nothing.
   */
  cleanOnce(tasks: (() => unknown)[]): void;
}

async function clean(task: () => unknown): Promise<void> {
  try {
    await task();
  } catch (e) {
    warnClass("shell", "could not clear a temporary folder", e);
  }
}

/** Every screen gets its shell from the function this returns, and it is the same one for all of them. */
export function createShell(deps: ShellDeps): () => Shell {
  let shell: Shell | undefined;

  function make(): Shell {
    const fs = deps.openFolder();
    let cleaned = false;
    return {
      fs,
      store: createFogStore(fs, deps),
      guard: createReloadGuard(fs),
      hold: createRestoreHold(),
      cleanOnce(tasks) {
        if (cleaned) return;
        cleaned = true;
        for (const task of tasks) void clean(task);
      },
    };
  }

  return () => {
    shell ??= make();
    return shell;
  };
}
