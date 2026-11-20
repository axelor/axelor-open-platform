// The router numbers the history entries it creates (`idx`) and can only block
// Back/Forward between numbered ones (see `useHistoryGuard`). A URL typed in the
// address bar or a plain `#/...` link adds an unnumbered entry, from which
// blocking would even reload the page (`history.go(0)`). So number such an entry,
// before the router sees it, from its real position relative to the entry it was
// reached from, given by the Navigation API. Without it, that position is unknown:
// number the entry as a new one, which typed URLs and `location.hash` changes are,
// but mark the number as guessed, so that no navigation from or to that entry
// or the entries derived from it is blocked: blocking would move to a wrong
// entry if the guess is wrong.

let lastHistoryIndex = 0;
let lastEntryIndex: number | undefined;
let lastGuessed = false;
let unknownEntry = false;

function getEntryIndex() {
  const { navigation } = window as {
    navigation?: { currentEntry?: { index: number } | null };
  };
  const index = navigation?.currentEntry?.index;
  return index == null || index < 0 ? undefined : index;
}

function rememberHistoryIndex() {
  const state = window.history.state;
  lastHistoryIndex = state?.idx ?? lastHistoryIndex;
  lastEntryIndex = getEntryIndex();
  lastGuessed = Boolean(state?.idxGuessed);
  unknownEntry = false;
}

export function trackHistoryIndex() {
  // PUSH/REPLACE rebuild the router state, dropping our marker. Their indices
  // still derive from the guessed one, so keep them unsafe for blocking too.
  const state = window.history.state;
  if (lastGuessed && state?.idx != null && !state.idxGuessed) {
    window.history.replaceState({ ...state, idxGuessed: true }, "");
  }
  rememberHistoryIndex();
}

/**
 * Whether the position of the history entry being navigated to (on Back/Forward)
 * relative to the current one is unknown.
 */
export function isUnknownHistoryEntry() {
  return unknownEntry;
}

// registered before the router's listener, so it runs first
window.addEventListener("popstate", () => {
  let state = window.history.state;
  if (state?.idx == null) {
    const entryIndex = getEntryIndex();
    const known = entryIndex != null && lastEntryIndex != null;
    state = known
      ? {
          ...state,
          idx: lastHistoryIndex + entryIndex - (lastEntryIndex ?? 0),
          ...(lastGuessed ? { idxGuessed: true } : {}),
        }
      : { ...state, idx: lastHistoryIndex + 1, idxGuessed: true };
    window.history.replaceState(state, "");
  }
  const unknown = lastGuessed || Boolean(state.idxGuessed);
  // A POP reads the destination's own marker instead of inheriting the source's.
  rememberHistoryIndex();
  unknownEntry = unknown;
});
