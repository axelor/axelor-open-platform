import { atom, createStore } from "jotai";
import { describe, expect, it, vi } from "vitest";

import { setInvalidAtom } from "./atoms";
import { WidgetErrors, WidgetState } from "./types";

// keep the widgets (and @axelor/ui) out of this test
vi.mock("../widgets", () => ({}));

function setup(errors?: WidgetErrors) {
  const store = createStore();
  const widgetAtom = atom<WidgetState>({
    name: "addresses",
    attrs: { title: "Addresses" },
    errors,
  });
  const setInvalid = (invalid: boolean, widgetErrors?: WidgetErrors | null) =>
    store.set(setInvalidAtom, widgetAtom, invalid, widgetErrors);
  const errorsOf = () => store.get(widgetAtom).errors;
  return { setInvalid, errorsOf };
}

describe("setInvalidAtom", () => {
  it("keeps the field's own errors when the editor is valid", () => {
    const h = setup({ required: "Addresses is required" });
    h.setInvalid(false);
    expect(h.errorsOf()).toEqual({ required: "Addresses is required" });
  });

  it("clears only the editor errors when the editor becomes valid", () => {
    const h = setup({ required: "Addresses is required", invalid: "Invalid" });
    h.setInvalid(false);
    expect(h.errorsOf()).toEqual({ required: "Addresses is required" });

    const json = setup({ errors: ["Name is required"], error: "Server" });
    json.setInvalid(false);
    expect(json.errorsOf()).toEqual({ error: "Server" });
  });

  it("adds the editor errors to the field's own errors", () => {
    const h = setup({ required: "Addresses is required" });
    h.setInvalid(true);
    expect(h.errorsOf()).toEqual({
      required: "Addresses is required",
      invalid: "Addresses is invalid",
    });

    const json = setup({ required: "Attrs is required" });
    json.setInvalid(true, { errors: ["Name is required"] });
    expect(json.errorsOf()).toEqual({
      required: "Attrs is required",
      errors: ["Name is required"],
    });
  });

  it("replaces previous editor errors", () => {
    const h = setup({ errors: ["Name is required"] });
    h.setInvalid(true, { errors: ["Code is required"] });
    expect(h.errorsOf()).toEqual({ errors: ["Code is required"] });
  });
});
