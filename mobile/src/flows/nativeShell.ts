import { Directory, Paths } from "expo-file-system";
import { createExpoFileStore } from "../platform/expoFileStore.js";
import { sha256Hex } from "../platform/sha256.js";
import { createShell } from "./shell.js";

// One for the whole process: Android can make the screen again while the flows of the old one go on. Two stores would not
// wait for each other, and the clean-up of the second could take the zip that the first is about to name.
export const openShell = createShell({
  openFolder: () => createExpoFileStore(new Directory(Paths.document, "fog")),
  sha256Hex,
  now: Date.now,
});
