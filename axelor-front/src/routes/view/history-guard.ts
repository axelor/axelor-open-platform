import { NavigationType } from "react-router";

export type HistoryBlock = { reason: "modal" } | null;

/** Decide whether a history traversal must be blocked. No mutations. */
export function getHistoryBlock({
  historyAction,
  unknownEntry,
  modal,
}: {
  historyAction: NavigationType;
  unknownEntry: boolean;
  modal: boolean;
}): HistoryBlock {
  // Unknown history positions cannot be safely restored: let them through.
  if (historyAction !== NavigationType.Pop || unknownEntry) return null;
  if (modal) return { reason: "modal" };
  return null;
}
