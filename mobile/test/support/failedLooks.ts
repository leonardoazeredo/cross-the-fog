import { FileExistsError } from "../../src/fog/fileStore.js";
import type { MemoryFileStore } from "./memoryFileStore.js";

/** How a look at the folder fails: Expo says that nothing is there, or it throws. */
export type Failure = "nothing" | "throws";

export interface Faults {
  /**
   * The looks that fail: `times` in a row (1 when left out), from the `nth` from now on, and the one that is number `also`;
   * only those `at` one file count.
   */
  look?: { nth: number; times?: number; also?: number; how: Failure; at?: string };
  /** The `nth` write or delete from now on throws, and has its effect all the same when `after`. */
  write?: { nth: number; after: boolean };
}

/**
 * Gives the store the looks that Expo makes, and has some of them fail. `readText` goes by a look of its own.
 * `createText` and `rename` make two, one in expoFileStore.ts and one in Expo's move, which replaces a target that
 * neither has seen; a copy makes one. `remove` makes one in Expo's delete, two more when that did not delete, and tries
 * again when one of them finds the file.
 */
export function failAt(
  fs: MemoryFileStore,
  { look: bad, write: badWrite }: Faults,
): { looks(): number; writes(): number; stop(): void } {
  const { files } = fs;
  const { list, exists, readText, createText, importFrom, rename, remove } = fs;
  const real = { list, exists, readText, createText, importFrom, rename, remove };
  let looks = 0;
  let writes = 0;

  function look<T>(answer: () => T, nothing: T, name?: string): T {
    if (bad?.at !== undefined && bad.at !== name) return answer();
    looks++;
    if (!bad) return answer();
    const inRow = looks >= bad.nth && looks < bad.nth + (bad.times ?? 1);
    if (!inRow && looks !== bad.also) return answer();
    if (bad.how === "throws") throw new TypeError("path detail");
    return nothing;
  }
  async function write(effect: () => unknown): Promise<void> {
    const fails = ++writes === badWrite?.nth;
    if (!fails || badWrite?.after) await effect();
    if (fails) throw new Error("disk full");
  }
  const seen = (name: string) => look(() => files.has(name), false, name);
  function refuseIfSeen(name: string): void {
    if (seen(name)) throw new FileExistsError(name);
  }
  async function move(from: string, to: string): Promise<void> {
    refuseIfSeen(to);
    await write(() => {
      const data = files.get(from);
      if (!data) throw new Error(`not found: ${from}`);
      files.delete(from);
      files.set(to, data);
    });
  }

  Object.assign(fs, {
    list: async () => look(() => [...files.keys()], []),
    exists: async (name) => seen(name),
    readText: async (name) => (seen(name) ? readText.call(fs, name) : null),
    async createText(name, text) {
      refuseIfSeen(name);
      await write(() => files.set(`${name}.tmp`, new TextEncoder().encode(text)));
      await move(`${name}.tmp`, name);
    },
    async importFrom(uri, name) {
      refuseIfSeen(name);
      await write(() => importFrom.call(fs, uri, name));
    },
    async rename(from, to) {
      refuseIfSeen(to);
      await move(from, to);
    },
    async remove(name) {
      const tryDelete = async () => {
        if (!seen(name)) throw new Error("does not exist");
        await write(() => files.delete(name));
      };
      try {
        await tryDelete();
      } catch {
        if (seen(name) || seen(name)) await tryDelete();
      }
    },
  } satisfies Partial<MemoryFileStore>);
  return { looks: () => looks, writes: () => writes, stop: () => void Object.assign(fs, real) };
}
