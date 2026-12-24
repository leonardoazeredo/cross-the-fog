import { createNativeWatchLink } from "../link/watchLink.js";
import { createPairingFlow } from "./pairing.js";

// One for the whole process: a pairing outlives its screen, and the next screen must know of it.
export const pairing = createPairingFlow(createNativeWatchLink());
