import { vi } from "vitest";

import { parse, parseSafe } from "../parser";
import { createScriptContext } from "./script-context";

// Stubs for the modules that pull in the UI, unused by these tests
vi.mock("@/utils/globals", () => ({ axelor: {} }));
vi.mock("@/utils/format", () => ({ default: (value: unknown) => value }));
vi.mock("@/services/client/data-utils", async () => ({
  isPlainObject: (await import("lodash/isPlainObject")).default,
}));
vi.mock("@/services/client/l10n", () => ({ moment: () => null }));
vi.mock("@/services/client/session", () => ({ session: {} }));

describe("script context", () => {
  const createContext = () => {
    const parent = createScriptContext({ name: "parent" }, {});
    return createScriptContext(
      { name: "child", _createParentContext: () => parent },
      {},
    );
  };

  it("should read the parent context", () => {
    expect(parse(`_parent.name`)(createContext())).toBe("parent");
  });

  it("should read dotted keys as paths", () => {
    const ctx = createScriptContext({ partner: { name: "Axelor" } }, {});
    expect(parse(`partner["name"]`)(ctx)).toBe("Axelor");
    expect((ctx as any)["partner.name"]).toBe("Axelor");
  });

  it.each([
    ["parse", parse],
    ["parseSafe", parseSafe],
  ])(
    "should not reach Function through a dotted key (%s)",
    (_name, compile) => {
      for (const key of [
        "constructor.constructor",
        "__proto__.constructor",
        "name.constructor",
      ]) {
        expect(compile(`_parent["${key}"]`)(createContext())).toBeUndefined();
        expect(
          compile(`_parent.$get("${key}")`)(createContext()),
        ).toBeUndefined();
      }
    },
  );

  // The keys of an array path are converted to strings when checked, then
  // again when followed: they must not change in between
  it.each([
    ["parse", parse],
    ["parseSafe", parseSafe],
  ])(
    "should not reach Function through a changing path (%s)",
    (_name, compile) => {
      const changingKey = `(() => {
        let reads = 0;
        return { toString: () => (reads++ ? "constructor" : "name") };
      })()`;
      for (const code of [
        `$get([${changingKey}, ${changingKey}])`,
        `$get(${changingKey})`,
        `$json([${changingKey}, ${changingKey}])`,
        `$fmt([${changingKey}, ${changingKey}])`,
      ]) {
        let value: unknown;
        try {
          value = compile(code)(createContext());
        } catch {
          // refused with an error
        }
        expect(typeof value).not.toBe("function");
      }
    },
  );
});
