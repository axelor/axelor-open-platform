import { useCallback, useEffect } from "react";
import { type BlockerFunction, useBlocker } from "react-router";

import { isUnknownHistoryEntry } from "../history-index";
import { getHistoryBlock } from "./history-guard";

/**
 * Whether a modal (dialog, popup, modal drawer...) is open: every `@axelor/ui`
 * Dialog, plain or wrapped (`dialogs.*`, `showPopup`), renders this only while open.
 */
function modalOpen() {
  return document.querySelector("[role='dialog'][aria-modal='true']") !== null;
}

/**
 * Guard the browser Back/Forward buttons, which would otherwise change the
 * record or the tab behind the user's back: while a modal is open, they do
 * nothing, since a popup is opened for the current record and would write
 * into whatever replaced it.
 */
export function useHistoryGuard() {
  const shouldBlock = useCallback<BlockerFunction>(
    ({ historyAction }) =>
      getHistoryBlock({
        historyAction,
        unknownEntry: isUnknownHistoryEntry(),
        modal: modalOpen(),
      }) !== null,
    [],
  );

  const blocker = useBlocker(shouldBlock);

  useEffect(() => {
    if (blocker.state === "blocked") blocker.reset();
  }, [blocker]);
}
