import { vi } from "vitest";

import format from "./format";

// the real modules load the session and the UI
vi.mock("@/services/client/l10n", () => ({
  l10n: { getLocale: () => "en" },
  moment: () => ({ format: () => "" }),
}));
vi.mock("@/views/form/widgets/selection/utils", () => ({
  getMultiValues: () => [],
}));

// The props can come from templates (`$fmt(name, props)`, `Formatters`):
// the paths they name must not reach `Function`
describe("format paths", () => {
  const context = { partner: { name: "P", code: "C" }, total: 2 };

  it("should read dotted names", () => {
    expect(
      format(undefined, { context, props: { name: "partner.name" } as any }),
    ).toBe("P");
  });

  it.each([
    { name: "constructor.constructor" },
    { name: "partner.constructor.constructor" },
    { name: "x.__proto__.constructor" },
    { jsonField: "partner", jsonPath: "constructor.constructor" },
  ])("should not resolve %o", (props) => {
    const value = format(undefined, { context, props: props as any });
    expect(typeof value).not.toBe("function");
    expect(String(value)).not.toContain("native code");
  });

  it("should not resolve the target name through constructor", () => {
    const value = format(
      { id: 1, name: "x" },
      {
        context,
        props: {
          type: "many-to-one",
          targetName: "constructor.constructor",
        } as any,
      },
    );
    expect(String(value)).not.toContain("native code");
  });
});
