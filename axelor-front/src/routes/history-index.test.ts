import { createHashRouter } from "react-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { isUnknownHistoryEntry, trackHistoryIndex } from "./history-index";

describe("history index repair", () => {
  let router: ReturnType<typeof createHashRouter>;
  let entry: { index: number };

  // Simulate a browser traversal arriving at its destination. The real router
  // then reads the repaired state and decides whether/how far to undo the POP.
  function pop(state: object | null, index: number, path = "/older") {
    entry.index = index;
    window.history.replaceState(state, "", `#${path}`);
    window.dispatchEvent(new PopStateEvent("popstate", { state }));
  }

  beforeEach(() => {
    entry = { index: 2 };
    vi.stubGlobal("navigation", { currentEntry: entry });
    pop({ idx: 2 }, 2, "/current");
    router = createHashRouter([{ path: "*", element: null }]);
    trackHistoryIndex();
    router.subscribe(trackHistoryIndex);
    router.getBlocker(
      "popup",
      ({ historyAction }) =>
        historyAction === "POP" && !isUnknownHistoryEntry(),
    );
    vi.spyOn(window.history, "go").mockImplementation(() => {});
  });

  afterEach(() => {
    router.dispose();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it("restores the current entry when Back reaches an unnumbered older entry", () => {
    pop({ usr: { preserved: true } }, 1);
    expect(window.history.state).toEqual({ idx: 1, usr: { preserved: true } });
    expect(window.history.go).toHaveBeenCalledWith(1);
  });

  it("restores the current entry after an unnumbered forward jump", () => {
    pop(null, 4);
    expect(window.history.state.idx).toBe(4);
    expect(window.history.go).toHaveBeenCalledWith(-2);
  });

  it("allows an unknown traversal without guessing a restoration distance", () => {
    vi.stubGlobal("navigation", undefined);
    pop({}, 1);
    expect(window.history.go).not.toHaveBeenCalled();
    expect(router.state.location.pathname).toBe("/older");
  });

  it.each([false, true])(
    "keeps a guessed index unsafe after router navigation (replace: %s)",
    async (replace) => {
      vi.stubGlobal("navigation", undefined);
      pop({}, 1);
      await router.navigate("/new", { replace });
      pop({ idx: 0 }, 0, "/first");
      expect(window.history.go).not.toHaveBeenCalled();
      expect(router.state.location.pathname).toBe("/first");
    },
  );

  it("resumes blocking between known entries after leaving guessed history", async () => {
    vi.stubGlobal("navigation", undefined);
    pop({}, 1);
    pop({ idx: 0 }, 0, "/first");
    await router.navigate("/new");
    pop({ idx: 0 }, 0, "/first");
    expect(window.history.go).toHaveBeenCalledExactlyOnceWith(1);
  });
});
