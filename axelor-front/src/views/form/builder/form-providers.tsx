import {
  forwardRef,
  ReactNode,
  useCallback,
  useImperativeHandle,
  useMemo,
  useRef,
} from "react";
import { ScopeProvider } from "bunshi/react";
import { useAtomCallback } from "jotai/utils";

import {
  EditableCommitHandler,
  EditableCommitOptions,
  FormEditableScope,
  FormValidityHandler,
  FormValidityScope,
} from "./scope";
import { DataRecord } from "@/services/client/data.types";
import { useGetErrors } from "./form-errors";
import { FormAtom, WidgetErrors } from "./types";

export type FormWidgetsHandler = {
  invalid?: () => boolean;
  commit?: (options?: EditableCommitOptions) => Promise<void | void[]>;
  /**
   * Re-check the current field values, then collect the form errors.
   * Returns `undefined` when valid, the field errors otherwise (empty when
   * only a nested widget, e.g. an editable grid row, is invalid).
   */
  getErrors: (formAtom: FormAtom) => WidgetErrors[] | undefined;
};

export const FormWidgetProviders = forwardRef<
  FormWidgetsHandler,
  { children: ReactNode; record?: DataRecord }
>(function FormWidgetProviders({ children, record }, ref) {
  const refs = useRef({
    widgets: new Set<FormValidityHandler>(),
    editableWidgets: new Set<EditableCommitHandler>(),
    valueChecks: new Set<() => void>(),
  });

  const handleAddWidgetValidator = useCallback((fn: FormValidityHandler) => {
    const widgets = refs.current.widgets;
    widgets.add(fn);
    return () => widgets.delete(fn);
  }, []);

  const handleAddEditableWidget = useCallback((fn: EditableCommitHandler) => {
    const editableWidgets = refs.current.editableWidgets;
    editableWidgets.add(fn);
    return () => editableWidgets.delete(fn);
  }, []);

  const handleAddValueCheck = useCallback((fn: () => void) => {
    const valueChecks = refs.current.valueChecks;
    valueChecks.add(fn);
    return () => {
      valueChecks.delete(fn);
    };
  }, []);

  const handleCheckValues = useCallback(() => {
    refs.current.valueChecks.forEach((check) => check());
  }, []);

  const handleCommitEditableWidgets = useCallback(
    (options?: EditableCommitOptions) => {
      const editableWidgets = refs.current.editableWidgets;
      return Promise.all(Array.from(editableWidgets).map((fn) => fn(options)));
    },
    [],
  );

  const handleValidate = useCallback(() => {
    const widgets = refs.current.widgets;
    return Array.from(widgets).some((checkWidgetInvalid) =>
      checkWidgetInvalid(),
    );
  }, []);

  const getFieldErrors = useGetErrors();
  const handleGetErrors = useAtomCallback(
    useCallback(
      (get, set, formAtom: FormAtom) => {
        handleCheckValues();
        const errors = getFieldErrors(get(formAtom));
        if (errors || handleValidate()) {
          return errors || [];
        }
        return undefined;
      },
      [handleCheckValues, getFieldErrors, handleValidate],
    ),
  );

  useImperativeHandle(
    ref,
    () => ({
      invalid: handleValidate,
      commit: handleCommitEditableWidgets,
      getErrors: handleGetErrors,
    }),
    [handleValidate, handleCommitEditableWidgets, handleGetErrors],
  );

  // stable scope values: a new object would re-render every scope consumer
  const editableScope = useMemo(
    () => ({
      id: record?.id,
      add: handleAddEditableWidget,
      commit: handleCommitEditableWidgets,
    }),
    [record?.id, handleAddEditableWidget, handleCommitEditableWidgets],
  );

  const validityScope = useMemo(
    () => ({
      add: handleAddWidgetValidator,
      addValueCheck: handleAddValueCheck,
    }),
    [handleAddWidgetValidator, handleAddValueCheck],
  );

  return (
    <ScopeProvider scope={FormEditableScope} value={editableScope}>
      <ScopeProvider scope={FormValidityScope} value={validityScope}>
        {children}
      </ScopeProvider>
    </ScopeProvider>
  );
});
