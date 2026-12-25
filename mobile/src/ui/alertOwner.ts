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
  /**
   * A text that must not be missed: it waits for a question that is open, and one that takes its place brings it back when
   * it is answered. `read` is called only when its button was pressed: Android also dismisses an alert by itself. `due` is
   * asked before each showing, since a restore can have made the text untrue while it waited; it is dropped then.
   */
  notice: (text: string, read: () => void, due: () => boolean) => void;
  end: () => void;
}

interface Raised {
  show: () => void;
  waiting: boolean;
  question?: { shell: ShellAlerts; refuse: () => void };
  /** Only a notice has it. */
  due?: () => boolean;
}

// What React Native puts on an alert that is given no button; a press on that one is not reported.
const OK = "OK";

/**
 * Android dismisses the open alert when another is shown, and drops one raised while the app is not in
 * front. Neither case presses a button (a replaced alert may still report a dismissal). So one owner
 * hands alerts over, one at a time.
 */
export function createAlertOwner(deps: AlertDeps): { shell: () => ShellAlerts } {
  // The last alert raised. Anything reported for an earlier one is ignored.
  let current: Raised | null = null;
  /** A notice that waits until the question in front of it is answered. */
  let held: Raised | null = null;

  function raise(alert: Raised): void {
    const replaced = current;
    current = alert;
    replaced?.question?.refuse();
    if (replaced?.due) held = alert.due ? null : replaced;
    if (!alert.waiting) alert.show();
  }

  /** The current alert was answered or read. */
  function close(): void {
    const next = held;
    current = null;
    held = null;
    if (!next?.due?.()) return;
    next.waiting = !deps.inFront();
    raise(next);
  }

  deps.onFront(() => {
    if (!current?.waiting) return;
    if (current.due?.() === false) {
      current = null;
      return;
    }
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
              resolve(answer);
              close();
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
        notice(text, read, due) {
          const alert: Raised = {
            waiting: !deps.inFront(),
            due,
            show: () =>
              // As the message: Android cuts a title after two lines, and this text must be read whole.
              deps.show(
                "",
                text,
                [
                  {
                    text: OK,
                    onPress: () => {
                      if (current !== alert) return;
                      close();
                      read();
                    },
                  },
                ],
                () => {},
              ),
          };
          if (current?.question) held = alert;
          else if (due()) raise(alert);
        },
        end() {
          ended = true;
          if (current?.question?.shell !== shell) return;
          current.question.refuse();
          close();
        },
      };
      return shell;
    },
  };
}
