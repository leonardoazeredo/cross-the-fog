import * as fflate from "fflate";
import { type PageWindow, pageGlobals } from "../../../../app/src/pageGlobals.ts";

// installFakeUpstream sets the converted modules' page globals on the test window as engine.ts does (these
// include ImportMessages) and wires up the same "zip input change" listener the real app uses. pako is
// shimmed with fflate since pako is not available in Node.
export function installFakeUpstream(win: Window, doc: Document): void {
  const winAny = win as unknown as Record<string, unknown>;

  winAny.pako = {
    inflateRaw: (data: Uint8Array) => fflate.inflateSync(data),
    inflate: (data: Uint8Array) => fflate.unzlibSync(data),
  };

  // The page's engine.ts assigns the converted modules' page globals this way (and binds Overpass to its window); the modules are imported here, so they are the code the page runs.
  Object.assign(winAny, pageGlobals(winAny as PageWindow));

  const FogParser = winAny.FogParser as {
    FogMap: new () => { addTile(name: string, data: Uint8Array): boolean };
  };
  const FogZip = winAny.FogZip as {
    unzip(buf: ArrayBuffer): Array<{ name: string; data: Uint8Array | null }>;
  };

  const ImportMessages = winAny.ImportMessages as {
    tally(): { added: number; corrupt: number };
    decode(t: unknown, name: string, bytes: Uint8Array | null, env: unknown): void;
  };
  const parseTileId = (FogParser as unknown as { parseTileId(name: string): number | null })
    .parseTileId;

  const fogMap = new FogParser.FogMap();
  // main.js publishes the damaged-tile count of the latest import here, and what stopped it; the loader hook reads both
  const importStats = { corrupt: 0, failed: "" };
  winAny.CrossfogPage = { lastImport: importStats };
  const importFailure = (e: unknown) => (e instanceof RangeError ? "memory" : "unknown");
  const pako = winAny.pako as { inflate(data: Uint8Array): Uint8Array };

  doc.getElementById("zip")?.addEventListener("change", async (e) => {
    const file = (e.target as HTMLInputElement).files?.[0];
    if (!file) return;
    importStats.corrupt = 0;
    importStats.failed = "";
    let entries: Array<{ name: string; data: Uint8Array | null }>;
    try {
      entries = FogZip.unzip(await file.arrayBuffer());
    } catch (e) {
      importStats.failed = importFailure(e);
      return;
    }
    const tally = ImportMessages.tally();
    try {
      for (const ent of entries) {
        const base = ent.name.split(/[\\/]/).pop() ?? "";
        ImportMessages.decode(tally, base, ent.data, {
          fogMap,
          inflate: (bytes: Uint8Array) => pako.inflate(bytes),
          parseTileId,
          tileName: (winAny.FogWriter as { tileName(id: number): string }).tileName,
        });
      }
    } catch (e) {
      importStats.failed = importFailure(e);
      return;
    }
    importStats.corrupt = tally.corrupt;
  });
}
