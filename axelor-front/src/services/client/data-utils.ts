import isEqual from "lodash/isEqual";
import getObjValue from "lodash/get";
import setObjValue from "lodash/set";
import { produce } from "immer";

import { compactJson, isReferenceField } from "@/views/form/builder/utils";
import { DataRecord } from "./data.types";
import { Property, Schema } from "./meta.types";

/**
 * Checks if the given name is the name of a dummy field.
 * A dummy field is a field that exists in the view, but not in the model.
 *
 */
export function isDummy(name: string, fieldNames: string[]) {
  return (
    // in model
    !fieldNames.includes(name) &&
    // if a dot field exist, consider field to be part the model
    !fieldNames
      .filter((key) => key.includes("."))
      .map((key) => key.split(".")[0])
      .includes(name) &&
    // id and version may not be in fieldNames
    !["id", "version", "$version"].includes(name) &&
    // special case for enum fields
    !(name.endsWith("$value") && fieldNames.includes(name.slice(0, -6))) &&
    // extra data
    !["$attachments", "$processInstanceId", "_dirty", "_fetched"].includes(
      name,
    ) &&
    // key of translatable fields
    !name.startsWith("$t:")
  );
}

export function extractDummy(
  record: DataRecord,
  fieldNames: string[],
): Record<string, any> {
  return Object.entries(record)
    .filter(([k]) => isDummy(k, fieldNames))
    .reduce((prev, [k, v]) => ({ ...prev, [k]: v }), {});
}

/**
 * Checks if the given name is the name of a clean dummy field.
 * A clean dummy field is a dummy field that cannot dirty the view.
 *
 */
export function isCleanDummy(name: string) {
  const checkDummy = (symb: string) =>
    name.split(".").some((x) => x.startsWith(symb));
  return checkDummy("$") || checkDummy("__");
}

export function getBaseDummy(name: string) {
  return name.replace(/^\$+/, "");
}

export function isNil(value: any): value is null | undefined {
  return value === null || value === undefined;
}

export function isPlainObject(value: any): value is Record<string, any> {
  return value?.constructor === Object;
}

export function extractCleanDummy(record: DataRecord): Record<string, any> {
  return Object.entries(record)
    .filter(([k]) => isCleanDummy(k))
    .reduce((prev, [k, v]) => ({ ...prev, [k]: v }), {});
}

export function excludeCleanDummy(record: DataRecord): DataRecord {
  return Object.entries(record)
    .filter(([k]) => !isCleanDummy(k))
    .reduce((prev, [k, v]) => ({ ...prev, [k]: v }), {});
}

export function mergeCleanDummy(record: DataRecord): DataRecord {
  const data = { ...record };
  const dummy = extractCleanDummy(record);

  //XXX: merge dummy fields by removing `$`, should be removed in next major release
  Object.entries(dummy).forEach(([k, v]) => {
    const n = getBaseDummy(k);
    data[n] = data[n] ?? v;
  });

  return data;
}

function compact<T>(value: T): T {
  if (Array.isArray(value)) {
    return value.filter((x) => !isNil(x)).map((x) => compact(x)) as any;
  }
  if (isPlainObject(value)) {
    if (value.id > 0 && value.version === undefined) return value.id;
    const result = Object.entries(value)
      .filter(([k, v]) => !isNil(v) && k !== "selected") // ignore null, undefined and selected
      .map(([k, v]) => [k, compact(v)]) // compact children
      .map(([k, v]) => [k, isPlainObject(v) ? excludeCleanDummy(v) : v]) // exclude clean dummy fields
      .reduce((prev, [k, v]) => ({ ...prev, [k]: v }), {}) as any;
    if (value.$id) result.id = result.id || value.$id; // make sure to use dummy id
    return result;
  }
  return value;
}

export function equals(value: DataRecord, other: DataRecord): boolean {
  const a = compact(value);
  const b = compact(other);
  return isEqual(a, b);
}

export function diff(a: DataRecord, b: DataRecord): DataRecord {
  if (a === b) return a;
  if (a === null || b === null) return a;
  if (!a && !b) return a;
  if (!a.id || a.id < 1) return a;

  const result = Object.entries(a).reduce((prev, [key, value]) => {
    if (key === "id" || key === "version" || !equals(value, b[key])) {
      return { ...prev, [key]: value };
    }
    return prev;
  }, {});

  return result;
}

/**
 * Make `equals` compare a record by its contents even when it has no version:
 * compact() would take it as a reference and compare its id only.
 */
function withContents(value: DataRecord) {
  return value?.version === undefined ? { ...value, version: null } : value;
}

function toCompact(value: DataRecord | null | undefined) {
  if (!value) return value;
  if (value.version === undefined) return value;
  if (!value.id) return value;
  const { version: $version, ...rest } = value;
  return { ...rest, $version };
}

/**
 * Gives a reference value its version, so that the changes made to it through
 * its editor are applied by the save request (it is otherwise sent as a
 * reference, with $version only).
 */
export function toEditable<T extends DataRecord | null | undefined>(
  value: T,
): T {
  if (!value || (value.id ?? 0) <= 0) return value;
  if (!isNil(value.version) || isNil(value.$version)) return value;
  return { ...value, version: value.$version };
}

function isEditorReference(item?: Schema): item is Schema {
  return Boolean(item && isReferenceField(item) && item.editor);
}

/**
 * Whether the given values hold a value for an editor reference, also in the
 * rows of collections: references compare by id, so a change in it isn't seen
 * by `equals`.
 */
function hasEditorValues(
  values: DataRecord,
  findItem?: (fieldName: string) => Schema | undefined,
): boolean {
  if (!findItem) return false;
  return Object.entries(values).some(([key, value]) => {
    if (isPlainObject(value)) return isEditorReference(findItem(key));
    if (Array.isArray(value)) {
      const findRowItem = (name: string) => findItem(`${key}.${name}`);
      return value.some(
        (item) => isPlainObject(item) && hasEditorValues(item, findRowItem),
      );
    }
    return false;
  });
}

/**
 * Whether the record, as saved, is changed in the new value: the referenced
 * record is then updated by the save, whether the change makes the form dirty
 * or not. Fields the editor doesn't show count as well (e.g. set by an action),
 * but not its dummy fields and the internal state.
 */
export function isRecordEdited(
  record: DataRecord,
  value: DataRecord,
  fields: Record<string, Property> = {},
  dummies: string[] = [],
) {
  const names = new Set([
    ...Object.keys(record ?? {}),
    ...Object.keys(value ?? {}),
  ]);
  return [...names].some((name) => {
    if (["id", "version", "selected"].includes(name)) return false;
    if (/^[$_]/.test(name) || dummies.includes(name)) return false;
    const a = record?.[name];
    const b = value?.[name];
    if (isNil(a) && isNil(b)) return false;
    if (fields[name]?.json) return !isEqual(toJSON(a), toJSON(b));
    return !equals(a, b);
  });
}

/**
 * Names of the items of an editor that aren't fields of its model: its dummy
 * fields, whose values aren't saved with the record.
 */
export function getEditorDummies(
  items: Schema[] = [],
  fields: Record<string, Property> = {},
): string[] {
  return items.flatMap((item) => [
    ...(item.name && !fields[item.name] ? [item.name] : []),
    ...(item.type !== "panel-related"
      ? getEditorDummies(item.items, fields)
      : []),
  ]);
}

/**
 * Whether the value of the given name is saved with the record of an editor
 * reference: not a dummy field of its editor, nor the internal state.
 */
function isSavedField(item: Schema, name: string) {
  if (/^[$_]/.test(name)) return false;
  const fields = item.editor?.fields ?? item.fields;
  return !getEditorDummies(item.editor?.items, fields).includes(name);
}

/**
 * Whether the record of an editor reference is changed in the new value (see
 * `isRecordEdited`), with the fields and dummy fields of its editor.
 */
function isReferenceEdited(item: Schema, prev: DataRecord, next: DataRecord) {
  const fields = item.editor?.fields ?? item.fields;
  return isRecordEdited(
    next,
    prev,
    fields,
    getEditorDummies(item.editor?.items, fields),
  );
}

/**
 * Gives their version to the editor references holding the given dotted field
 * path, innermost first, when a value under them is changed (e.g. by an
 * action), so that the save request applies the change. A change to a dummy
 * field doesn't change the record holding it, nor those holding that one.
 */
export function toEditableReferences(
  record: DataRecord,
  path: string,
  findItem?: (fieldName: string) => Schema | undefined,
) {
  const names = path.split(".");
  for (let i = names.length - 1; i > 0; i--) {
    const name = names.slice(0, i).join(".");
    const item = findItem?.(name);
    if (!isEditorReference(item)) continue;
    if (!isSavedField(item, names[i])) return;
    setObjValue(record, name, toEditable(getObjValue(record, name)));
  }
}

/**
 * Applies `toEditableValue` to the fields of the given record value.
 */
function toEditableFields(
  prev: DataRecord,
  value: DataRecord,
  path: string,
  findItem?: (fieldName: string) => Schema | undefined,
) {
  return Object.entries(value).reduce((acc, [key, nested]) => {
    const next = toEditableValue(prev[key], nested, `${path}.${key}`, findItem);
    return next === nested ? acc : { ...acc, [key]: next };
  }, value);
}

/**
 * Gives its version to a value replacing the same record of an editor
 * reference when its values are changed, also in the editor references it
 * holds, and in the rows of a collection replacing the same rows (another
 * record is a selection, kept as a reference).
 */
function toEditableValue(
  prev: unknown,
  value: unknown,
  path: string,
  findItem?: (fieldName: string) => Schema | undefined,
): unknown {
  if (Array.isArray(value)) {
    if (!Array.isArray(prev)) return value;
    const rows = value.map((row) => {
      const found =
        isPlainObject(row) && row.id
          ? prev.find((x) => x?.id === row.id)
          : undefined;
      return found ? toEditableFields(found, row, path, findItem) : row;
    });
    return rows.some((row, i) => row !== value[i]) ? rows : value;
  }

  const item = findItem?.(path);
  if (
    !isEditorReference(item) ||
    !isPlainObject(prev) ||
    !isPlainObject(value) ||
    !value.id ||
    prev.id !== value.id
  ) {
    return value;
  }

  // nested editor references first: a changed one compares by id only
  const result = toEditableFields(prev, value, path, findItem);

  // Replacing the same record must keep earlier edits eligible for saving.
  if (prev.version != null) {
    return { ...result, version: result.version ?? prev.version };
  }

  const edited =
    result !== value ||
    isReferenceEdited(
      item,
      Object.fromEntries(Object.keys(value).map((k) => [k, prev[k]])),
      value,
    );

  return edited
    ? toEditable({
        ...result,
        $version: result.$version ?? prev.version ?? prev.$version,
      })
    : value;
}

/**
 * Sets the value at the given dotted path and, when it changes, gives their
 * version to the editor references holding it (see `toEditableReferences`)
 * and to the changed editor references it replaces (see `toEditableValue`).
 */
export function setEditableValue(
  record: DataRecord,
  path: string,
  value: unknown,
  findItem?: (fieldName: string) => Schema | undefined,
) {
  const prev = getObjValue(record, path);
  if (isEqual(prev, value)) {
    setObjValue(record, path, value);
    return;
  }
  setObjValue(record, path, toEditableValue(prev, value, path, findItem));
  // A dummy-only replacement stays a reference to the same id. Promote
  // ancestors only if the prepared value changes what will be saved.
  if (!equals(prev, getObjValue(record, path))) {
    toEditableReferences(record, path, findItem);
  }
}

function updateItem(item: DataRecord) {
  if (item.id === null && item.cid) {
    return { ...item, id: item.cid };
  }
  return item;
}

function toJSON(value?: string | null) {
  try {
    return JSON.parse(value ?? "{}");
  } catch (err) {
    // handle error
  }
  return {};
}

function parseJsonField(value: unknown): Record<string, unknown> {
  try {
    if (typeof value === "string") return JSON.parse(value);
    if (value && typeof value === "object")
      return { ...value } as Record<string, unknown>;
  } catch {
    // ignore parse errors
  }
  return {};
}

export function getJsonFieldValue(
  record: DataRecord,
  field?: Pick<Property, "jsonField" | "jsonPath">,
) {
  if (!field?.jsonField || !field?.jsonPath) return undefined;
  const json = parseJsonField(record[field.jsonField]);
  return getObjValue(json, field.jsonPath);
}

/**
 * Update a JSON field on a record: parses the existing value from source,
 * applies updates, and stringifies it back onto the target record.
 */
export function updateJsonFieldValue(
  record: DataRecord,
  jsonField: string,
  source: DataRecord,
  updates: Record<string, unknown>,
) {
  const jsonValue = parseJsonField(source[jsonField]);
  for (const [path, value] of Object.entries(updates)) {
    setObjValue(jsonValue, path, value);
  }
  record[jsonField] = JSON.stringify(jsonValue);
}

/**
 * Re-expand dotted JSON field values on a record from its JSON string.
 * e.g. updates record["attrs.status"] from the parsed record["attrs"].
 */
export function expandJsonFieldValues(
  record: DataRecord,
  fieldNames: (string | undefined)[],
  fields?: Record<string, Property>,
) {
  for (const name of fieldNames) {
    if (!name) continue;
    const field = fields?.[name];
    if (field?.jsonField && field?.jsonPath) {
      record[name] = getJsonFieldValue(record, field);
    }
  }
}

export function updateRecord(
  target: DataRecord,
  source: DataRecord,
  fields?: Record<string, Property>,
  options?: {
    findItem?: (fieldName: string) => Schema | undefined;
    findJsonItem?: (fieldName: string) => Schema | undefined;
  },
) {
  const jsonFieldsValue: Record<string, Record<string, any>> = {};

  const { findItem, findJsonItem } = options || {};

  source = updateItem(source);

  // references compare by id: a changed editor value would look the same,
  // and so would the target itself when it's an editor's reference
  if (
    !hasEditorValues(source, findItem) &&
    equals(withContents(target), withContents(source))
  ) {
    return target;
  }

  const { id: _id } = target;
  let result = target;
  let changed = false;

  for (const [key, value] of Object.entries(source)) {
    let newValue = value;
    if (
      newValue === result[key] ||
      // check for numeric values
      (!isNaN(result[key]) && +newValue === +result[key])
    ) {
      continue;
    }

    // to set values of json fields
    if (key.includes(".") && findJsonItem?.(key)) {
      const [jsonField, ...fieldParts] = key.split(".");
      const subField = fieldParts.join(".");

      const currentValue =
        jsonFieldsValue[jsonField] ??
        (jsonFieldsValue[jsonField] = toJSON(result[jsonField]));

      if (!equals(getObjValue(currentValue, subField), value)) {
        const nextValue = toJSON(JSON.stringify(currentValue));
        setObjValue(nextValue, subField, value);
        changed = true;
        jsonFieldsValue[jsonField] = nextValue;
      }
      continue;
    }

    // to set values of editor dotted fields
    if (key.includes(".")) {
      // get parentField
      const fieldName = key.split(".").slice(0, -1).join(".");
      const viewItem = findItem?.(fieldName);
      if (isEditorReference(viewItem)) {
        result = produce(result, (draft) => {
          setEditableValue(draft, key, value, findItem);
        });
        changed = true;
      }
      continue;
    }

    if (fields?.[key]?.json) {
      newValue =
        newValue && compactJson(toJSON(newValue), { forContext: false });
    }

    let isSelectedChanged = false;
    let isDummyChanged = false;

    if (Array.isArray(value)) {
      const curr: DataRecord[] = result[key] ?? [];
      newValue = value.map((item) => {
        item = updateItem(item);
        const found = curr.find((x) =>
          item.id ? x.id === item.id : equals(x, item),
        );
        if (found) {
          if (found._changed) {
            item = { ...item, _changed: false, _original: undefined };
          }
          let newItem = updateRecord(
            found,
            item,
            fields,
            findItem && {
              findItem: (name: string) => findItem(`${key}.${name}`),
            },
          );
          if (found.selected !== item.selected) {
            newItem = { ...newItem, selected: item.selected };
            isSelectedChanged = true;
          }
          return newItem;
        }
        if (item.selected) {
          isSelectedChanged = true;
        }
        return item;
      });
    }

    if (isPlainObject(value)) {
      const curr: DataRecord = result[key] ?? {};
      if (curr.id === value.id) {
        const viewItem = findItem?.(key);
        const editable = isEditorReference(viewItem) ? toEditable(curr) : curr;
        if (editable.version! >= 0) {
          const updated = updateRecord(
            editable,
            value,
            fields,
            findItem && {
              findItem: (name: string) => findItem(`${key}.${name}`),
            },
          );
          if (updated === editable) {
            newValue = curr;
          } else if (
            editable !== curr &&
            isEditorReference(viewItem) &&
            !isReferenceEdited(viewItem, curr, updated)
          ) {
            // only dummy fields changed: still a reference, which compares by id
            const { version: _version, ...rest } = updated;
            newValue = rest;
            isDummyChanged = true;
          } else {
            newValue = updated;
          }
        } else {
          // update nested-editor values?
          newValue = { ...curr, $updatedValues: value };
        }
      } else {
        newValue = toCompact(value);
      }
    }

    const isChanged =
      key !== "selected" && (isDummyChanged || !equals(result[key], newValue));
    if (isChanged || isSelectedChanged) {
      changed = changed || isChanged;
      result = { ...result, [key]: newValue };
    }
  }

  const id = result.id || _id;
  return changed
    ? {
        ...result,
        _dirty: true,
        ...(id && { id }),
        // stringify json fields
        ...Object.keys(jsonFieldsValue).reduce(
          (vals, key) => ({
            ...vals,
            [key]: JSON.stringify({
              ...(key in source && toJSON(result[key])),
              ...jsonFieldsValue[key],
            }),
          }),
          {},
        ),
      }
    : result;
}

const IGNORE_FIELDS = ["_dirty", "_fetched"];

export function equalsIgnoreClean(
  value: DataRecord,
  other: DataRecord,
  canDirty: (name: string) => boolean,
): boolean {
  const a = compact(value);
  const b = compact(other);
  return _equalsIgnoreClean(a, b, canDirty);
}

function _equalsIgnoreClean(
  value: DataRecord,
  other: DataRecord,
  canDirty: (path: string) => boolean,
  pathPrefix: string = "",
): boolean {
  const keys = new Set(
    [...Object.keys(value), ...Object.keys(other)].filter(
      (key) => !IGNORE_FIELDS.includes(key),
    ),
  );

  for (const key of keys) {
    const path = pathPrefix ? `${pathPrefix}.${key}` : key;

    if (!canDirty(path)) continue;

    let a = value[key];
    let b = other[key];

    if (a === undefined || b === undefined) {
      continue;
    }

    if (isPlainObject(a) || isPlainObject(b)) {
      a = isPlainObject(a) ? a : { id: a };
      b = isPlainObject(b) ? b : { id: b };
      if (!_equalsIgnoreClean(a, b, canDirty, path)) {
        return false;
      }
    } else if (Array.isArray(a) || Array.isArray(b)) {
      a = Array.isArray(a) ? a : [];
      b = Array.isArray(b) ? b : [];

      if (a.length !== b.length) {
        return false;
      }

      for (let i = 0; i < a.length; ++i) {
        if (
          !b.some((x: unknown) => {
            return _equalsIgnoreClean(
              isPlainObject(a[i]) ? a[i] : { id: a[i] },
              isPlainObject(x) ? x : { id: x },
              canDirty,
              path,
            );
          })
        ) {
          return false;
        }
      }
    } else if (!isEqual(a, b)) {
      return false;
    }
  }

  return true;
}
