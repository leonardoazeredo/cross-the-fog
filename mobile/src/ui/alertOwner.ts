import { COPY } from "../copy.js";

export type NativeButton = { text: string; style?: "cancel"; onPress: () => void };

interface AlertDeps {
  show: (
    title: string,
    message: string | undefined,
    buttons: NativeButton[] | undefined,
    onDismiss: () => void,
  ) => void;
  inFront: () => boolean;
  onFront: (listener: () => void) => void;
}

/** One screen's way to raise alerts, so that its questions can end with it. */
interface ShellAlerts {
  confirm: (title: string, message: string | undefined, confirmLabel: string) => Promise<boolean>;
  result: (text: string) => void;
  end: () => void;
}

interface Raised {
  show: () => void;
  waiting: boolean;
  question?: { shell: ShellAlerts; refuse: () => void };
}

/**
 * Android dismisses the open alert when another is shown, and drops one raised while the app is not in
 * front. Neither case presses a button (a replaced alert may still report a dismissal). So one owner
 * hands alerts over, one at a time.
 */
export function createAlertOwner(deps: AlertDeps): { shell: () => ShellAlerts } {
  // The last alert raised. Anything reported for an earlier one is ignored.
  let current: Raised | null = null;

  function raise(alert: Raised): void {
    const replaced = current;
    current = alert;
    replaced?.question?.refuse();
    if (!alert.waiting) alert.show();
  }

  deps.onFront(() => {
    if (!current?.waiting) return;
    current.waiting = false;
    current.show();
  });

  return {
    shell() {
      let ended = false;
      const shell: ShellAlerts = {
        confirm(title, message, confirmLabel) {
          // Before raise(): a refused question must not replace the live screen's one.
          if (ended) return Promise.resolve(false);
          return new Promise((resolve) => {
            const settle = (answer: boolean): void => {
              if (current !== alert) return;
              current = null;
              resolve(answer);
            };
            const alert: Raised = {
              waiting: !deps.inFront(),
              question: { shell, refuse: () => resolve(false) },
              show: () =>
                deps.show(
                  title,
                  message,
                  [
                    { text: COPY.cancel, style: "cancel", onPress: () => settle(false) },
                    { text: confirmLabel, onPress: () => settle(true) },
                  ],
                  () => settle(false),
                ),
            };
            raise(alert);
          });
        },
        result(text) {
          raise({
            waiting: !deps.inFront(),
            // As the message, since Android cuts a title after two lines. Nothing hangs on a result, so its
            // dismissal changes nothing.
            show: () => deps.show("", text, undefined, () => {}),
          });
        },
        end() {
          ended = true;
          if (current?.question?.shell !== shell) return;
          current.question.refuse();
          current = null;
        },
      };
      return shell;
    },
  };
}
