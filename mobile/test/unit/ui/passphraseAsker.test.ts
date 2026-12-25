import { expect, it } from "vitest";
import type { PassphraseRequest } from "../../../src/ui/PassphraseDialog.js";
import { createPassphraseAsker } from "../../../src/ui/passphraseAsker.js";

function asker() {
  const drawn: (PassphraseRequest | null)[] = [];
  return { drawn, passphrases: createPassphraseAsker((request) => drawn.push(request)) };
}

it("draws a dialog, takes it away with the answer, and asks again", async () => {
  const { drawn, passphrases } = asker();
  for (const mode of ["backup", "restore"] as const) {
    const asked = passphrases.ask(mode);
    expect(drawn.at(-1)?.mode).toBe(mode);
    drawn.at(-1)?.resolve({ kind: "passphrase", passphrase: "made-up words" });
    expect(await asked).toEqual({ kind: "passphrase", passphrase: "made-up words" });
    expect(drawn.at(-1)).toBeNull();
  }
});

it("answers with a cancel when its screen goes, and draws nothing after it", async () => {
  const { drawn, passphrases } = asker();
  const asked = passphrases.ask("restore");
  passphrases.end();
  expect(await asked).toBeNull();
  expect(drawn).toHaveLength(2);
  expect(await passphrases.ask("backup")).toBeNull();
  expect(drawn).toHaveLength(2);
});

it("waits for the answer of another app no longer than its screen is there", async () => {
  const { drawn, passphrases } = asker();
  expect(await passphrases.untilEnd(Promise.resolve("picked"))).toBe("picked");
  await expect(passphrases.untilEnd(Promise.reject(new Error("no picker")))).rejects.toThrow(
    "no picker",
  );

  let fail = (_e: Error) => {};
  const waits = passphrases.untilEnd(
    new Promise<string>((_, reject) => {
      fail = reject;
    }),
  );
  passphrases.end();
  expect(await waits).toBeNull();
  // Nobody is left to hear of it, and vitest fails for a rejection that nothing handles.
  fail(new Error("late"));
  expect(drawn).toEqual([]);
});
