import { expect, it, vi } from "vitest";

const native = vi.hoisted(() => ({
  pairWatch: vi.fn(() => new Promise<void>(() => {})),
  cancelPairWatch: vi.fn(async () => {}),
}));
vi.mock("../../../src/platform/platformModule", () => native);

const { pairing } = await import("../../../src/flows/nativePairing");

it("knows, in a later opening, of the pairing an earlier one began", async () => {
  vi.useFakeTimers();
  const first = pairing.open(() => {});
  first.scanned("made-up a");
  await vi.advanceTimersByTimeAsync(0);
  expect(native.pairWatch).toHaveBeenCalledTimes(1);
  first.leave();
  expect(native.cancelPairWatch).toHaveBeenCalledTimes(1);

  const again = await import("../../../src/flows/nativePairing");
  again.pairing.open(() => {}).scanned("made-up b");
  await vi.advanceTimersByTimeAsync(1000);
  expect(native.pairWatch).toHaveBeenCalledTimes(1);
  vi.useRealTimers();
});
