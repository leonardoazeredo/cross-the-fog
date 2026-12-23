// FogZip.unzip against made-up archives: every read it makes from an offset the file names is accepted when it
// ends exactly at the end of the file, and refused one byte further with an ordinary Error, not the RangeError a
// DataView throws (the phone app takes that one for a lack of memory).
//   node bench/unzip.test.js
"use strict";
const assert = require("node:assert/strict");
const { unzip } = require("../app/src/unzip.ts");

const MAX32 = 0xffffffff;
const read = (bytes) => unzip(bytes.buffer, { inflateRaw: (d) => d });
const u16 = (v) => Buffer.from(new Uint16Array([v]).buffer);
const u32 = (v) => Buffer.from(new Uint32Array([v]).buffer);
const u64 = (v) => Buffer.from(new BigUint64Array([BigInt(v)]).buffer);
const sig = { eocd: u32(0x06054b50), eocd64: u32(0x06064b50), loc64: u32(0x07064b50), cdir: u32(0x02014b50), local: u32(0x04034b50) };
const zeros = (n) => Buffer.alloc(n);

const eocd = (count, cdOffset) => Buffer.concat([sig.eocd, zeros(6), u16(count), zeros(4), u32(cdOffset), zeros(2)]);
const central = ({ name = "", compSize = 0, size = 0, local = 0, extra = Buffer.alloc(0), extraLen = extra.length } = {}) =>
  Buffer.concat([sig.cdir, zeros(16), u32(compSize), u32(size), u16(name.length), u16(extraLen), zeros(10), u32(local), Buffer.from(name), extra]);
const localHeader = (name = "") => Buffer.concat([sig.local, zeros(22), u16(name.length), zeros(2), Buffer.from(name)]);
const locator = (z64) => Buffer.concat([sig.loc64, zeros(4), u64(z64), zeros(4)]);
const file = (...parts) => new Uint8Array(Buffer.concat(parts));

// What follows the EOCD (in the place of its comment) is where each case's offsets point, so the read under test
// is the last thing in the file.
const AT = 22; // the tail's offset without a ZIP64 locator
const AT64 = 42; // and with one before the EOCD
const plain = (tail) => file(eocd(1, AT), tail);
const zip64 = (tail) => file(locator(AT64), eocd(0xffff, 0), tail);
const field = (value) => Buffer.concat([u16(1), u16(8), u64(value)]);
const oneFile = [{ name: "", data: new Uint8Array(0) }];

const cases = [
  ["ZIP64 record signature", file(locator(AT64), eocd(0xffff, 0), zeros(4)), []],
  ["ZIP64 record", zip64(Buffer.concat([sig.eocd64, zeros(52)])), []],
  ["central directory signature", plain(zeros(4)), []],
  ["central directory header", plain(central()), []],
  ["extra field tag", plain(central({ size: MAX32, extra: Buffer.concat([u16(0x9999), u16(0)]) })), []],
  ["ZIP64 uncompressed size", plain(central({ size: MAX32, extra: field(0) })), []],
  ["ZIP64 compressed size", plain(central({ compSize: MAX32, extra: field(0) })), []],
  ["ZIP64 local offset", plain(central({ local: MAX32, extra: field(0) })), []],
  ["local header signature", plain(Buffer.concat([central({ local: AT + 46 }), zeros(4)])), []],
  ["local header", plain(Buffer.concat([central({ local: AT + 46 }), localHeader()])), oneFile],
];

for (const [what, bytes, entries] of cases) {
  assert.deepEqual(read(bytes), entries, `${what}: a read ending at the end of the file is accepted`);
  assert.throws(() => read(new Uint8Array(bytes.subarray(0, -1))), { name: "Error", message: "Damaged zip file" }, `${what}: one byte further is refused`);
}

{ // a whole ZIP64 archive: count and directory offset from the ZIP64 record, sizes and offset from the extra field
  const name = "Sync/a";
  const data = Buffer.from("made up");
  const local = Buffer.concat([localHeader(name), data]);
  const extra = Buffer.concat([u16(1), u16(24), u64(data.length), u64(data.length), u64(0)]);
  const directory = central({ name, compSize: MAX32, size: MAX32, local: MAX32, extra });
  const record = Buffer.concat([sig.eocd64, zeros(28), u64(1), zeros(8), u64(local.length)]);
  const bytes = file(local, directory, record, locator(local.length + directory.length), eocd(0xffff, MAX32));
  assert.deepEqual(read(bytes), [{ name, data: new Uint8Array(data) }]);
}

console.log("unzip: ok");
