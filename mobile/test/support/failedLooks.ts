import type { MemoryFileStore } from "./memoryFileStore.js";

/** How a look at the folder fails: Expo says that nothing is there, or it throws. */
export type Failure = "nothing" | "throws";

/**
 * The nth look from now on fails. Expo's `remove`, `createText` and `rename` look first too: a `remove` that finds
 * nothing leaves the file, and the other two are then refused by the move, as they are here when the target is there.
 */
export function failLook(fs: MemoryFileStore, nth: number, how: Failure): { reached(): boolean } {
  let looks = 0;
  function wrap<K extends "list" | "exists" | "readText" | "remove" | "createText" | "rename">(
    op: K,
    nothing: (() => unknown) | null,
  ): void {
    const real = fs[op].bind(fs) as (...args: string[]) => Promise<unknown>;
    fs[op] = (async (...args: string[]) => {
      if (++looks !== nth) return real(...args);
      if (how === "throws") throw new TypeError("path detail");
      return nothing ? nothing() : real(...args);
    }) as unknown as MemoryFileStore[K];
  }
  wrap("list", () => []);
  wrap("exists", () => false);
  wrap("readText", () => null);
  wrap("remove", () => undefined);
  wrap("createText", null);
  wrap("rename", null);
  return { reached: () => looks >= nth };
}
