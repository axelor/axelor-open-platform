import { vi } from "vitest";

vi.mock("@/views/form/builder/utils", () => ({
  compactJson: (value: unknown) => JSON.stringify(value),
  isReferenceField: (schema: { serverType?: string }) =>
    schema?.serverType === "MANY_TO_ONE",
}));

import {
  getEditorDummies,
  isRecordEdited,
  setEditableValue,
  toEditable,
  toEditableReferences,
  updateRecord,
} from "./data-utils";
import { DataRecord } from "./data.types";

describe("updateRecord", () => {
  it("updates nested json fields without flattening the path", () => {
    const target = {
      attrs: JSON.stringify({
        details: {
          label: "Old",
          enabled: false,
        },
      }),
    };

    const result = updateRecord(
      target,
      {
        "attrs.details.label": "New",
      },
      undefined,
      {
        findJsonItem: (fieldName: string) =>
          fieldName === "attrs.details.label"
            ? ({ name: "details.label" } as any)
            : undefined,
      },
    );

    expect(result).toEqual({
      attrs: JSON.stringify({
        details: {
          label: "New",
          enabled: false,
        },
      }),
      _dirty: true,
    });
  });

  it("updates array values inside a json field from a dotted key", () => {
    const target = {
      attrs: JSON.stringify({
        code: "test",
        name: "Test",
        worldList: [{ id: 8, name: "Hi" }],
      }),
      id: 7,
      name: "Test",
      version: 2,
    };

    const worldList = [{ name: "w1", attrs: "..." }];
                                                                                                                                                 
    for (let i = 1; i <= 5; i++) {
        const worldName = target.name + " world " + i;
        worldList.push({ name: worldName, attrs: JSON.stringify({ name: worldName, message: "msg" + i }) });                                                              
    }
    
    const result = updateRecord(
      target,
      {
        "attrs.worldList": worldList,
      },
      undefined,
      {
        findJsonItem: (fieldName: string) =>
          fieldName === "attrs.worldList"
            ? ({ name: "worldList" } as any)
            : undefined,
      },
    );

    expect(result).toEqual({
      attrs: JSON.stringify({
        code: "test",
        name: "Test",
        worldList,
      }),
      id: 7,
      name: "Test",
      version: 2,
      _dirty: true,
    });
  });
});

describe("updateRecord on a reference field with an editor", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const findItem = (name: string) =>
    name === "customer" ? editorItem : undefined;
  const customer = { id: 1, $version: 3, firstName: "John" };

  it("gives the version when a dotted value changes the reference", () => {
    const result = updateRecord(
      { id: 5, customer },
      { "customer.firstName": "Jane" },
      undefined,
      { findItem },
    );
    expect(result.customer).toEqual({
      id: 1,
      $version: 3,
      version: 3,
      firstName: "Jane",
    });
  });

  it("keeps the reference when a dotted value doesn't change it", () => {
    const result = updateRecord(
      { id: 5, customer },
      { "customer.firstName": "John" },
      undefined,
      { findItem },
    );
    expect(result.customer).toBe(customer);
  });

  it("gives the version when a value with the same id changes it", () => {
    const result = updateRecord(
      { id: 5, customer },
      { customer: { id: 1, firstName: "Jane" } },
      undefined,
      { findItem },
    );
    expect(result.customer).toEqual({
      id: 1,
      $version: 3,
      version: 3,
      firstName: "Jane",
      _dirty: true,
    });
  });

  it("keeps the reference when a value with the same id doesn't change it", () => {
    const target = { id: 5, customer };
    const result = updateRecord(
      target,
      { customer: { id: 1, firstName: "John" } },
      undefined,
      { findItem },
    );
    expect(result).toBe(target);
  });

  it("doesn't update a reference without an editor", () => {
    const result = updateRecord(
      { id: 5, customer },
      { customer: { id: 1, firstName: "Jane" } },
      undefined,
      { findItem: () => ({ serverType: "MANY_TO_ONE" }) as any },
    );
    expect(result.customer).toBe(customer);
  });
});

describe("updateRecord on nested reference fields with editors", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const findItem = (name: string) =>
    ["customer", "customer.company"].includes(name) ? editorItem : undefined;
  const customer = {
    id: 1,
    $version: 3,
    firstName: "John",
    company: { id: 2, $version: 7, name: "Old" },
  };

  it("gives the versions of the enclosing references for a dotted value", () => {
    const result = updateRecord(
      { id: 5, customer },
      { "customer.company.name": "New" },
      undefined,
      { findItem },
    );
    expect(result.customer).toEqual({
      ...customer,
      version: 3,
      company: { id: 2, $version: 7, version: 7, name: "New" },
    });
  });

  it("gives the nested versions for a value with the same ids", () => {
    const result = updateRecord(
      { id: 5, customer },
      { customer: { id: 1, company: { id: 2, name: "New" } } },
      undefined,
      { findItem },
    );
    expect(result.customer.version).toBe(3);
    expect(result.customer.company).toMatchObject({
      id: 2,
      version: 7,
      name: "New",
    });
  });
});

describe("updateRecord with the whole parent record", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const customer = { id: 1, $version: 3, firstName: "John" };
  const target = { id: 5, version: 1, customer };

  it("applies a changed editor value", () => {
    const result = updateRecord(
      target,
      { id: 5, version: 1, customer: { id: 1, firstName: "Jane" } },
      undefined,
      { findItem: (name) => (name === "customer" ? editorItem : undefined) },
    );
    expect(result.customer).toMatchObject({
      id: 1,
      version: 3,
      firstName: "Jane",
    });
  });

  it("ignores a reference without an editor", () => {
    const result = updateRecord(
      target,
      { id: 5, version: 1, customer: { id: 1, firstName: "Jane" } },
      undefined,
      { findItem: () => ({ serverType: "MANY_TO_ONE" }) as any },
    );
    expect(result).toBe(target);
  });
});

describe("updateRecord on an editor's own record", () => {
  const record = { id: 1, $version: 3, firstName: "John" };

  it("applies changed values returned with the record id", () => {
    const result = updateRecord(record, { id: 1, firstName: "Jane" });
    expect(result).toMatchObject({ id: 1, firstName: "Jane", _dirty: true });
  });

  it("keeps the record when the values don't change it", () => {
    expect(updateRecord(record, { id: 1, firstName: "John" })).toBe(record);
  });
});

describe("updateRecord on collection rows with an editor", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const product = { id: 3, $version: 4, name: "Laptop" };
  const target = {
    id: 5,
    version: 1,
    items: [{ id: 7, version: 2, product }],
  };

  it("gives the version when a row changes its editor value", () => {
    const result = updateRecord(
      target,
      { items: [{ id: 7, version: 2, product: { id: 3, name: "Tablet" } }] },
      undefined,
      {
        findItem: (name) => (name === "items.product" ? editorItem : undefined),
      },
    );
    expect(result.items[0].product).toMatchObject({
      id: 3,
      version: 4,
      name: "Tablet",
    });
  });

  it("keeps the reference when the row doesn't change it", () => {
    const result = updateRecord(
      target,
      { items: [{ id: 7, version: 2, product: { id: 3, name: "Laptop" } }] },
      undefined,
      {
        findItem: (name) => (name === "items.product" ? editorItem : undefined),
      },
    );
    expect(result.items[0].product).toBe(product);
  });
});

describe("isRecordEdited", () => {
  const fields = { firstName: {}, attrs: { json: true } } as any;
  const record = { id: 1, $version: 3, firstName: "John", attrs: '{"a":1}' };

  it("is true when a field is changed", () => {
    expect(
      isRecordEdited({ ...record, firstName: "Jane" }, record, fields),
    ).toBe(true);
    expect(
      isRecordEdited({ ...record, attrs: '{"a":2}' }, record, fields),
    ).toBe(true);
  });

  it("is true for a field the editor doesn't show", () => {
    expect(
      isRecordEdited({ ...record, lastName: "Smith" }, record, fields),
    ).toBe(true);
  });

  it("is false for the same values, versions, dummies and internal state", () => {
    expect(isRecordEdited({ ...record }, record, fields)).toBe(false);
    expect(isRecordEdited({ ...record, version: 3 }, record, fields)).toBe(
      false,
    );
    expect(isRecordEdited({ ...record, lastName: null }, record, fields)).toBe(
      false,
    );
    expect(
      isRecordEdited({ ...record, attrs: '{ "a": 1 }' }, record, fields),
    ).toBe(false);
    expect(
      isRecordEdited(
        { ...record, $dummy: "x", _dirty: true, selected: true },
        record,
        fields,
      ),
    ).toBe(false);
    expect(
      isRecordEdited({ ...record, note: "x" }, record, fields, ["note"]),
    ).toBe(false);
  });
});

describe("toEditableReferences", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const findItem = (name: string) =>
    ["customer", "customer.company"].includes(name) ? editorItem : undefined;

  it("gives their version to the editor references holding a path", () => {
    const record = {
      customer: {
        id: 1,
        $version: 3,
        company: { id: 2, $version: 7, name: "New" },
      },
    };
    toEditableReferences(record, "customer.company.name", findItem);
    expect(record.customer).toEqual({
      id: 1,
      $version: 3,
      version: 3,
      company: { id: 2, $version: 7, version: 7, name: "New" },
    });
  });

  it("leaves references without an editor and new records", () => {
    const record = {
      customer: { id: -1, $version: 0, name: "New" },
      order: { id: 4, $version: 1, name: "SO" },
    };
    toEditableReferences(record, "customer.name", findItem);
    toEditableReferences(record, "order.name", findItem);
    expect(record).toEqual({
      customer: { id: -1, $version: 0, name: "New" },
      order: { id: 4, $version: 1, name: "SO" },
    });
  });
});

describe("setEditableValue", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const findItem = (name: string) =>
    name === "lines.product" ? editorItem : undefined;

  it("gives the version to the editor reference of a row", () => {
    const row = {
      id: 7,
      version: 2,
      product: { id: 3, $version: 4, name: "A" },
    };
    setEditableValue(row, "product.name", "B", (name) =>
      findItem(`lines.${name}`),
    );
    expect(row.product).toMatchObject({ id: 3, version: 4, name: "B" });
  });

  it("keeps the reference when the value doesn't change", () => {
    const row = {
      id: 7,
      version: 2,
      product: { id: 3, $version: 4, name: "A" },
    };
    setEditableValue(row, "product.name", "A", (name) =>
      findItem(`lines.${name}`),
    );
    expect(row.product).toEqual({ id: 3, $version: 4, name: "A" });
  });
});

describe("setEditableValue on an editor reference itself", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const findItem = (name: string) =>
    name === "customer" ? editorItem : undefined;
  const customer = { id: 1, $version: 3, firstName: "John", lastName: "Doe" };

  it("gives the version to the same record with changed values", () => {
    const record = { id: 5, version: 1, customer };
    setEditableValue(
      record,
      "customer",
      { id: 1, $version: 3, firstName: "Jane" },
      findItem,
    );
    expect(record.customer).toMatchObject({
      id: 1,
      version: 3,
      firstName: "Jane",
    });
  });

  it.each([0, 3])("preserves pending edits with version %s", (version) => {
    const record = {
      id: 5,
      version: 1,
      customer: { id: 1, $version: version, firstName: "John" },
    };
    const value = { id: 1, $version: version, firstName: "Jane" };

    setEditableValue(record, "customer", value, findItem);
    expect(record.customer).toEqual({ ...value, version });

    setEditableValue(record, "customer", { ...value }, findItem);
    expect(record.customer).toEqual({ ...value, version });
    expect(value).not.toHaveProperty("version");
  });

  it("keeps the reference for the same values", () => {
    const record = { id: 5, version: 1, customer };
    setEditableValue(
      record,
      "customer",
      { id: 1, $version: 3, firstName: "John" },
      findItem,
    );
    expect(record.customer).toEqual({ id: 1, $version: 3, firstName: "John" });
  });

  it("keeps another record selected as a reference", () => {
    const record = { id: 5, version: 1, customer };
    setEditableValue(
      record,
      "customer",
      { id: 2, $version: 7, firstName: "Jane" },
      findItem,
    );
    expect(record.customer).toEqual({ id: 2, $version: 7, firstName: "Jane" });
  });

  it("keeps the reference without an editor", () => {
    const record = { id: 5, version: 1, customer };
    setEditableValue(
      record,
      "customer",
      { id: 1, firstName: "Jane" },
      () => undefined,
    );
    expect(record.customer).toEqual({ id: 1, firstName: "Jane" });
  });
});

describe("setEditableValue with the editor's fields", () => {
  const editorItem = {
    serverType: "MANY_TO_ONE",
    editor: {
      fields: { firstName: {}, attrs: { json: true } },
      items: [{ name: "firstName" }, { name: "note" }],
    },
  } as any;
  const findItem = (name: string) =>
    name === "customer" ? editorItem : undefined;
  const customer = { id: 1, $version: 3, firstName: "John", attrs: '{"a":1}' };

  it("keeps the reference when only a dummy field changes", () => {
    const record: DataRecord = { id: 5, version: 1, customer };
    setEditableValue(record, "customer", { ...customer, note: "x" }, findItem);
    expect(record.customer.version).toBeUndefined();
  });

  it("keeps the reference when the json is only reformatted", () => {
    const record: DataRecord = { id: 5, version: 1, customer };
    setEditableValue(
      record,
      "customer",
      { ...customer, attrs: '{ "a": 1 }' },
      findItem,
    );
    expect(record.customer.version).toBeUndefined();
  });

  it("gives the version when a field changes along with them", () => {
    const record: DataRecord = { id: 5, version: 1, customer };
    setEditableValue(
      record,
      "customer",
      { ...customer, note: "x", firstName: "Jane" },
      findItem,
    );
    expect(record.customer.version).toBe(3);
  });
});

describe("setEditableValue on nested editor references", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const findItem = (name: string) =>
    ["customer", "customer.company"].includes(name) ? editorItem : undefined;
  const company = { id: 2, $version: 5, name: "Axelor" };
  const customer = { id: 1, $version: 3, firstName: "John", company };

  it("gives the versions when a nested editor value changes", () => {
    const record: DataRecord = { id: 5, version: 1, customer };
    setEditableValue(
      record,
      "customer",
      { ...customer, company: { ...company, name: "Axelor SAS" } },
      findItem,
    );
    expect(record.customer).toMatchObject({ id: 1, version: 3 });
    expect(record.customer.company).toMatchObject({
      id: 2,
      version: 5,
      name: "Axelor SAS",
    });
  });

  it("keeps the nested reference when only the outer record changes", () => {
    const record: DataRecord = { id: 5, version: 1, customer };
    setEditableValue(
      record,
      "customer",
      { ...customer, firstName: "Jane" },
      findItem,
    );
    expect(record.customer.version).toBe(3);
    expect(record.customer.company).toBe(company);
  });

  it("keeps the references when nothing changes", () => {
    const record: DataRecord = { id: 5, version: 1, customer };
    setEditableValue(
      record,
      "customer",
      { ...customer, company: { ...company } },
      findItem,
    );
    expect(record.customer.version).toBeUndefined();
    expect(record.customer.company.version).toBeUndefined();
  });
});

describe("updateRecord with a dotted key replacing an editor reference", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const findItem = (name: string) =>
    ["customer", "customer.company"].includes(name) ? editorItem : undefined;
  const company = { id: 2, $version: 7, name: "Old" };
  const target = {
    id: 5,
    version: 1,
    customer: { id: 1, $version: 3, company },
  };

  it("gives the versions to the replaced reference and its parent", () => {
    const result = updateRecord(
      target,
      { "customer.company": { id: 2, $version: 7, name: "New" } },
      undefined,
      { findItem },
    );
    expect(result.customer).toMatchObject({ id: 1, version: 3 });
    expect(result.customer.company).toMatchObject({
      id: 2,
      version: 7,
      name: "New",
    });
  });
});

describe("setEditableValue replacing a collection", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const findItem = (name: string) =>
    name === "items.customer" ? editorItem : undefined;
  const customer = { id: 1, $version: 3, name: "John" };
  const items = [{ id: 7, version: 2, customer }];

  it("gives the version to a changed editor value of a same row", () => {
    const record: DataRecord = { id: 5, version: 1, items };
    setEditableValue(
      record,
      "items",
      [{ id: 7, version: 2, customer: { ...customer, name: "Jane" } }],
      findItem,
    );
    expect(record.items[0].customer).toMatchObject({
      id: 1,
      version: 3,
      name: "Jane",
    });
  });

  it("keeps the references of unchanged and new rows", () => {
    const record: DataRecord = { id: 5, version: 1, items };
    const value = [
      { id: 7, version: 2, customer: { ...customer } },
      { id: 8, customer: { id: 1, $version: 3, name: "Jane" } },
    ];
    setEditableValue(record, "items", value, findItem);
    expect(record.items).toBe(value);
  });
});

describe("dummy fields of an editor reference", () => {
  const editorItem = {
    serverType: "MANY_TO_ONE",
    editor: {
      fields: { name: {} },
      items: [{ name: "name" }, { name: "note" }],
    },
  } as any;
  const findItem = (name: string) =>
    name === "customer" ? editorItem : undefined;

  it("keeps the reference for a dotted dummy value", () => {
    const record: DataRecord = { customer: { id: 1, $version: 3, name: "A" } };
    setEditableValue(record, "customer.note", "x", findItem);
    expect(record.customer).toEqual({
      id: 1,
      $version: 3,
      name: "A",
      note: "x",
    });
  });

  it("gives the version for a dotted saved value", () => {
    const record: DataRecord = { customer: { id: 1, $version: 3, name: "A" } };
    setEditableValue(record, "customer.name", "B", findItem);
    expect(record.customer.version).toBe(3);
  });

  it("keeps the reference for a dummy value with the same id", () => {
    const record = { id: 5, version: 1, customer: { id: 1, $version: 3 } };
    const result = updateRecord(
      record,
      { customer: { id: 1, note: "x" } },
      undefined,
      { findItem },
    );
    expect(result.customer).toEqual({
      id: 1,
      $version: 3,
      note: "x",
      _dirty: true,
    });
  });

  it("gives the version for a saved value with the same id", () => {
    const record = { id: 5, version: 1, customer: { id: 1, $version: 3 } };
    const result = updateRecord(
      record,
      { customer: { id: 1, name: "B" } },
      undefined,
      { findItem },
    );
    expect(result.customer.version).toBe(3);
  });
});

describe("replacing a nested editor reference", () => {
  const company = { id: 2, $version: 7, name: "A" };
  const customerEditor = {
    serverType: "MANY_TO_ONE",
    editor: { fields: { company: {} }, items: [{ name: "company" }] },
  } as any;
  const companyEditor = {
    serverType: "MANY_TO_ONE",
    editor: {
      fields: { name: {} },
      items: [{ name: "name" }, { name: "note" }],
    },
  } as any;
  const findItem = (name: string) =>
    name === "customer"
      ? customerEditor
      : name === "customer.company"
        ? companyEditor
        : undefined;

  it.each([
    ["only a dummy changes", { ...company, note: "x" }, undefined, undefined],
    ["a saved field changes", { ...company, name: "B" }, 3, 7],
    ["another company is selected", { id: 4, $version: 1 }, 3, undefined],
  ])(
    "preserves save semantics when %s",
    (_, value, customerVersion, companyVersion) => {
      const record: DataRecord = {
        customer: { id: 1, $version: 3, company },
      };
      setEditableValue(record, "customer.company", value, findItem);
      expect(record.customer.company).toMatchObject(value);
      expect(record.customer.version).toBe(customerVersion);
      expect(record.customer.company.version).toBe(companyVersion);
    },
  );
});

describe("setEditableValue with rows merged by an action", () => {
  const editorItem = { serverType: "MANY_TO_ONE", editor: {} } as any;
  const findItem = (name: string) =>
    name === "rows.customer" ? editorItem : undefined;

  it("gives the version to a changed editor value of an existing row", () => {
    const rows = [
      { id: 5, version: 1, customer: { id: 1, $version: 3, name: "A" } },
    ];
    const record: DataRecord = { rows };
    const merged = rows.map((x) => ({
      ...x,
      customer: { id: 1, $version: 3, name: "B" },
    }));
    setEditableValue(
      record,
      "rows",
      [...merged, { id: 6, customer: { id: 2, $version: 1 } }],
      findItem,
    );
    expect(record.rows[0].customer).toMatchObject({ version: 3, name: "B" });
    expect(record.rows[1].customer.version).toBeUndefined();
  });
});

describe("getEditorDummies", () => {
  it("gives the items that aren't fields, also in panels", () => {
    const items = [
      { name: "firstName" },
      { type: "panel", items: [{ name: "note" }, { name: "lastName" }] },
      { type: "panel-related", name: "emails", items: [{ name: "x" }] },
    ] as any;
    expect(
      getEditorDummies(items, {
        firstName: {},
        lastName: {},
        emails: {},
      } as any),
    ).toEqual(["note"]);
  });
});

describe("toEditable", () => {
  it("copies $version to version", () => {
    expect(toEditable({ id: 1, $version: 2 })).toEqual({
      id: 1,
      $version: 2,
      version: 2,
    });
  });

  it("keeps values with a version, new records and missing values", () => {
    const withVersion = { id: 1, $version: 2, version: 3 };
    const unsaved = { id: -1, $version: 0 };
    expect(toEditable(withVersion)).toBe(withVersion);
    expect(toEditable(unsaved)).toBe(unsaved);
    expect(toEditable(null)).toBe(null);
  });
});
