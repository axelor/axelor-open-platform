import { render } from "@testing-library/react";
import { vi } from "vitest";

import { processLegacyTemplate } from "./template-legacy";

// the real one loads @axelor/ui
vi.mock("@/styles/legacy", () => ({
  legacyClassNames: (...names: unknown[]) =>
    names
      .flat()
      .filter((x) => typeof x === "string" && x)
      .join(" "),
}));

describe("legacy templates", () => {
  const XSS = `<img src="x" onerror="globalThis.__legacyCanary = 1"><b>bold</b>`;

  const renderTemplate = (template: string, context: object) => {
    const Template = processLegacyTemplate(template);
    return render(
      <Template context={{ $component: () => undefined, ...context }} />,
    ).container;
  };

  // `ng-bind-html` usually shows record data, which must not run code
  it("should sanitize ng-bind-html", () => {
    const container = renderTemplate(
      `<div class="html" ng-bind-html="notes"></div>`,
      { notes: XSS },
    );
    const html = container.querySelector(".html");
    expect(html?.innerHTML).toContain("<b>bold</b>");
    expect(container.querySelector("[onerror]")).toBeNull();
  });

  // Legacy template elements are checked like the JSX ones
  it.each([
    [`<script src="https://example.com/x.js"></script>`, {}],
    [`<base href="https://example.com/">`, {}],
    [`<iframe srcdoc="<b>x</b>"></iframe>`, {}],
    [`<a href="{{url}}">x</a>`, { url: "javascript:alert(1)" }],
    [`<a ng-href="{{url}}">x</a>`, { url: " javascript:alert(1)" }],
  ])("should not render %s", (template, context) => {
    const container = renderTemplate(`<div class="root">${template}</div>`, {
      ...context,
      any: 1,
    });
    expect(container.querySelector("script, base, iframe, a")).toBeNull();
  });

  it("should render safe elements and attributes", () => {
    const container = renderTemplate(
      `<div><a class="link" href="{{url}}">x</a><img class="img" ng-src="{{src}}"></div>`,
      { url: "#/ds/action", src: "img/logo.png" },
    );
    expect(container.querySelector(".link")?.getAttribute("href")).toBe(
      "#/ds/action",
    );
    expect(container.querySelector(".img")?.getAttribute("src")).toBe(
      "img/logo.png",
    );
  });

  it("should render an empty ng-bind-html", () => {
    const container = renderTemplate(
      `<div class="html" ng-bind-html="notes"></div>`,
      { other: 1 },
    );
    expect(container.querySelector(".html")?.innerHTML).toBe("");
  });
  // Hyphenated tags stay allowed in legacy templates (JSX templates refuse
  // them): they name the components of custom views...
  it("should render the components named by hyphenated tags", () => {
    const ReportTable = (props: { columns?: string }) => (
      <table className="report" data-columns={props.columns} />
    );
    const container = renderTemplate(
      `<report-table data='data' columns='name,total'></report-table>`,
      {
        $component: (name: string) =>
          name === "report-table" ? ReportTable : undefined,
      },
    );
    expect(
      container.querySelector("table.report")?.getAttribute("data-columns"),
    ).toBe("name,total");
    expect(container.querySelector("report-table")).toBeNull();
  });

  // ... and as custom elements, their attribute names are all lower case, so
  // they can't name an inline event handler (`ONCLICK`) or a DOM property
  // (`outerHTML`), which React would set unchecked
  it("should not set handlers or properties on custom elements", () => {
    const container = renderTemplate(
      `<div><x-y class="custom" ONCLICK="globalThis.__legacyCanary = 1" outerHTML='${XSS}' title="t">x</x-y></div>`,
      {},
    );
    const custom = container.querySelector("x-y.custom");
    expect(custom).not.toBeNull();
    expect(custom?.getAttribute("title")).toBe("t");
    expect(custom?.getAttribute("onclick")).toBeNull();
    expect(container.querySelector("[onerror]")).toBeNull();
    (custom as HTMLElement).click();
    expect((globalThis as any).__legacyCanary).toBeUndefined();
  });

  // paths of `ng-bind` and `ng-repeat` come from the template
  it("should not resolve paths through constructor", () => {
    const container = renderTemplate(
      `<div><span class="bind" ng-bind="record.constructor.constructor"></span><ul><li class="item" ng-repeat="(k, v) in record.constructor">{{k}}</li></ul></div>`,
      { record: { name: "x" } },
    );
    expect(container.querySelector(".bind")?.textContent).toBe("");
    expect(container.querySelector(".item")).toBeNull();
  });

  it("should resolve record paths", () => {
    const container = renderTemplate(
      `<div><span class="bind" ng-bind="record.partner.name"></span><ul><li class="item" ng-repeat="item in record.items">{{item.name}}</li></ul></div>`,
      {
        record: {
          partner: { name: "P" },
          items: [{ name: "a" }, { name: "b" }],
        },
      },
    );
    expect(container.querySelector(".bind")?.textContent).toBe("P");
    expect(container.querySelectorAll(".item")).toHaveLength(2);
  });
});
