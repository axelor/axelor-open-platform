import get from "lodash/get";
import isNumber from "lodash/isNumber";

import { GridColumn } from "@axelor/ui/grid";

import {
  Criteria,
  DataRecord,
  Filter,
  FilterOp,
} from "@/services/client/data.types";
import { i18n } from "@/services/client/i18n";
import { Moment, l10n, moment } from "@/services/client/l10n";
import { MetaData } from "@/services/client/meta";
import {
  Field,
  Property,
  SavedFilter,
  Widget,
} from "@/services/client/meta.types";
import { session } from "@/services/client/session";
import { getNextOf, getStartOf } from "@/utils/date";
import { toKebabCase } from "@/utils/names";
import { AdvancedSearchState } from "./types";

const ADVANCED_SEARCH_VIEWS = new Set(["grid", "cards", "kanban"]);

function fieldNameAppend(fieldName?: string, append?: string) {
  return (fieldName || "").endsWith(`.${append || ""}`)
    ? fieldName
    : `${fieldName}.${append}`;
}

export function isAdvancedSearchView(view?: string) {
  return ADVANCED_SEARCH_VIEWS.has(view ?? "");
}

function getCriteria(
  criteria: Filter,
  fields?: MetaData["fields"],
  jsonFields?: MetaData["jsonFields"],
) {
  const { timeUnit = "d", value2 } = criteria;
  let { fieldName, operator, value } = criteria;

  // skip empty field or empty operator criteria
  if (!fieldName || !operator) return;

  const jsonField = get(jsonFields || {}, fieldName!);
  const field = fields?.[fieldName!] || jsonField;
  const user = session.info!.user;
  const userId = user?.id;
  const userGroup = user?.group;

  function getValue(value: Date | Moment) {
    if (typeof value === "object" && value instanceof moment) {
      if (((field as any)?.type || "").toLowerCase() === "date") {
        return (value as Moment).startOf("day").format("YYYY-MM-DD");
      }
      return (value as Moment)?.toDate ? (value as Moment).toDate() : value;
    }
    return value;
  }

  if (operator === "$isCurrentUser") {
    return {
      fieldName: fieldNameAppend(fieldName, "id"),
      operator: "=",
      value: userId,
    };
  }

  if (operator === "$isCurrentGroup") {
    return {
      fieldName: fieldNameAppend(fieldName, "code"),
      operator: "=",
      value: userGroup,
    };
  }

  if (operator === "$inCurrent") {
    const now = moment().locale(l10n.getLocale());
    return {
      operator: "and",
      criteria: [
        {
          fieldName,
          operator: ">=",
          value: getValue(getStartOf(now, timeUnit)),
        },
        {
          fieldName,
          operator: "<",
          value: getValue(getNextOf(now.clone(), timeUnit)),
        },
      ],
    };
  }

  if (operator === "$inPast") {
    const now = moment().locale(l10n.getLocale());
    return {
      operator: "and",
      criteria: [
        {
          fieldName,
          operator: ">=",
          value: getValue(
            now.clone().subtract(value, timeUnit).startOf(timeUnit),
          ),
        },
        {
          fieldName,
          operator: "<",
          value: getValue(getNextOf(now.clone(), timeUnit)),
        },
      ],
    };
  }

  if (operator === "$inNext") {
    const now = moment().locale(l10n.getLocale());
    return {
      operator: "and",
      criteria: [
        {
          fieldName,
          operator: ">=",
          value: getValue(getStartOf(now, "day")),
        },
        {
          fieldName,
          operator: "<",
          value: getValue(
            getNextOf(now.clone().add(value, timeUnit), timeUnit),
          ),
        },
      ],
    };
  }

  if (["$isTrue", "$isFalse"].includes(operator)) {
    if (operator === "$isFalse") {
      return {
        operator: "or",
        criteria: [
          {
            fieldName,
            operator: "isNull",
          },
          {
            fieldName,
            operator: "=",
            value: false,
          },
        ],
      };
    }
    return {
      fieldName,
      operator: "=",
      value: operator === "$isTrue",
    };
  }

  if (["$isEmpty", "$notEmpty"].includes(operator)) {
    const isEmpty = operator === "$isEmpty";
    return {
      operator: isEmpty ? "or" : "and",
      criteria: [
        {
          fieldName,
          operator: isEmpty ? "isNull" : "notNull",
        },
        {
          fieldName,
          operator: isEmpty ? "=" : "!=",
          value: "",
        },
      ],
    };
  }

  if (field) {
    switch (toKebabCase(field.type as string)) {
      case "one-to-one":
      case "many-to-one": {
        if (!["isNull", "notNull"].includes(operator)) {
          if (!value) return null;
          let subField = field.targetName;
          if (["in", "notIn"].includes(operator)) {
            subField = "id";
            value = value && value.map((v: DataRecord) => v.id);
          }
          fieldName = `${jsonField ? fieldName : field.name}.${subField}`;
        }
        break;
      }
      case "one-to-many":
      case "many-to-many": {
        if (["in", "notIn"].includes(operator)) {
          if (!value) return null;
          fieldName = `${jsonField ? fieldName : field.name}.id`;
          value = value && value.map((v: DataRecord) => v.id);
        } else if (["isNull", "notNull"].includes(operator)) {
          fieldName = `${jsonField ? fieldName : field.name}.id`;
          value = undefined;
        }
        break;
      }
      case "date":
      case "datetime":
        if (value) {
          let v1 = value;
          switch (operator) {
            case "=":
            case "!=":
            case "between":
            case "notBetween": {
              let v2 = ["=", "!="].includes(operator) ? v1 : value2 || v1;

              v1 = getValue(getStartOf(v1, "day"));
              v2 = getValue(getNextOf(v2, "day"));

              const flag = ["=", "between"].includes(operator);

              return {
                operator: flag ? "and" : "or",
                criteria: [
                  {
                    fieldName,
                    operator: flag ? ">=" : "<",
                    value: v1,
                  },
                  {
                    fieldName,
                    operator: flag ? "<" : ">=",
                    value: v2,
                  },
                ],
              };
            }
            case "<":
            case ">=":
              value = getValue(getStartOf(value, "day"));
              break;
            case ">":
              operator = ">=";
              value = getValue(getNextOf(moment(value), "day"));
              break;
            case "<=":
              operator = "<";
              value = getValue(getNextOf(moment(v1), "day"));
              break;
            default:
              break;
          }
        }
        break;
      default:
        break;
    }

    return {
      ...criteria,
      operator,
      fieldName,
      value,
      value2: value2 === null ? undefined : value2,
      timeUnit: !criteria.timeUnit ? undefined : timeUnit,
    };
  }

  return criteria;
}

export function getFreeSearchCriteria(
  text?: string,
  items?: Widget[],
  fields?: MetaData["fields"],
) {
  if (text) {
    const filters: Filter[] = [];
    const number = +text;

    items?.forEach((item) => {
      let fieldName = "";
      let operator = "like";
      let value: any = text;

      const field = fields?.[item?.name || ""] || item;
      const { name, targetName, jsonField } = field as Field;

      if (item.hidden || (item as GridColumn).visible === false) return;

      const { password, encrypted } = field as Property;
      if (password || encrypted) return;

      const type = toKebabCase((item as Field).serverType || field.type);
      switch (type) {
        case "integer":
        case "long":
        case "decimal":
          if (isNaN(number) || !isNumber(number)) return;
          if (
            type === "integer" &&
            (number > 2147483647 || number < -2147483648)
          )
            return;
          fieldName = name;
          operator = "=";
          value = number;
          break;
        case "text":
        case "string":
          fieldName = name;
          break;
        case "one-to-one":
        case "many-to-one":
          if (jsonField) {
            fieldName = name;
          } else if (targetName) {
            fieldName = name + "." + targetName;
          }
          break;
        case "boolean":
          if (/^(t|f|y|n|true|false|yes|no)$/.test(text)) {
            fieldName = name;
            operator = "=";
            value = /^(t|y|true|yes)$/.test(text);
          }
          break;
        default:
          break;
      }

      if (!fieldName) return;

      filters.push({
        fieldName: fieldName,
        operator: operator as FilterOp,
        value: value,
      });
    });

    return filters;
  }
  return [];
}

export function getContextFieldFilter(
  contextField: AdvancedSearchState["contextField"],
): (Filter & { title?: string }) | null {
  if (!contextField?.field?.name) return null;
  const { field, value } = contextField;
  const { name, targetName = "" } = field;
  const { id } = value ?? {};
  const trTargetName = `$t:${targetName}`;
  const title = value?.[trTargetName] ?? value?.[targetName];
  const fieldName = `${name}.id`;
  return id > 0 ? { fieldName, operator: "=", value: id, title } : null;
}

export function findContextField(
  filter: Criteria,
  contextFields: Field[],
): AdvancedSearchState["contextField"] {
  const { operator, criteria } = filter;
  if (operator === "and" && criteria?.length) {
    const {
      fieldName,
      operator,
      value: id,
      title,
    } = criteria[0] as Filter & { title?: string };
    const baseFieldName = fieldName?.replace(/\.id$/, "");
    const field = contextFields?.find((field) => field.name === baseFieldName);
    if (field && operator === "=" && id > 0) {
      const { targetName = "name" } = field;
      const value = { id, [targetName]: title };
      return { field, value };
    }
  }

  return null;
}

export function fillArchiveCriteria(
  archiveType: AdvancedSearchState["archiveType"],
  criteria: (Criteria | Filter)[],
  operator: Criteria["operator"],
): {
  criteria: (Criteria | Filter)[];
  operator: Criteria["operator"];
  _archived: boolean;
} {
  const _archived = archiveType !== "default";
  if (archiveType === "archived") {
    const archiveCriteria = [
      { fieldName: "archived", operator: "=", value: true },
    ] as Filter[];

    return {
      _archived,
      criteria: criteria.length
        ? [
            { criteria, operator },
            {
              criteria: archiveCriteria,
              operator: "and",
            },
          ]
        : archiveCriteria,
      operator: "and",
    };
  }
  return { _archived, criteria, operator };
}

export function prepareAdvanceSearchQuery(
  state: AdvancedSearchState,
  hasEditorApply?: boolean,
) {
  const {
    domains,
    filters,
    archiveType,
    editor,
    contextField,
    fields = {},
    jsonFields = {},
  } = state;
  const _domains = domains
    ?.filter((d) => d.checked)
    .map(({ checked, ...d }) => ({
      ...d,
    }));

  const getEditorCriteria = (criteria: Criteria["criteria"]) =>
    (criteria || [])
      .map((c) => getCriteria(c as Filter, fields, jsonFields) as Filter)
      .filter((c) => c);

  const getEditor = (filter: SavedFilter) => {
    const editor: Criteria = JSON.parse(filter.filterCustom);
    if (editor.criteria) {
      editor.criteria = getEditorCriteria(editor.criteria);
      if (!editor.operator) {
        editor.operator = "and";
      }
    }
    return editor;
  };

  const {
    id,
    title,
    operator: editorOperator,
    criteria: editorCriteria,
  } = editor ?? {};
  const _operator = editorOperator ?? "and";
  const _criteria: Criteria["criteria"] = getEditorCriteria(editorCriteria);

  const totalCriteria =
    _criteria?.filter((c) => (c as Filter).operator)?.length ?? 0;

  const { _archived, ...filterCriteria } = fillArchiveCriteria(
    archiveType,
    _criteria,
    _operator,
  );
  let { criteria, operator } = filterCriteria;

  const contextFieldFilter = getContextFieldFilter(contextField);
  if (contextFieldFilter) {
    criteria = [
      contextFieldFilter,
      ...(criteria?.length ? [{ operator, criteria }] : []),
    ];
    operator = "and";
  }

  const $filters = filters?.filter(
    (f) => f.id !== id && f.checked && f.filterCustom,
  );

  if (!hasEditorApply) {
    if ($filters?.length) {
      criteria = [
        ...criteria,
        {
          operator,
          criteria: $filters.map(getEditor),
        },
      ];
    }
  }

  const allfilters = [...(_domains || []), ...($filters || [])];
  const totalFilters = allfilters.length;
  const filterTitle = id ? title : "";
  const searchTextLabel =
    filterTitle ||
    (totalFilters
      ? totalFilters === 1
        ? allfilters[0]?.title
        : i18n.get("Filters ({0})", totalFilters)
      : "") ||
    (totalCriteria ? i18n.get("Custom ({0})", totalCriteria) : "");

  return {
    ...state,
    appliedContextField: contextField,
    searchTextLabel,
    searchText: "",
    query: {
      _archived,
      _domains,
      operator,
      criteria,
    },
  };
}

export function getExportFieldNames(items?: (Widget | GridColumn)[]) {
  return (
    items
      ?.filter(
        (item) =>
          item.name &&
          (item as GridColumn).visible !== false &&
          (item as GridColumn).searchable !== false,
      )
      .map((item) => item.name!) ?? []
  );
}
