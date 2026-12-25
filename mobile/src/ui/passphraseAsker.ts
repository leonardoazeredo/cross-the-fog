import type { PassphraseRequest } from "./PassphraseDialog.js";
import type { PassphraseAnswer } from "./passphraseForm.js";

/** One screen's way to ask for a passphrase, so that its request can end with it. */
interface PassphraseAsker {
  ask(mode: PassphraseRequest["mode"]): Promise<PassphraseAnswer | null>;
  /** What another app answers, or null once the screen is gone: a restore needs a yes of this screen after it to finish. */
  untilEnd<T>(answer: Promise<T>): Promise<T | null>;
  end(): void;
}

/** `show` draws the dialog of a request, and none for null. */
export function createPassphraseAsker(
  show: (request: PassphraseRequest | null) => void,
): PassphraseAsker {
  let open: PassphraseRequest | null = null;
  let ended = false;
  let tellGone = (_: null): void => {};
  const gone = new Promise<null>((resolve) => {
    tellGone = resolve;
  });
  return {
    ask(mode) {
      // The screen that would draw the dialog is gone. A restore that waited for an answer would hold back the walks of
      // every later screen.
      if (ended) return Promise.resolve(null);
      return new Promise((resolve) => {
        open = {
          mode,
          resolve(answer) {
            open = null;
            show(null);
            resolve(answer);
          },
        };
        show(open);
      });
    },
    untilEnd: (answer) => Promise.race([answer, gone]),
    end() {
      ended = true;
      tellGone(null);
      open?.resolve(null);
    },
  };
}
