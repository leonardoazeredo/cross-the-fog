import { beforeEach, expect, it, vi } from "vitest";

const native = vi.hoisted(() => ({
  alert: vi.fn(),
  currentState: "active",
  listeners: [] as ((state: string) => void)[],
}));
vi.mock("react-native", () => ({
  Alert: { alert: native.alert },
  AppState: {
    get currentState() {
      return native.currentState;
    },
    addEventListener: (_type: string, listener: (state: string) => void) => {
      native.listeners.push(listener);
    },
  },
}));

// React Native writes currentState before it calls the app's own listeners.
function setState(state: string): void {
  native.currentState = state;
  for (const listener of native.listeners) listener(state);
}

async function load() {
  vi.resetModules();
  const { alerts } = await import("../../../src/ui/nativeAlerts.js");
  return alerts.shell();
}

const options = (call: number) => native.alert.mock.calls[call]?.[3];

beforeEach(() => {
  native.alert.mockReset();
  native.currentState = "active";
  native.listeners.length = 0;
});

it("hands every alert over with onDismiss and never cancelable", async () => {
  const shell = await load();
  void shell.confirm("Q", "M", "Yes");
  shell.result("R");
  setState("background");
  void shell.confirm("Q2", undefined, "Yes");
  setState("active");

  expect(native.alert.mock.calls.map((c) => c[0] || c[1])).toEqual(["Q", "R", "Q2"]);
  for (let i = 0; i < 3; i++) {
    expect(Object.keys(options(i))).toEqual(["onDismiss"]);
    expect(options(i).onDismiss).toBeTypeOf("function");
  }
  // A result has its text as the message and React Native's own OK button.
  expect(native.alert.mock.calls[1]?.slice(0, 3)).toEqual(["", "R", undefined]);
  expect(native.listeners).toHaveLength(1);
});

it("hands a question's message over as the alert's message", async () => {
  const shell = await load();
  void shell.confirm("Q", "M", "Yes");
  expect(native.alert.mock.calls[0]?.[1]).toBe("M");
});

it("hands nothing over on a change to a state other than active", async () => {
  const shell = await load();
  native.currentState = "background";
  shell.result("R");
  setState("inactive");
  setState("background");
  expect(native.alert).not.toHaveBeenCalled();
});

it("settles an open question false through the onDismiss it handed over", async () => {
  const shell = await load();
  const answer = shell.confirm("Q", undefined, "Yes");
  options(0).onDismiss();
  await expect(answer).resolves.toBe(false);
});

it("reads the app's state when the alert is raised, not from a kept flag", async () => {
  const shell = await load();
  native.currentState = "background";
  shell.result("R");
  expect(native.alert).not.toHaveBeenCalled();
  setState("active");
  expect(native.alert).toHaveBeenCalledTimes(1);
});

it("answers a question by the button pressed in the alert it handed over", async () => {
  const shell = await load();
  const press = (call: number, text: (button: { text: string; style?: string }) => boolean) =>
    native.alert.mock.calls[call]?.[2].find(text).onPress();

  const yes = shell.confirm("Q", undefined, "Yes");
  press(0, (b) => b.text === "Yes");
  await expect(yes).resolves.toBe(true);

  const no = shell.confirm("Q2", undefined, "Yes");
  press(1, (b) => b.style === "cancel");
  await expect(no).resolves.toBe(false);
});
