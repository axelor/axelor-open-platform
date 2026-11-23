import { act, render, renderHook } from "@testing-library/react";
import { atom, createStore, Provider } from "jotai";
import { createRef, StrictMode, useEffect } from "react";
import { describe, expect, it, vi } from "vitest";

import { Schema } from "@/services/client/meta.types";
import { createFormAtom } from "./atoms";
import { FormWidgetProviders, FormWidgetsHandler } from "./form-providers";
import { FormWidget } from "./form-widget";
import { useGetErrors } from "./form-errors";
import { useFormValidityScope } from "./scope";

vi.mock("@/view-containers/action", () => ({
  DefaultActionExecutor: class {},
  DefaultActionHandler: class {},
}));
vi.mock("@/hooks/use-parser/utils", () => ({}));
vi.mock("@/hooks/use-parser/context", () => ({}));
vi.mock("../widgets", () => ({}));
vi.mock("@/components/alerts", () => ({ alerts: {} }));
vi.mock("@/views/grid/builder/scope", () => ({}));
// Keep the deferred value/error effects pending, as during action -> save.
vi.mock("@/hooks/use-async-effect", () => ({ useAsyncEffect: () => {} }));
vi.mock("./hooks", () => ({ useWidget: () => () => null }));
vi.mock("./form-editors", () => ({ FieldEditor: () => null }));
vi.mock("./form-viewers", () => ({ FieldViewer: () => null }));
vi.mock("@/view-containers/views/scope", () => ({
  useViewAction: () => ({}),
  useViewDirtyAtom: () => dirtyAtom,
}));
const dirtyAtom = atom(false);
const schema = {
  uid: "name",
  name: "name",
  title: "Name",
  type: "field",
  serverType: "STRING",
  required: true,
} as Schema;

// a nested widget (e.g. an editable grid row) that reports itself invalid
function InvalidNestedWidget() {
  const { add } = useFormValidityScope();
  useEffect(() => add(() => [{ invalid: "Invalid row" }]), [add]);
  return null;
}

function setup(strict = false) {
  const store = createStore();
  const formAtom = createFormAtom({
    meta: { view: { type: "form" } },
    record: {},
  });
  const ref = createRef<FormWidgetsHandler>();
  const { result: readErrors } = renderHook(() => useGetErrors(), {
    wrapper: ({ children }) => <Provider store={store}>{children}</Provider>,
  });
  const tree = (mounted = true, field = schema, nestedInvalid = false) => {
    const content = (
      <Provider store={store}>
        <FormWidgetProviders ref={ref}>
          {nestedInvalid && <InvalidNestedWidget />}
          {mounted && <FormWidget schema={field} formAtom={formAtom} />}
        </FormWidgetProviders>
      </Provider>
    );
    return strict ? <StrictMode>{content}</StrictMode> : content;
  };
  const view = render(tree());
  const check = () => ref.current!.getErrors(formAtom);
  const errors = () => readErrors.current(store.get(formAtom));
  const setValue = (name: string) =>
    store.set(formAtom, (s) => ({ ...s, record: { ...s.record, name } }));
  return { store, formAtom, ref, tree, view, check, errors, setValue };
}

describe("getErrors", () => {
  it("returns undefined when valid and the fresh field errors otherwise", () => {
    const h = setup();
    act(() => {
      expect(h.check()?.[0].required).toBeTruthy();
      h.setValue("Partner");
      expect(h.check()).toBeUndefined();
    });
  });

  it("returns an empty list when only a nested widget is invalid", () => {
    const h = setup();
    h.view.rerender(h.tree(true, schema, true));
    act(() => {
      h.setValue("Partner");
      expect(h.check()).toEqual([]);
    });
  });
});

describe("synchronous mounted field validation", () => {
  it("clears stale required errors after an action and catches values cleared by an action", () => {
    const h = setup();
    act(() => {
      h.check();
      expect(h.errors()?.[0].required).toBeTruthy();
      h.setValue("Partner");
      h.check();
      expect(h.errors()).toBeNull();
      h.setValue("");
      h.check();
      expect(h.errors()?.[0].required).toBeTruthy();
    });
  });

  it("preserves custom invalid and server errors", () => {
    const h = setup();
    act(() => {
      h.store.set(h.formAtom, (s) => ({
        ...s,
        states: {
          name: {
            name: "name",
            attrs: {},
            errors: { invalid: "Invalid", required: "Required" },
          },
        },
        statesByName: {
          name: { attrs: {}, errors: { error: "Server rejected" } },
        },
      }));
      h.setValue("Partner");
      h.check();
      expect(h.errors()?.[0].invalid).toBe("Invalid");
      expect(h.errors()?.[0].required).toBeUndefined();
      expect(h.errors()?.[0].error).toBeTruthy();
      expect(h.store.get(h.formAtom).statesByName.name.errors?.error).toBe(
        "Server rejected",
      );
    });
  });

  it("uses current action-provided attributes and does not dirty or rewrite the record", () => {
    const h = setup();
    act(() => {
      h.store.set(h.formAtom, (s) => ({
        ...s,
        statesByName: { name: { attrs: { required: false } } },
      }));
      const before = h.store.get(h.formAtom);
      h.check();
      expect(h.errors()).toBeNull();
      expect(h.store.get(h.formAtom).record).toBe(before.record);
      expect(h.store.get(h.formAtom).dirty).toBe(before.dirty);
    });
  });

  it("unregisters on unmount, including StrictMode remounts", () => {
    const h = setup(true);
    act(() => {
      h.check();
    });
    h.view.rerender(h.tree(false));
    act(() => {
      h.setValue("Partner");
      const before = h.store.get(h.formAtom);
      h.check();
      expect(h.store.get(h.formAtom)).toBe(before);
    });
    h.view.rerender(h.tree());
    act(() => {
      h.check();
      expect(h.errors()).toBeNull();
    });
  });

  it("updates the registered check when the field schema changes", () => {
    const h = setup();
    h.view.rerender(h.tree(true, { ...schema, required: false }));
    act(() => {
      h.check();
      expect(h.errors()).toBeNull();
    });
  });
  it("checks range and pattern rules on current values", () => {
    const h = setup();
    h.view.rerender(
      h.tree(true, { ...schema, minSize: 3, pattern: "^[A-Z]+$" }),
    );
    act(() => {
      h.setValue("A");
      h.check();
      expect(h.errors()?.[0].min).toBeTruthy();
      h.setValue("abc");
      h.check();
      expect(h.errors()?.[0].pattern).toBeTruthy();
      h.setValue("ABC");
      h.check();
      expect(h.errors()).toBeNull();
      const before = h.store.get(h.formAtom);
      h.check();
      expect(h.store.get(h.formAtom)).toBe(before);
    });
  });

  it("does not report a field hidden by action attributes", () => {
    const h = setup();
    act(() => {
      h.check();
      h.store.set(h.formAtom, (s) => ({
        ...s,
        statesByName: { name: { attrs: { hidden: true } } },
      }));
      h.check();
      expect(h.errors()).toBeNull();
    });
  });

  it("keeps nested provider checks separate from the parent", () => {
    const store = createStore();
    const outer = createFormAtom({
      meta: { view: { type: "form" } },
      record: {},
    });
    const inner = createFormAtom({
      meta: { view: { type: "form" } },
      record: {},
    });
    const outerRef = createRef<FormWidgetsHandler>();
    const innerRef = createRef<FormWidgetsHandler>();
    render(
      <Provider store={store}>
        <FormWidgetProviders ref={outerRef}>
          <FormWidget schema={schema} formAtom={outer} />
          <FormWidgetProviders ref={innerRef}>
            <FormWidget schema={schema} formAtom={inner} />
          </FormWidgetProviders>
        </FormWidgetProviders>
      </Provider>,
    );
    act(() => {
      outerRef.current!.getErrors(outer);
      expect(store.get(outer).states.name.errors?.required).toBeTruthy();
      expect(store.get(inner).states).toEqual({});
      innerRef.current!.getErrors(inner);
      expect(store.get(inner).states.name.errors?.required).toBeTruthy();
    });
  });
});
