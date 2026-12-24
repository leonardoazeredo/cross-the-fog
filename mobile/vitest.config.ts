import { defineConfig } from "vitest/config";

export default defineConfig({
  test: {
    passWithNoTests: true,
    projects: [
      {
        test: {
          name: "unit",
          environment: "node",
          include: ["test/unit/**/*.test.ts"],
          passWithNoTests: true,
          setupFiles: ["test/setup/stryker-activator.ts"],
          // above vitest's 5 s default, so a slow test on a loaded machine does not fail by chance
          testTimeout: 30_000,
        },
      },
      {
        test: {
          name: "adapter",
          environment: "jsdom",
          include: ["test/adapter/**/*.test.ts"],
          passWithNoTests: true,
        },
      },
    ],
  },
});
