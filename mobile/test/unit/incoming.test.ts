import { beforeEach, describe, expect, it } from "vitest";
import type { SourceFile } from "../../src/fog/store.js";
import {
  acceptIncoming,
  disposableCopy,
  fileFromSystemPath,
  filesFromShareIntent,
  nameFromFileUrl,
} from "../../src/import/incoming.js";
import { enqueueIncoming, subscribeIncoming } from "../../src/import/incomingQueue.js";

beforeEach(() => {
  subscribeIncoming(() => {})(); // drain any files left in the queue by the previous test
});

it.each([
  ["Backup.ZIP", true],
  ["fog.zip", true],
  ["fog.Zip", true],
  ["backup.zip.txt", false],
  ["photo.jpg", false],
  ["backup", false],
  ["", false],
])("RF5: acceptIncoming(%j) is %s", (name, ok) => expect(acceptIncoming(name)).toBe(ok));

it("reads names from file URLs", () =>
  expect(
    nameFromFileUrl(
      "file:///var/mobile/Containers/Data/Application/X/Documents/Inbox/My%20Fog.zip",
    ),
  ).toBe("My Fog.zip"));

it("takes only file URLs from the system", () => {
  expect(fileFromSystemPath("file:///x/Inbox/a.zip")).toEqual({
    uri: "file:///x/Inbox/a.zip",
    name: "a.zip",
  });
  expect(fileFromSystemPath("crossfog://about")).toBeNull();
  expect(fileFromSystemPath("/")).toBeNull();
});

it("RF5: accepts files shared as application/octet-stream", () =>
  expect(
    filesFromShareIntent([
      {
        path: "/data/user/0/codes.madera.crossfog/cache/fog.zip",
        fileName: "fog.zip",
        mimeType: "application/octet-stream",
      },
    ]),
  ).toEqual([{ uri: "file:///data/user/0/codes.madera.crossfog/cache/fog.zip", name: "fog.zip" }]));

describe("disposableCopy", () => {
  const CACHE = "file:///data/user/0/codes.madera.crossfog/cache/";
  const PICKED = `${CACHE}DocumentPicker/`;
  const INBOX = "file:///app/Documents/Inbox/";
  const folders = { picked: PICKED, inbox: null };
  const COPY = "0b1c5a52-6b1e-4c0e-9a57-2f1f0f5f8f11.zip";
  const own = (uri: string): SourceFile => ({ uri, name: "fog.zip", ownCopy: true });

  it.each([
    [COPY, COPY],
    // the picker takes the ending from the document's name
    ["0b1c5a52.zip%20(1)", "0b1c5a52.zip (1)"],
    ["0b1c5a52.%C3%A9", "0b1c5a52.\u00e9"],
    ["0b1c5a52.", "0b1c5a52."],
    ["a..zip", "a..zip"],
  ])("names a copy in the picker's folder (%s)", (last, name) =>
    expect(disposableCopy(own(PICKED + last), folders)).toEqual({ folder: PICKED, name }),
  );

  const kept: [string, string][] = [
    ["the folder itself", PICKED],
    ["the folder without its slash", PICKED.slice(0, -1)],
    ["the folder as a dot", `${PICKED}.`],
    ["the cache", `${CACHE}${COPY}`],
    ["another folder in the cache", `${CACHE}backup/${COPY}`],
    ["a folder whose name only begins like the picker's", `${CACHE}DocumentPicker2/${COPY}`],
    ["the picker's folder in another case", `${CACHE}documentpicker/${COPY}`],
    ["a folder in the picker's folder", `${PICKED}sub/${COPY}`],
    ["an encoded slash", `${PICKED}sub%2F${COPY}`],
    ["an encoded slash in lower case", `${PICKED}sub%2f${COPY}`],
    ["the slash before the name encoded", `${CACHE}DocumentPicker%2F${COPY}`],
    ["a doubled slash", `${PICKED}/${COPY}`],
    ["the folder above", `${PICKED}..`],
    ["the folder above, one dot encoded", `${PICKED}.%2e`],
    ["the folder above, both dots encoded", `${PICKED}%2E%2E`],
    ["a file in the folder above", `${PICKED}../${COPY}`],
    ["a file in the folder above, encoded", `${PICKED}%2e%2e%2F${COPY}`],
    ["a file in the folder above, encoded twice", `${PICKED}%252e%252e%252F${COPY}`],
    ["a way out and back", `${PICKED}../DocumentPicker/${COPY}`],
    ["a hidden file", `${PICKED}.zip`],
    ["a backslash", `${PICKED}sub\\${COPY}`],
    ["an encoded backslash", `${PICKED}sub%5C${COPY}`],
    ["a query", `${PICKED}${COPY}?a=1`],
    ["an encoded question mark", `${PICKED}a%3F.zip`],
    ["a fragment", `${PICKED}${COPY}#a`],
    ["an encoded hash", `${PICKED}a%23.zip`],
    ["a percent sign that encodes nothing", `${PICKED}100%.zip`],
    ["bytes that are no text", `${PICKED}%ff.zip`],
    ["a host", `file://host${PICKED.slice("file://".length)}${COPY}`],
    ["localhost", `file://localhost${PICKED.slice("file://".length)}${COPY}`],
    ["one slash after the scheme", `file:${PICKED.slice("file://".length)}${COPY}`],
    ["four slashes after the scheme", `file:///${PICKED.slice("file://".length)}${COPY}`],
    ["the scheme in upper case", `FILE${PICKED.slice("file".length)}${COPY}`],
    ["a bare path", `${PICKED.slice("file://".length)}${COPY}`],
    ["a space before the scheme", ` ${PICKED}${COPY}`],
    ["another app's document", "content://com.android.providers.downloads/1"],
    ["the Download folder", `file:///storage/emulated/0/Download/${COPY}`],
    ["the Inbox where there is none", `${INBOX}fog.zip`],
    ["nothing", ""],
  ];

  it.each(kept)("keeps what is outside the picker's folder or unclear: %s", (_, uri) =>
    expect(disposableCopy(own(uri), folders)).toBeNull(),
  );

  it.each([["the picker's folder", PICKED + COPY], ...kept])(
    "keeps a file that the app did not copy, whatever its address: %s",
    (_, uri) => expect(disposableCopy({ uri, name: "fog.zip" }, folders)).toBeNull(),
  );

  it("names a file in the Inbox where there is one, by the same check on the address", () => {
    const withInbox = { ...folders, inbox: INBOX };
    const inInbox = (last: string) =>
      disposableCopy({ uri: INBOX + last, name: "fog.zip" }, withInbox);
    expect(inInbox("My%20Fog.zip")).toEqual({ folder: INBOX, name: "My Fog.zip" });
    expect(inInbox("sub%2Ffog.zip")).toBeNull();
    expect(inInbox("..")).toBeNull();
    expect(disposableCopy({ uri: PICKED + COPY, name: "fog.zip" }, withInbox)).toBeNull();
    expect(disposableCopy(own(PICKED + COPY), withInbox)).toEqual({ folder: PICKED, name: COPY });
  });
});

it("does not take a shared or opened file for a copy of the app's own", () => {
  const shared = { path: "file:///x/a.zip", fileName: "a.zip", ownCopy: true };
  expect(filesFromShareIntent([shared])).toEqual([{ uri: "file:///x/a.zip", name: "a.zip" }]);
  expect(fileFromSystemPath("file:///x/a.zip")).toEqual({ uri: "file:///x/a.zip", name: "a.zip" });
});

it("replays files queued before the shell subscribed", () => {
  const file: SourceFile = { uri: "file:///x/a.zip", name: "a.zip" };
  enqueueIncoming(file);
  const received: SourceFile[] = [];
  const unsub = subscribeIncoming((f) => received.push(f));
  expect(received).toEqual([file]);
  unsub();
});

it("keeps a content:// share as is instead of turning it into an invalid file URL", () => {
  expect(filesFromShareIntent([{ path: "content://media/external/downloads/96" }])).toEqual([
    { uri: "content://media/external/downloads/96", name: "96" },
  ]);
  expect(
    filesFromShareIntent([
      { path: "content://x/y", fileName: "Backup.zip", mimeType: "application/zip" },
    ]),
  ).toEqual([{ uri: "content://x/y", name: "Backup.zip" }]);
});

it("does not throw on a share path it cannot parse as a URL", () => {
  expect(() => filesFromShareIntent([{ path: "weird path with spaces" }])).not.toThrow();
});
