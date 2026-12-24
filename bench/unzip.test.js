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

// A directory entry's name ends in "/" where the read under test is in the entry itself, so no local header is read.
const dir = (fields) => central({ name: "/", ...fields });
const unknownTag = Buffer.concat([u16(0x9999), u16(0)]);
const cases = [
  ["ZIP64 record signature", file(locator(AT64), eocd(0xffff, 20), zeros(4)), []],
  ["ZIP64 record", zip64(Buffer.concat([sig.eocd64, zeros(52)])), []],
  // an end record's signature where the directory should start: the count was too high
  ["central directory signature", plain(sig.eocd64), []],
  ["central directory header", file(eocd(1, AT + 30), localHeader(), central({ local: AT })), oneFile],
  ["extra field tag", plain(dir({ size: MAX32, extra: unknownTag })), []],
  ["ZIP64 uncompressed size", plain(dir({ size: MAX32, extra: field(0) })), []],
  ["ZIP64 compressed size", plain(dir({ compSize: MAX32, extra: field(0) })), []],
  ["ZIP64 local offset", plain(dir({ local: MAX32, extra: field(0) })), []],
  ["local header", plain(Buffer.concat([central({ local: AT + 46 }), localHeader()])), oneFile],
];

const damaged = { name: "Error", message: "Damaged zip file", reason: "corrupt" };
for (const [what, bytes, entries] of cases) {
  assert.deepEqual(read(bytes), entries, `${what}: a read ending at the end of the file is accepted`);
  assert.throws(() => read(new Uint8Array(bytes.subarray(0, -1))), damaged, `${what}: one byte further is refused`);
}
// a wrong signature and a short header are both refused, so this read has no accepted side
assert.throws(() => read(plain(Buffer.concat([central({ local: AT + 46 }), zeros(3)]))), damaged, "local header signature past the end");

assert.throws(() => read(file(zeros(10))), { message: "Not a zip file", reason: "unzip" });
assert.throws(() => read(file(zeros(40))), { message: "No zip end-of-directory found", reason: "unzip" });

// an archive as a zip writer lays it out; `entries` are {name, data, method, signature overrides}, `count` is what the
// end record claims and `after` stands between the directory and it
function archive(entries, count = entries.length, after = Buffer.alloc(0)) {
  const locals = [], directory = [];
  let at = 0;
  for (const { name, data = Buffer.from(name), method = 0, localSig, centralSig } of entries) {
    const local = Buffer.concat([localHeader(name), data]);
    const record = central({ name, compSize: data.length, size: data.length, local: at });
    record.writeUInt16LE(method, 10);
    if (localSig !== undefined) local.writeUInt32LE(localSig, 0);
    if (centralSig !== undefined) record.writeUInt32LE(centralSig, 0);
    locals.push(local);
    directory.push(record);
    at += local.length;
  }
  return file(...locals, ...directory, after, eocd(count, at));
}
const two = [{ name: "a" }, { name: "b" }];
const names = (bytes) => read(bytes).map((e) => e.name);

// nothing is left out without saying so
assert.throws(() => read(archive([two[0], { ...two[1], centralSig: 0 }])), damaged, "a wrong signature in the second directory entry");
assert.throws(() => read(archive([two[0], { ...two[1], localSig: 0 }])), damaged, "a wrong local header signature");
assert.deepEqual(names(archive(two, 1)), ["a", "b"], "a count that is too low leaves nothing out");
assert.deepEqual(names(archive(two, 1000)), ["a", "b"], "a count that is too high stops at the end record");
// past a count that is too low the directory must end as a directory does, or an entry may be lost unsaid
assert.throws(() => read(archive(two, 1, zeros(4))), damaged, "something else after the entries past the count");
for (const [what, record] of [["a ZIP64 end record", sig.eocd64], ["a digital signature", u32(0x05054b50)]]) {
  assert.deepEqual(names(archive(two, 1, Buffer.concat([record, zeros(8)]))), ["a", "b"], `${what} ends the entries past the count`);
}
assert.deepEqual(names(archive(two, 2, zeros(4))), ["a", "b"], "at the count, whatever follows is not looked at");

{ // an entry that cannot be unpacked is handed on by name; the inflater is the one the page ships
  const pako = require("../app/vendor/pako.min.js");
  const deflated = Buffer.from(pako.deflateRaw(Buffer.from("made up ".repeat(20))));
  const unpack = (entry, inflateRaw = (d) => pako.inflateRaw(d)) => unzip(archive([two[0], { name: "x", ...entry }]).buffer, { inflateRaw })[1];
  assert.equal(Buffer.from(unpack({ data: deflated, method: 8 }).data).toString(), "made up ".repeat(20));
  const lost = { name: "x", data: null };
  assert.deepEqual(unpack({ method: 99 }), lost, "an unknown method");
  assert.deepEqual(unpack({ data: Buffer.alloc(8, 0xff), method: 8 }), lost, "damaged data, which pako throws as a string");
  assert.deepEqual(unpack({ data: deflated.subarray(0, 5), method: 8 }), lost, "a cut stream, which pako answers with nothing");
  assert.deepEqual(unpack({ method: 8 }, () => { throw new Error("invalid block type"); }), lost, "damaged data, which fflate throws as an Error");
  for (const fault of [new RangeError("allocation"), new ReferenceError("pako is not defined")]) {
    assert.throws(() => unpack({ method: 8 }, () => { throw fault; }), (e) => e === fault, `a ${fault.name} passes through`);
  }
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
