import { useAtomCallback } from "jotai/utils";
import deepGet from "lodash/get";
import deepEqual from "lodash/isEqual";
import deepSet from "lodash/set";
import { useCallback, useEffect, useMemo, useRef } from "react";
import { produce } from "immer";

import { DataSource } from "@/services/client/data";
import { DataRecord } from "@/services/client/data.types";
import { Schema } from "@/services/client/meta.types";
import { useViewMeta } from "@/view-containers/views/scope";

import { FormAtom, ValueAtom } from "../../views/form/builder/types";

export async function fetchRelated({
  value,
  field,
  related,
  refetch,
}: {
  value: DataRecord;
  field: Schema;
  related: string[];
  refetch?: boolean;
}) {
  if (value && value.id && value.id > 0 && field.perms?.read !== false) {
    const { targetName, target } = field;
    const dataSource = new DataSource(target);
    const missing = refetch
      ? related
      : related.filter((x) => {
          let current = value;
          for (const key of x.split(".")) {
            current = current[key];
            if (current === undefined) return true;
            if (current === null) return false;
          }
          return false;
        });
    if (missing.length > 0) {
      try {
        const { version, ...rec } = await dataSource.read(
          value.id,
          { fields: missing },
          true,
        );
        // values read for display keep the value a reference: an editor
        // gives it its version only when it's edited
        return {
          ...value,
          ...rec,
          $version: value.$version ?? version,
          ...(!field?.editor && { version: undefined }),
        };
      } catch {
        return { ...value, [targetName]: value[targetName] ?? value.id };
      }
    }
  }
  return value;
}

export function useFieldRelated({
  field,
  dottedOnly,
}: {
  field: Schema;
  dottedOnly?: boolean;
}) {
  const { findItems } = useViewMeta();
  const { name = "", targetName, colorField } = field;

  const related = useMemo(() => {
    const prefix = `${name}.`;
    const items = findItems();
    const dotted = items
      .filter((x) => x.name?.startsWith(prefix))
      .map((x) => x.name as string)
      .map((x) => x.substring(prefix.length));

    const relatedFields = items
      .map((x) => [x.depends?.split(","), x.viewer?.depends?.split(",")].flat())
      .flat()
      .filter(Boolean)
      .filter((x) => x.startsWith(prefix))
      .map((x) => x.substring(prefix.length));

    const names = dottedOnly
      ? [...dotted].filter(Boolean)
      : [...dotted, targetName, colorField, ...relatedFields].flat().filter(Boolean);

    return [...new Set(names)] as string[];
  }, [dottedOnly, findItems, name, targetName, colorField]);

  return related;
}

export function useEnsureRelated({
  field,
  formAtom,
  valueAtom,
  related,
}: {
  field: Schema;
  formAtom: FormAtom;
  valueAtom: ValueAtom<DataRecord>;
  related: string[];
}) {
  const { name = "" } = field;

  const valueRef = useRef<DataRecord>(null);
  const mountRef = useRef(false);

  useEffect(() => {
    mountRef.current = true;
    return () => {
      mountRef.current = false;
    };
  }, []);

  const ensureRelated = useCallback(
    async (value: DataRecord, refetch?: boolean) => {
      return await fetchRelated({ value, field, related, refetch });
    },
    [field, related],
  );

  const updateRelated = useAtomCallback(
    useCallback(
      async (get, set, value: DataRecord, refetch?: boolean) => {
        if (valueRef.current === value && !refetch) return;
        if (value) {
          const newValue = await ensureRelated(value, refetch);
          if (!deepEqual(newValue, value)) {
            valueRef.current = newValue;
            if (!mountRef.current) return;
            // related field of ref-select?
            if (field.related) {
              set(valueAtom, newValue, false, false);
              return;
            }
            const state = get(formAtom);
            const record = produce(state.record, (draft) => {
              deepSet(draft, name, newValue);

              // updated reference dotted fields in record
              Object.keys(draft).forEach((fieldName) => {
                if (fieldName.includes(".") && fieldName.startsWith(name)) {
                  draft[fieldName] = deepGet(draft, fieldName.split("."));
                }
              });
            });
            set(formAtom, {
              ...state,
              record,
            });
          } else {
            valueRef.current = value;
          }
        }
      },
      [ensureRelated, field.related, formAtom, name, valueAtom],
    ),
  );

  return {
    valueRef,
    ensureRelated,
    updateRelated,
  } as const;
}
