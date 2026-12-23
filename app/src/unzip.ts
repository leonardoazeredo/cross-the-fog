// Minimal in-browser ZIP reader, enough to open a Fog of World backup .zip.
// Reads the central directory (authoritative for sizes/offsets), then extracts each
// entry. Supports the two methods real backups use: stored (0) and deflate (8),
// with `opts.inflateRaw` for the latter. Handles ZIP64 for the archive that needs it
// (a big traveller's Sync folder can exceed the 16-bit entry count / 4 GB fields).
//
// Returns [{ name, data }], one entry per file (directories skipped). `data` is the raw
// file content (for fog tiles itself zlib-compressed, so the caller inflates it in turn),
// or null for an entry that cannot be unpacked. An archive whose structure is broken is
// refused whole: an entry left out unsaid would load a partial backup as a whole one.
// Errors thrown on purpose carry a `reason`, "unzip" (no zip at all) or "corrupt".
//
// `opts.inflateRaw` is the raw-deflate inflater (pako's, on the page); it is called only for a deflated entry.
const SIG_EOCD = 0x06054b50;
const SIG_EOCD64 = 0x06064b50;
const SIG_LOC64 = 0x07064b50;
const SIG_CDIR = 0x02014b50;
const SIG_LOCAL = 0x04034b50;
const SIG_DIGITAL_SIGNATURE = 0x05054b50;
const decoder = new TextDecoder("utf-8");

export interface ZipEntry {
  name: string;
  data: Uint8Array | null;
}

export interface UnzipOptions {
  inflateRaw(data: Uint8Array): Uint8Array;
}

const refused = (reason: "unzip" | "corrupt", message: string) =>
  Object.assign(new Error(message), { reason });
const damaged = () => refused("corrupt", "Damaged zip file");

// pako throws strings for damaged data and returns nothing for a stream cut short. Lack of memory and a
// missing inflater are not the entry's fault.
function inflate(comp: Uint8Array, opts: UnzipOptions): Uint8Array | null {
  try {
    return opts.inflateRaw(comp) || null;
  } catch (e) {
    if (e instanceof RangeError || e instanceof ReferenceError) throw e;
    return null;
  }
}

export function unzip(buffer: ArrayBuffer, opts: UnzipOptions): ZipEntry[] {
  const dv = new DataView(buffer);
  const u8 = new Uint8Array(buffer);
  const n = buffer.byteLength;
  if (n < 22) throw refused("unzip", "Not a zip file");
  // Every offset comes from the file. A DataView read past the end throws a RangeError, which the phone app
  // takes for a lack of memory, so a read outside the file is refused here with an ordinary Error.
  const need = (offset: number, length: number): void => {
    if (offset + length > n) throw damaged();
  };

  // Find the End Of Central Directory record (scan back over the max comment length).
  let eocd = -1;
  const min = Math.max(0, n - 22 - 65535);
  for (let i = n - 22; i >= min; i--) {
    if (dv.getUint32(i, true) === SIG_EOCD) {
      eocd = i;
      break;
    }
  }
  if (eocd < 0) throw refused("unzip", "No zip end-of-directory found");

  let cdOffset = dv.getUint32(eocd + 16, true);
  let cdCount = dv.getUint16(eocd + 10, true);

  // ZIP64: the 32-bit fields saturate to 0xff… and the real values live in the
  // ZIP64 EOCD, located via the locator record just before the EOCD.
  if (cdOffset === 0xffffffff || cdCount === 0xffff) {
    const loc = eocd - 20;
    if (loc >= 0 && dv.getUint32(loc, true) === SIG_LOC64) {
      const z64 = Number(dv.getBigUint64(loc + 8, true));
      need(z64, 4);
      if (dv.getUint32(z64, true) === SIG_EOCD64) {
        need(z64, 56);
        cdCount = Number(dv.getBigUint64(z64 + 32, true));
        cdOffset = Number(dv.getBigUint64(z64 + 48, true));
      }
    }
  }

  const files: ZipEntry[] = [];
  let p = cdOffset;
  // Entries are read past the count too: a 16-bit count can wrap, and the rest must not be left out.
  for (let e = 0; ; e++) {
    if (e >= cdCount) {
      const sig = p + 4 <= n ? dv.getUint32(p, true) : null;
      if (sig !== SIG_CDIR) {
        // Once an entry past the count has been read the count is known to be low, so the directory has to end as
        // one does. At the count itself nothing after it is looked at.
        const ends = sig === SIG_EOCD || sig === SIG_EOCD64 || sig === SIG_DIGITAL_SIGNATURE;
        if (e > cdCount && !ends) throw damaged();
        break;
      }
    } else {
      need(p, 4);
      const sig = dv.getUint32(p, true);
      // an end record here means only that the count was too high
      if (sig === SIG_EOCD || sig === SIG_EOCD64) break;
      if (sig !== SIG_CDIR) throw damaged();
    }
    need(p, 46);
    const method = dv.getUint16(p + 10, true);
    let compSize = dv.getUint32(p + 20, true);
    let uncompSize = dv.getUint32(p + 24, true);
    const nameLen = dv.getUint16(p + 28, true);
    const extraLen = dv.getUint16(p + 30, true);
    const commentLen = dv.getUint16(p + 32, true);
    let localOffset = dv.getUint32(p + 42, true);
    const name = decoder.decode(u8.subarray(p + 46, p + 46 + nameLen));

    // Pull true sizes/offset from the ZIP64 extra field when the base fields saturate.
    if (compSize === 0xffffffff || uncompSize === 0xffffffff || localOffset === 0xffffffff) {
      let ep = p + 46 + nameLen;
      const eend = ep + extraLen;
      while (ep + 4 <= eend) {
        need(ep, 4);
        const tag = dv.getUint16(ep, true),
          sz = dv.getUint16(ep + 2, true);
        if (tag === 0x0001) {
          let fp = ep + 4;
          if (uncompSize === 0xffffffff) {
            need(fp, 8);
            uncompSize = Number(dv.getBigUint64(fp, true));
            fp += 8;
          }
          if (compSize === 0xffffffff) {
            need(fp, 8);
            compSize = Number(dv.getBigUint64(fp, true));
            fp += 8;
          }
          if (localOffset === 0xffffffff) {
            need(fp, 8);
            localOffset = Number(dv.getBigUint64(fp, true));
            fp += 8;
          }
          break;
        }
        ep += 4 + sz;
      }
    }

    p += 46 + nameLen + extraLen + commentLen;
    if (name.endsWith("/")) continue; // directory entry

    // The central directory doesn't give the data offset directly, so read the local
    // header (whose name/extra lengths may differ) to find where the bytes start.
    need(localOffset, 4);
    if (dv.getUint32(localOffset, true) !== SIG_LOCAL) throw damaged();
    need(localOffset, 30);
    const lNameLen = dv.getUint16(localOffset + 26, true);
    const lExtraLen = dv.getUint16(localOffset + 28, true);
    const dataStart = localOffset + 30 + lNameLen + lExtraLen;
    const comp = u8.subarray(dataStart, dataStart + compSize);

    let data: Uint8Array | null = null; // stays null for an unsupported compression method
    if (method === 0) data = comp.slice();
    else if (method === 8) data = inflate(comp, opts);
    files.push({ name, data });
  }
  return files;
}

// What the page's `window.FogZip` is made of; pageGlobals.ts gives `unzip` the page's inflater.
export const FogZip = { unzip };
