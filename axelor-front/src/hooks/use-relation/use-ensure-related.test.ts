import { beforeEach, describe, expect, it, vi } from "vitest";

import { DataSource } from "@/services/client/data";
import { Schema } from "@/services/client/meta.types";

import { fetchRelated } from "./use-ensure-related";

const read = vi.spyOn(DataSource.prototype, "read");

const customer: Schema = {
  name: "customer",
  target: "com.axelor.contact.db.Contact",
  targetName: "fullName",
};

describe("fetchRelated", () => {
  beforeEach(() => {
    read.mockReset();
    read.mockResolvedValue({ id: 2, version: 3, dateOfBirth: "1990-01-01" });
  });

  it("keeps an editor reference read for display a reference", async () => {
    const value = { id: 2, $version: 3, fullName: "John" };
    const result = await fetchRelated({
      value,
      field: { ...customer, editor: { items: [] } } as Schema,
      related: ["dateOfBirth"],
    });
    expect(result).toEqual({
      id: 2,
      $version: 3,
      fullName: "John",
      dateOfBirth: "1990-01-01",
    });
    expect(result).not.toHaveProperty("version");
  });

  it("keeps the version of an edited editor reference", async () => {
    const value = { id: 2, version: 3, $version: 3, fullName: "Jane" };
    const result = await fetchRelated({
      value,
      field: { ...customer, editor: { items: [] } } as Schema,
      related: ["dateOfBirth"],
    });
    expect(result).toMatchObject({ id: 2, version: 3, fullName: "Jane" });
  });

  it("takes $version from the read when the value has none", async () => {
    const result = await fetchRelated({
      value: { id: 2, fullName: "John" },
      field: customer,
      related: ["dateOfBirth"],
    });
    expect(result).toMatchObject({ id: 2, $version: 3 });
    expect(result.version).toBeUndefined();
  });
});
