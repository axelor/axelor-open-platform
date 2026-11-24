import { ScopeProvider } from "bunshi/react";
import { useAtomValue, useSetAtom } from "jotai";
import { selectAtom, useAtomCallback } from "jotai/utils";
import clone from "lodash/cloneDeep";
import isEqual from "lodash/isEqual";
import setObjectValue from "lodash/set";
import uniqueId from "lodash/uniqueId";
import {
  KeyboardEvent,
  SyntheticEvent,
  forwardRef,
  useCallback,
  useEffect,
  useImperativeHandle,
  useMemo,
  useRef,
} from "react";

import { Box, ClickAwayListener, clsx, findAriaProp, findDataProp } from "@axelor/ui";
import { GridColumn, GridRowProps } from "@axelor/ui/grid";
import { MaterialIcon } from "@axelor/ui/icons/material-icon";

import { useAsyncEffect } from "@/hooks/use-async-effect";
import { createEvalContext } from "@/hooks/use-parser/context";
import { parseExpression } from "@/hooks/use-parser/utils";
import { useTabShortcut } from "@/hooks/use-shortcut";
import { DataContext, DataRecord } from "@/services/client/data.types";
import { MetaData, ViewData } from "@/services/client/meta";
import { FormView, GridView, Schema } from "@/services/client/meta.types";
import { executeWithoutQueue } from "@/view-containers/action";
import { useViewDirtyAtom } from "@/view-containers/views/scope";
import { useHandleFocus } from "@/views/form";
import { showErrors, useGetErrors } from "@/views/form/builder/form-errors";
import {
  FormAtom,
  Form as FormComponent,
  FormLayout,
  FormProps,
  FormWidget,
  WidgetErrors,
  WidgetProps,
  WidgetState,
  useFormHandlers,
} from "@/views/form/builder";
import { fallbackFormAtom } from "@/views/form/builder/atoms";
import { compactM2MValues } from "@/views/form/builder/utils";
import {
  FormWidgetProviders,
  FormWidgetsHandler,
} from "@/views/form/builder/form-providers";
import { FormOverlayFocusTrap } from "@/views/form/builder/overlay-scope";
import {
  EditableCommitOptions,
  FormEditableScope,
  useFormEditableScope,
  useFormScope,
  useFormValidityScope,
} from "@/views/form/builder/scope";
import { ExpandIcon } from "../../builder/expandable";
import {
  useCollectionTree,
  useCollectionTreeEditable,
} from "../../builder/scope";
import { AUTO_ADD_ROW } from "../../builder/utils";

import styles from "./form.module.scss";

export interface GridFormRendererProps extends GridRowProps {
  view: GridView;
  viewContext?: DataContext;
  fields?: MetaData["fields"];
  isLastRow?: boolean;
  onAddSubLine?: (parent: DataRecord) => void;
  onInit?: () => void;
}

type LayoutProps = Omit<WidgetProps, "widgetAtom"> &
  Pick<GridRowProps, "columns"> & {
    onCancel?: () => void;
  };

const findColumnIndexByNode = (ele: HTMLElement) => {
  function getParent(ele: HTMLElement): string {
    if (!ele) return "";
    ele = ele?.offsetParent as HTMLElement;
    return ele?.dataset?.columnIndex || getParent(ele);
  }
  const colIndex = getParent(ele as HTMLElement);
  return colIndex ? +colIndex : undefined;
};

export type HandleSaveOptions = {
  saveFromEdit?: boolean;
  columnIndex?: number;
  saveFromAction?: boolean;
  forceValidate?: boolean;
};

export type GridFormHandler = {
  formAtom?: FormAtom;
  invalid?: () => null | WidgetErrors[];
  onSave?: (options?: HandleSaveOptions) => void;
  onCancel?: () => void;
};

export const FormLayoutComponent = ({
  schema,
  formAtom,
  readonly,
  hasSaved,
  expandState,
  onExpand,
  onCancel,
  onCellClick,
  columns = [],
}: LayoutProps & {
  hasSaved?: boolean;
  expandState: {
    expand: boolean;
    disable?: boolean;
    children?: boolean;
  };
  onCellClick?: (
    e: React.SyntheticEvent,
    col: GridColumn,
    colIndex: number,
  ) => void;
  onExpand?: () => void;
}) => {
  const items = useMemo<Schema[]>(
    () =>
      (schema.items || []).map((item) => ({
        ...(item.jsonField
          ? {
              uid: uniqueId("w"),
              type: "field",
              name: item.jsonField,
              title: item.title || item.name,
              editor: {
                items: [
                  {
                    ...item,
                    inGridEditor: true,
                    colSpan: 12,
                    name: item.jsonPath ?? item.name,
                  },
                ],
                widgetAttrs: {
                  showTitles: "false",
                },
              },
              jsonFields: {
                [item.jsonPath!]: {
                  ...item,
                  type: item.serverType ?? item.type,
                },
              },
              json: true,
              cols: 12,
              inGridEditorColName: item.name,
            }
          : item),
        inGridEditor: true,
        inGridEditorIndex: columns.findIndex((c) => c.name === item.name),
        showTitle: false,
      })),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [schema.items],
  );

  const expandColumn = columns.find((col) => col.type === "row-expand");
  const undoColumn = columns.find(
    (col) =>
      col.type === "row-checked" || (col as Schema).widget === "edit-icon",
  );
  return (
    <Box d="flex" alignItems="center">
      {columns.map((column, ind) => {
        const item = items.find(
          (item) => (item.inGridEditorColName ?? item.name) === column.name,
        );
        return (
          <Box
            key={item?.uid ?? `column_${ind}`}
            className={styles.column}
            data-column-index={ind}
            {...(column.width && {
              style: {
                width: column.width,
                minWidth: column.width,
              },
            })}
            role="gridcell"
            aria-colindex={ind}
            data-testid={`column:${column.name}`}
          >
            {!item && column === expandColumn && (
              <Box d="flex" onClick={() => onExpand?.()}>
                <ExpandIcon {...expandState} />
              </Box>
            )}
            {!item && column === undoColumn && (
              <Box
                d="flex"
                justifyContent="center"
                alignItems="center"
                onClick={() => onCancel?.()}
              >
                <MaterialIcon icon="undo" />
              </Box>
            )}
            {!item && (column as Schema).widget === "new-icon" && (
              <Box
                d="flex"
                justifyContent="center"
                alignItems="center"
                onClick={(e) => onCellClick?.(e, column, ind)}
              >
                <MaterialIcon icon="add" />
              </Box>
            )}
            {!item && (column as Schema).widget === "delete-icon" && (
              <Box
                d="flex"
                justifyContent="center"
                alignItems="center"
                onClick={async (e) => {
                  onCancel?.();
                  hasSaved && onCellClick?.(e, column, ind);
                }}
              >
                <MaterialIcon icon="delete" />
              </Box>
            )}
            {item && (
              <FormWidget
                schema={item}
                formAtom={formAtom}
                readonly={readonly}
              />
            )}
          </Box>
        );
      })}
    </Box>
  );
};

function isFocusableField(item: Schema) {
  if (
    item.readonly ||
    item.hidden ||
    ["button"].includes(item.type ?? "") ||
    ["BINARY"].includes(item.serverType ?? "") ||
    ["image", "binary", "binary-link", "image-link"].includes(item.widget ?? "")
  ) {
    return false;
  }
  return true;
}

function processGridRecord(record: DataRecord) {
  const $record: DataRecord = clone(record);
  for (const [key, value] of Object.entries(record)) {
    if (key.includes(".")) {
      const hasTranslation = key.startsWith("$t:");
      const [name, ...subFieldNames] = key.split(".");
      const fieldName = hasTranslation ? name.slice("$t:".length) : name;
      if (
        Object.prototype.hasOwnProperty.call(record, fieldName) &&
        record[fieldName]
      ) {
        const lastName = subFieldNames.pop();
        const newKey = hasTranslation
          ? [fieldName, ...subFieldNames, `$t:${lastName}`].join(".")
          : key;
        delete $record[key];
        setObjectValue($record, newKey.split("."), clone(value));
      }
    }
  }
  return $record;
}

export const Form = forwardRef<GridFormHandler, GridFormRendererProps>(
  function Form(props, ref) {
    const {
      view,
      viewContext,
      fields,
      className,
      columns,
      hasExpanded,
      data: gridRow,
      index: rowIndex,
      editCell: cellIndex,
      isLastRow,
      onCellClick,
      onExpand,
      onInit,
      onAddSubLine,
      onSave,
      onCancel,
    } = props;
    const { record: _record, expand } = gridRow;
    const record = useMemo(() => processGridRecord(_record), [_record]);
    const containerRef = useRef<HTMLDivElement>(null);
    const recordRef = useRef<DataRecord>({});
    const parentRef = useRef<Element>(null);
    const meta = useMemo(
      () => ({
        view,
        fields,
        model: (view as Schema).target || view?.model,
      }),
      [view, fields],
    );
    const { newItem: newItemAtom } = useCollectionTree();

    const editColumnName = columns?.[cellIndex ?? -1]?.name;
    const columnNamesRef = useRef<string[]>([]);
    const columnNames = useMemo(() => {
      const list = (columns ?? []).map((c) => c.name).filter(Boolean);
      if (isEqual(list, columnNamesRef.current)) {
        return columnNamesRef.current;
      }
      return (columnNamesRef.current = list);
    }, [columns]);

    const initFormFieldsStates = useMemo(() => {
      const viewItems = (view.items ?? []).filter((item) =>
        columnNames.includes(item.name!),
      );
      const defaultColumnName = viewItems?.find(isFocusableField)?.name;
      const editColumn = viewItems?.find((c) => c.name === editColumnName);

      const columnAttrs: Record<string, WidgetState> = {};

      const context = createEvalContext(record, {
        fields,
      });

      viewItems.forEach((viewItem) => {
        const { name, showIf, hideIf, readonlyIf } = viewItem;

        if (!name) return;

        const readonly = readonlyIf
          ? Boolean(parseExpression(readonlyIf)(context))
          : undefined;
        let hidden = hideIf
          ? Boolean(parseExpression(hideIf)(context))
          : undefined;

        if (!hidden && showIf) {
          hidden = !parseExpression(showIf)(context);
        }

        if (readonly !== undefined || hidden !== undefined) {
          columnAttrs[name] = {
            attrs: { hidden, readonly },
          };
        }
      });

      const focusItemName =
        editColumn?.readonly &&
        columnAttrs[editColumnName!]?.attrs?.readonly !== false
          ? defaultColumnName
          : editColumnName || defaultColumnName;
      const focusItem =
        focusItemName &&
        view.items?.find((item) => item.name === focusItemName);

      if (focusItem) {
        return {
          ...columnAttrs,
          [focusItemName]: {
            attrs: {
              ...columnAttrs[focusItemName],
              focus: true,
            },
          },
        };
      }

      return columnAttrs;
      // intentionally exclude `fields`, `record`, etc. to avoid unnecessary recomputation.
      // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [editColumnName, columnNames, view.items]);

    const expandState = useMemo(
      () =>
        hasExpanded
          ? hasExpanded(gridRow)
          : { expand: Boolean(gridRow.expand) },
      [gridRow, hasExpanded],
    );

    const { add: addWidgetValidator } = useFormValidityScope();
    const editableScope = useFormEditableScope();
    const { add: addEditableWidget } = editableScope;
    const { enabled: isCollectionTree } = useCollectionTree();
    const { setCommit } = useCollectionTreeEditable();
    const isTreeGrid =
      isCollectionTree && (view as Schema).widget === "tree-grid";
    const isManyToMany = (view as Schema).serverType === "MANY_TO_MANY";
    const autoAddNewRow = (view as any)[AUTO_ADD_ROW] ?? true;

    const { formAtom: parent, actionHandler: parentActionHandler } =
      useFormScope();
    const { formAtom, actionHandler, recordHandler, actionExecutor } =
      useFormHandlers(meta as unknown as ViewData<FormView>, record, {
        ...(parent !== fallbackFormAtom && {
          parent,
        }),
        context: viewContext,
        states: initFormFieldsStates,
      });

    const isNew = !record?.id || record?.id < 0;
    const onSaveAction =
      (view as Schema).serverType !== "ONE_TO_MANY" && view.onSave;
    const onNewAction = isNew && !record?._dirty && view.onNew;

    const formDirty = useAtomValue(
      useMemo(() => selectAtom(formAtom, (x) => x.dirty), [formAtom]),
    );
    const dirtyAtom = useViewDirtyAtom();
    const setDirty = useSetAtom(dirtyAtom);
    const hasSaved = _record._dirty || _record.id > 0;

    useEffect(() => {
      !isManyToMany && formDirty !== undefined && setDirty(formDirty);
    }, [isManyToMany, formDirty, setDirty]);

    const getParent = useCallback(() => {
      if (parentRef.current) return parentRef.current;
      const container = containerRef.current;
      const body = document.body;
      for (let i = 0; i < body.children.length; i++) {
        const element = body.children[i];
        if (element?.contains(container)) {
          return (parentRef.current = element);
        }
      }
    }, []);

    const widgetHandler = useRef<FormWidgetsHandler>(null);
    const getFieldErrors = useGetErrors();

    // re-check the row fields before reading their errors: values set by an
    // action can be saved before the fields have re-validated
    const getErrors = useAtomCallback(
      useCallback(
        (get) => {
          const handler = widgetHandler.current;
          return handler
            ? handler.getErrors(formAtom)
            : (getFieldErrors(get(formAtom)) ?? undefined);
        },
        [formAtom, getFieldErrors],
      ),
    );

    const checkInvalid = useCallback(() => getErrors() ?? null, [getErrors]);

    const handleCancel = useCallback(
      (columnIndex?: number) =>
        onCancel?.(record, rowIndex, columnIndex ?? cellIndex!),
      [onCancel, record, rowIndex, cellIndex],
    );

    const isRecordSavable = useAtomCallback(
      useCallback(
        (get) => {
          const formState = get(formAtom);
          return !isEqual(record, formState.record) || !hasSaved;
        },
        [formAtom, record, hasSaved],
      ),
    );

    const handleSave = useAtomCallback(
      useCallback(
        async (get, set, options?: HandleSaveOptions) => {
          const { saveFromEdit, columnIndex, saveFromAction, forceValidate } =
            options ?? {};

          const input = document.activeElement as HTMLInputElement;
          const elem = containerRef.current;
          if (input && elem?.contains(input)) {
            input.blur?.();
            input.focus?.();
          }

          await actionExecutor.waitFor();

          if (!saveFromAction) {
            await actionExecutor.wait();
          }

          // validIf/showIf/etc. are applied by recordHandler on a debounced
          // (requestIdleCallback/timer) schedule, so force it to run now
          // instead of racing against that timer before reading form errors.
          recordHandler.flush();

          // untouched new row: discard silently, unless explicitly saving (Enter/Ctrl+S/Save)
          if (!forceValidate && !hasSaved) {
            const { record: currentRecord, original } = get(formAtom);
            if (isEqual(currentRecord, original)) {
              return handleCancel(columnIndex);
            }
          }

          if (onSaveAction) {
            await actionExecutor.execute(onSaveAction);
          }

          const formState = get(formAtom);

          const checkErrors = () => {
            const errors = getErrors();
            if (errors) {
              if (errors.length) {
                showErrors(errors);
              }
              return true;
            }
            return false;
          };

          // check record changes
          // if saved record is same then discard the editing
          if (!isRecordSavable()) {
            if (checkErrors()) {
              return Promise.reject();
            }
            return onSave?.(
              record,
              rowIndex,
              columnIndex ?? cellIndex!,
              false,
              saveFromEdit || expand,
            );
          }

          if (checkErrors()) {
            return Promise.reject();
          }

          return await onSave?.(
            {
              ...compactM2MValues(formState.record, formState.meta),
              _dirty: formState.dirty,
              ...(isTreeGrid && {
                ...(isLastRow &&
                  !saveFromEdit && {
                    selected: false,
                  }),
                _changed: true,
                _original: formState.original,
              }),
            },
            rowIndex,
            columnIndex ?? cellIndex!,
            true,
            saveFromEdit,
          );
        },
        [
          expand,
          isLastRow,
          actionExecutor,
          recordHandler,
          formAtom,
          record,
          getErrors,
          onSaveAction,
          onSave,
          rowIndex,
          cellIndex,
          isTreeGrid,
          isRecordSavable,
          hasSaved,
          handleCancel,
        ],
      ),
    );

    const handleRecordCommit = useAtomCallback(
      useCallback(
        (get, set, options?: EditableCommitOptions) => {
          const { record } = get(formAtom);

          if (isEqual(record, recordRef.current)) {
            return;
          }

          recordRef.current = record;

          return handleSave({
            saveFromEdit: true,
            saveFromAction: options?.saveFromAction,
          });
        },
        [formAtom, handleSave],
      ),
    );

    // the row is saved: the parent save that follows commits the editable
    // widgets, which must not save this row again
    const markCommitted = useAtomCallback(
      useCallback(
        (get) => {
          recordRef.current = get(formAtom).record;
        },
        [formAtom],
      ),
    );

    useEffect(() => {
      actionHandler.setRefreshHandler(
        parentActionHandler.refresh.bind(parentActionHandler),
      );
      actionHandler.setSaveHandler(async () => {
        await executeWithoutQueue(() =>
          handleSave({
            saveFromEdit: true,
            saveFromAction: true,
            forceValidate: true,
          }),
        );
        markCommitted();
        return parentActionHandler.save.bind(parentActionHandler)();
      });
    }, [actionHandler, parentActionHandler, handleSave, markCommitted]);

    useTabShortcut({
      key: "g",
      altKey: true,
      action: useHandleFocus(containerRef),
    });

    const handleExpand = useCallback(async () => {
      await handleRecordCommit();
      onExpand?.(gridRow, !gridRow.expand);
    }, [gridRow, onExpand, handleRecordCommit]);

    const handleKeyDown = useAtomCallback(
      useCallback(
        function handleKeyDown(get, set, e: KeyboardEvent<HTMLDivElement>) {
          if (e.defaultPrevented && e.detail !== 1) return;
          if (e.key === `Escape`) {
            return handleCancel?.(
              findColumnIndexByNode(e.target as HTMLElement),
            );
          }
          if (e.key === `Enter`) {
            const shouldAddSubLine = e.ctrlKey && onAddSubLine;
            const savable = isRecordSavable();
            return handleSave?.({
              saveFromEdit:
                (!autoAddNewRow && savable) || expand || shouldAddSubLine
                  ? true
                  : undefined,
              columnIndex: findColumnIndexByNode(e.target as HTMLElement),
              forceValidate: true,
            }).then(async () => {
              if (shouldAddSubLine) {
                if (!isNew || autoAddNewRow) {
                  !expand && (await handleExpand());
                  onAddSubLine(record);
                }
              } else if (!autoAddNewRow && isLastRow && savable) {
                set(newItemAtom, { refId: record.id });
              }
            });
          }
        },
        [
          isNew,
          expand,
          record,
          autoAddNewRow,
          newItemAtom,
          isLastRow,
          isRecordSavable,
          onAddSubLine,
          handleExpand,
          handleSave,
          handleCancel,
        ],
      ),
    );

    const handleClickOutside = useCallback(
      (e: Event) => {
        if (e.defaultPrevented) return;
        const parent = getParent();

        if (parent && !parent?.contains?.(e.target as Node)) {
          return;
        }

        return handleRecordCommit();
      },
      [getParent, handleRecordCommit],
    );

    const handleCellClick = useCallback(
      (e: SyntheticEvent, col: GridColumn, colIndex: number) => {
        const shouldCommitAndAdd = !autoAddNewRow && (record.id ?? 0) <= 0;
        if (shouldCommitAndAdd && (col as Schema).widget === "new-icon") {
          // handle same way as saved with enter key press
          handleKeyDown({
            key: "Enter",
          } as KeyboardEvent<HTMLDivElement>);
        } else {
          onCellClick?.(e, col, colIndex, gridRow, rowIndex);
        }
      },
      [onCellClick, handleKeyDown, gridRow, rowIndex, autoAddNewRow, record.id],
    );

    const CustomLayout = useMemo(
      () => (props: LayoutProps) => (
        <FormLayoutComponent
          {...props}
          hasSaved={hasSaved}
          expandState={expandState}
          onCellClick={handleCellClick}
          onExpand={handleExpand}
          onCancel={handleCancel}
        />
      ),
      // eslint-disable-next-line react-hooks/exhaustive-deps
      [expandState, handleCancel],
    );

    useImperativeHandle(ref, () => {
      return {
        formAtom,
        invalid: checkInvalid,
        onSave: handleSave,
        onCancel: handleCancel,
      };
    }, [checkInvalid, formAtom, handleSave, handleCancel]);

    useEffect(() => {
      return addWidgetValidator(checkInvalid);
    }, [addWidgetValidator, checkInvalid]);

    useEffect(() => {
      return addEditableWidget(handleRecordCommit);
    }, [addEditableWidget, handleRecordCommit]);

    useAsyncEffect(async () => {
      setCommit?.(handleRecordCommit);
      return () => {
        setCommit?.(null);
      };
    }, [handleRecordCommit, setCommit]);

    useAsyncEffect(async () => {
      if (onNewAction) {
        await actionExecutor.execute(onNewAction);
      }
    }, [onNewAction, actionExecutor]);

    useEffect(() => {
      onInit?.();
    }, [onInit]);

    const { role } = props as React.HTMLAttributes<HTMLDivElement>;
    const testId = findDataProp(props, "data-testid");
    const ariaRowIndex = findAriaProp(props, "aria-rowindex");
    const ariaSelected = findAriaProp(props, "aria-selected");

    return (
      <>
        {!(view as Schema).serverType && (
          <MainShortcuts handleSave={handleSave} />
        )}
        <FormOverlayFocusTrap initialFocus={false}>
          <Box
            ref={containerRef}
            className={clsx(className, styles.container)}
            d="flex"
            onKeyDown={handleKeyDown}
            role={role}
            aria-rowindex={ariaRowIndex}
            aria-selected={ariaSelected}
            data-testid={testId}
          >
            <ClickAwayListener onClickAway={handleClickOutside}>
              <Box d="flex">
                <FormWidgetProviders ref={widgetHandler}>
                  {/* keep the parent editable scope: a button in the row
                      commits the row through it */}
                  <ScopeProvider
                    scope={FormEditableScope}
                    value={editableScope}
                  >
                    <FormComponent
                      {...({} as FormProps)}
                      schema={view}
                      fields={fields!}
                      layout={CustomLayout as unknown as FormLayout}
                      layoutProps={{ columns }}
                      readonly={false}
                      formAtom={formAtom}
                      actionHandler={actionHandler}
                      actionExecutor={actionExecutor}
                      recordHandler={recordHandler}
                    />
                  </ScopeProvider>
                </FormWidgetProviders>
              </Box>
            </ClickAwayListener>
          </Box>
        </FormOverlayFocusTrap>
      </>
    );
  },
);

function MainShortcuts({
  handleSave,
}: {
  handleSave?: (options?: HandleSaveOptions) => Promise<unknown>;
}) {
  useTabShortcut({
    key: "s",
    ctrlKey: true,
    action: useCallback(() => {
      void (async () => {
        await handleSave?.({ forceValidate: true });
      })();
    }, [handleSave]),
  });

  return null;
}
