import { NavigationType } from "react-router";
import { describe, expect, it } from "vitest";

import { getHistoryBlock } from "./history-guard";

describe("history guard decisions", () => {
  function decide(
    options: Partial<Parameters<typeof getHistoryBlock>[0]> = {},
  ) {
    return getHistoryBlock({
      historyAction: NavigationType.Pop,
      unknownEntry: false,
      modal: false,
      ...options,
    });
  }

  it("blocks Back/Forward while a modal is open", () => {
    expect(decide({ modal: true })).toEqual({ reason: "modal" });
  });

  it.each([NavigationType.Push, NavigationType.Replace])(
    "allows %s even with a modal",
    (historyAction) => {
      expect(decide({ historyAction, modal: true })).toBeNull();
    },
  );

  it("allows unknown history positions even with a modal", () => {
    expect(decide({ unknownEntry: true, modal: true })).toBeNull();
  });

  it("allows Back/Forward without a modal", () => {
    expect(decide()).toBeNull();
  });
});
