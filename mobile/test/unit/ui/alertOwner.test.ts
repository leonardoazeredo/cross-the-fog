import { describe, expect, it } from "vitest";
import { createAlertOwner, type NativeButton } from "../../../src/ui/alertOwner.js";

interface Shown {
  title: string;
  message: string | undefined;
  buttons: NativeButton[] | undefined;
  dismiss(): void;
}

// React Native dismisses the open alert on a new one; this stand-in does not, so a test that needs the dismissal calls dismiss() itself.
function standIn() {
  const shown: Shown[] = [];
  let active = true;
  let listener = (): void => {};
  const owner = createAlertOwner({
    show: (title, message, buttons, onDismiss) => {
      shown.push({ title, message, buttons, dismiss: onDismiss });
    },
    inFront: () => active,
    onFront: (l) => {
      listener = l;
    },
  });
  return {
    owner,
    shown,
    /** A question by its title, a result or a notice by its message. */
    texts: () => shown.map((s) => s.title || s.message),
    leave() {
      active = false;
    },
    back() {
      active = true;
      listener();
    },
  };
}

function press(alert: Shown | undefined, label: string): void {
  const button = alert?.buttons?.find((b) => b.text === label);
  if (button === undefined) throw new Error(`no button ${label}`);
  button.onPress();
}

/** Holds the question's answer once it settles; empty until then. */
function watch(question: Promise<boolean>): boolean[] {
  const settled: boolean[] = [];
  void question.then((v) => settled.push(v));
  return settled;
}

const flush = () => new Promise((resolve) => setImmediate(resolve));

const ask = (shell: ReturnType<ReturnType<typeof standIn>["owner"]["shell"]>, title: string) =>
  watch(shell.confirm(title, undefined, "Yes"));

describe("alert owner", () => {
  it("shows a result as the message with no title, and a question with both", () => {
    const t = standIn();
    const shell = t.owner.shell();
    shell.result("R");
    void shell.confirm("Q", "why", "Yes");
    expect(t.shown.map(({ title, message }) => ({ title, message }))).toEqual([
      { title: "", message: "R" },
      { title: "Q", message: "why" },
    ]);
  });

  it("settles a replaced question false once, and ignores a later press on it", async () => {
    const t = standIn();
    const shell = t.owner.shell();
    const a = ask(shell, "A");
    const b = ask(shell, "B");
    await flush();
    expect(a).toEqual([false]);

    press(t.shown[0], "Yes");
    await flush();
    expect(a).toEqual([false]);
    expect(b).toEqual([]);

    press(t.shown[1], "Yes");
    await flush();
    expect(b).toEqual([true]);
  });

  it.each(["question", "result"])(
    "ignores the dismissal of an earlier %s when a later question is open",
    async (kind) => {
      const t = standIn();
      const shell = t.owner.shell();
      if (kind === "question") ask(shell, "A");
      else shell.result("A");
      const b = ask(shell, "B");

      t.shown[0]?.dismiss();
      await flush();
      expect(b).toEqual([]);

      press(t.shown[1], "Yes");
      await flush();
      expect(b).toEqual([true]);
    },
  );

  it.each(["dismissal", "button press"])(
    "still replaces the open question after a late %s of an earlier one",
    async (report) => {
      const t = standIn();
      const shell = t.owner.shell();
      ask(shell, "A");
      const b = ask(shell, "B");

      if (report === "dismissal") t.shown[0]?.dismiss();
      else press(t.shown[0], "Yes");
      ask(shell, "C");
      await flush();
      expect(b).toEqual([false]);
    },
  );

  it("settles an open question false when it is dismissed", async () => {
    const t = standIn();
    const a = ask(t.owner.shell(), "A");
    t.shown[0]?.dismiss();
    await flush();
    expect(a).toEqual([false]);
  });

  it("holds a question raised in the background and shows it once on return", async () => {
    const t = standIn();
    t.leave();
    const a = ask(t.owner.shell(), "A");
    await flush();
    expect(t.shown).toHaveLength(0);
    expect(a).toEqual([]);

    t.back();
    expect(t.texts()).toEqual(["A"]);
    t.leave();
    t.back();
    expect(t.texts()).toEqual(["A"]);

    press(t.shown[0], "Yes");
    await flush();
    expect(a).toEqual([true]);
  });

  it("leaves an open question alone over a leave and return", async () => {
    const t = standIn();
    const a = ask(t.owner.shell(), "A");
    t.leave();
    t.back();
    await flush();
    expect(t.texts()).toEqual(["A"]);
    expect(a).toEqual([]);

    press(t.shown[0], "Cancel");
    await flush();
    expect(a).toEqual([false]);
  });

  it("returns at once for a result raised in the background and shows it once on return", () => {
    const t = standIn();
    t.leave();
    expect(t.owner.shell().result("R")).toBeUndefined();
    expect(t.shown).toHaveLength(0);
    t.back();
    t.leave();
    t.back();
    expect(t.texts()).toEqual(["R"]);
  });

  it("settles a waiting question false when a result is raised, and shows only the result", async () => {
    const t = standIn();
    const shell = t.owner.shell();
    t.leave();
    const a = ask(shell, "A");
    shell.result("R");
    await flush();
    expect(a).toEqual([false]);
    t.back();
    expect(t.texts()).toEqual(["R"]);
  });

  it("shows only the second of two results raised in the background", () => {
    const t = standIn();
    const shell = t.owner.shell();
    t.leave();
    shell.result("first");
    shell.result("second");
    t.back();
    expect(t.texts()).toEqual(["second"]);
  });

  it("settles an open question false when an alert is raised in the background", async () => {
    const t = standIn();
    const shell = t.owner.shell();
    const a = ask(shell, "A");
    t.leave();
    shell.result("R");
    await flush();
    expect(a).toEqual([false]);
    expect(t.texts()).toEqual(["A"]);
    t.back();
    expect(t.texts()).toEqual(["A", "R"]);
  });

  it("settles a shell's waiting question false when it ends, and does not show it", async () => {
    const t = standIn();
    const shell = t.owner.shell();
    t.leave();
    const a = ask(shell, "A");
    shell.end();
    await flush();
    expect(a).toEqual([false]);
    t.back();
    expect(t.shown).toHaveLength(0);
  });

  it("settles a shell's open question false when it ends, and ignores a later press", async () => {
    const t = standIn();
    const shell = t.owner.shell();
    const a = ask(shell, "A");
    shell.end();
    press(t.shown[0], "Yes");
    await flush();
    expect(a).toEqual([false]);
  });

  it("refuses a question of an ended shell without showing it", async () => {
    const t = standIn();
    const shell = t.owner.shell();
    shell.end();
    const a = ask(shell, "A");
    await flush();
    expect(a).toEqual([false]);
    expect(t.shown).toHaveLength(0);
  });

  it("keeps another shell's open question when an ended shell asks", async () => {
    const t = standIn();
    const gone = t.owner.shell();
    const live = t.owner.shell();
    gone.end();
    const b = ask(live, "B");
    const a = ask(gone, "A");
    await flush();
    expect(a).toEqual([false]);
    expect(b).toEqual([]);
    expect(t.texts()).toEqual(["B"]);

    press(t.shown[0], "Yes");
    await flush();
    expect(b).toEqual([true]);
  });

  it.each(["an ended shell raises a result", "another shell asks"])(
    "settles the live shell's question false when %s",
    async (event) => {
      const t = standIn();
      const gone = t.owner.shell();
      const live = t.owner.shell();
      const ends = event === "an ended shell raises a result";
      if (ends) gone.end();
      const b = ask(live, "B");
      if (ends) gone.result("R");
      else ask(gone, "R");
      await flush();
      expect(b).toEqual([false]);
      expect(t.texts()).toEqual(["B", "R"]);
    },
  );

  it("leaves the new shell's open question alone when the old shell ends", async () => {
    const t = standIn();
    const old = t.owner.shell();
    const b = ask(t.owner.shell(), "B");
    old.end();
    await flush();
    expect(b).toEqual([]);
    press(t.shown[0], "Yes");
    await flush();
    expect(b).toEqual([true]);
  });

  it("leaves the new shell's waiting question alone when the old shell ends", async () => {
    const t = standIn();
    const old = t.owner.shell();
    const live = t.owner.shell();
    t.leave();
    const b = ask(live, "B");
    old.end();
    await flush();
    expect(b).toEqual([]);
    t.back();
    expect(t.texts()).toEqual(["B"]);
  });

  it("still shows a result that is waiting when its shell ends", () => {
    const t = standIn();
    const shell = t.owner.shell();
    t.leave();
    shell.result("R");
    shell.end();
    t.back();
    expect(t.texts()).toEqual(["R"]);
  });

  it.each([true, false])(
    "shows a result raised by an ended shell once (in front: %s)",
    (inFront) => {
      const t = standIn();
      const shell = t.owner.shell();
      shell.end();
      if (!inFront) t.leave();
      shell.result("R");
      expect(t.texts()).toEqual(inFront ? ["R"] : []);
      t.back();
      expect(t.texts()).toEqual(["R"]);
    },
  );

  describe("a notice", () => {
    const due = () => true;

    it("is read when its button is pressed, once, and not when Android dismisses it", () => {
      const t = standIn();
      let reads = 0;
      t.owner.shell().notice("N", () => reads++, due);
      expect(t.texts()).toEqual(["N"]);
      t.shown[0]?.dismiss();
      expect(reads).toBe(0);
      press(t.shown[0], "OK");
      press(t.shown[0], "OK");
      expect(reads).toBe(1);
    });

    it("is the message, since Android cuts a title after two lines", () => {
      const t = standIn();
      t.owner.shell().notice("N", () => {}, due);
      expect(t.shown[0]).toMatchObject({ title: "", message: "N" });
    });

    it("waits for an open question instead of refusing it", async () => {
      const t = standIn();
      const shell = t.owner.shell();
      const a = ask(shell, "A");
      let reads = 0;
      shell.notice("N", () => reads++, due);
      await flush();
      expect(a).toEqual([]);
      expect(t.texts()).toEqual(["A"]);

      press(t.shown[0], "Yes");
      await flush();
      expect(a).toEqual([true]);
      expect(t.texts()).toEqual(["A", "N"]);
      press(t.shown[1], "OK");
      expect(reads).toBe(1);
    });

    it("comes back after a question that took its place, also when the screen ends that one", () => {
      const t = standIn();
      const shell = t.owner.shell();
      let reads = 0;
      shell.notice("N", () => reads++, due);
      ask(shell, "A");
      press(t.shown[1], "Cancel");
      expect(t.texts()).toEqual(["N", "A", "N"]);
      ask(shell, "B");
      shell.end();
      expect(t.texts()).toEqual(["N", "A", "N", "B", "N"]);
      press(t.shown[4], "OK");
      expect(reads).toBe(1);
      ask(t.owner.shell(), "C");
      press(t.shown[5], "Yes");
      expect(t.texts()).toEqual(["N", "A", "N", "B", "N", "C"]);
    });

    it("is shown once when the app comes to the front", () => {
      const t = standIn();
      t.leave();
      let reads = 0;
      t.owner.shell().notice("N", () => reads++, due);
      expect(t.shown).toHaveLength(0);
      t.back();
      t.leave();
      t.back();
      expect(t.texts()).toEqual(["N"]);
      press(t.shown[0], "OK");
      expect(reads).toBe(1);
    });

    it("comes back after a result that took its place, once a later question is answered", () => {
      const t = standIn();
      const shell = t.owner.shell();
      shell.notice("N", () => {}, due);
      shell.result("R");
      ask(shell, "A");
      press(t.shown[2], "Yes");
      expect(t.texts()).toEqual(["N", "R", "A", "N"]);
    });

    it("does not come back when what it says is no longer so", () => {
      const t = standIn();
      const shell = t.owner.shell();
      let still = true;
      shell.notice(
        "N",
        () => {},
        () => still,
      );
      // As a restore that works: its question, and its result in the place of the notice.
      ask(shell, "restore?");
      press(t.shown[1], "Yes");
      still = false;
      shell.result("restored");
      ask(shell, "B");
      press(t.shown[4], "Yes");
      expect(t.texts()).toEqual(["N", "restore?", "N", "restored", "B"]);
    });

    it.each(["at once", "after a question", "when the app comes to the front"])(
      "is not shown %s when it is not due by then",
      (when) => {
        const t = standIn();
        const shell = t.owner.shell();
        let still = when !== "at once";
        if (when === "after a question") ask(shell, "A");
        if (when === "when the app comes to the front") t.leave();
        shell.notice(
          "N",
          () => {},
          () => still,
        );
        still = false;
        if (when === "after a question") press(t.shown[0], "Yes");
        if (when === "when the app comes to the front") t.back();
        expect(t.texts()).not.toContain("N");
        // It is in nobody's way.
        shell.result("R");
        expect(t.texts().at(-1)).toBe("R");
      },
    );

    it("gives way to the same notice of a screen that was built anew, and does not come back after it", () => {
      const t = standIn();
      const reads: string[] = [];
      t.owner.shell().notice("N", () => reads.push("old"), due);
      t.owner.shell().notice("N", () => reads.push("new"), due);
      press(t.shown[0], "OK");
      press(t.shown[1], "OK");
      expect(reads).toEqual(["new"]);
      expect(t.texts()).toEqual(["N", "N"]);
    });
  });
});
