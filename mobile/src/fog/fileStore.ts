export interface FileStore {
  /** Also empty when the folder could not be listed. */
  list(): Promise<string[]>;
  /** Also false when the look itself fails, so a "no" alone must never lead to a delete. */
  exists(name: string): Promise<boolean>;
  /** Null when `exists` says no. */
  readText(name: string): Promise<string | null>;
  createText(name: string, text: string): Promise<void>;
  readBytes(name: string): Promise<Uint8Array>;
  readRange(name: string, offset: number, length: number): Promise<Uint8Array>;
  size(name: string): Promise<number>;
  importFrom(sourceUri: string, name: string): Promise<void>;
  rename(from: string, to: string): Promise<void>;
  /** Nothing to do for a file that is not there. Throws when it stays, unless two looks after the failed delete miss it. */
  remove(name: string): Promise<void>;
}

export class FileExistsError extends Error {}
