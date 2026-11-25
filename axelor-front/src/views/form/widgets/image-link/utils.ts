import { DataRecord } from "@/services/client/data.types";
import { safeGet } from "@/utils/objects";

/**
 * Replace the `{{path}}` placeholders of the text with the record values at
 * these paths.
 *
 * The text is user data, so placeholders are never compiled as expressions.
 *
 * @param text the text with placeholders
 * @param record the record to read the values from
 */
export function interpolate(text: string, record: DataRecord) {
  return text.replace(/\{\{\s*(.*?)\s*\}\}/g, (_, path: string) => {
    const value = safeGet(record, path);
    return value == null ? "" : `${value}`;
  });
}
