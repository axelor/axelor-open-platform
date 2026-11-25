/* eslint-disable @typescript-eslint/no-explicit-any */
// @ts-expect-error no type declarations
import * as Babel from "@babel/standalone";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import vm from "node:vm";
import { Component, memo } from "react";
import { vi } from "vitest";

import * as parser from "./parser";
import { readOnly, sandbox } from "./sandbox";

/**
 * Tests of the template/expression sandbox.
 *
 * The parser compiles user templates with Babel and runs them with
 * `new Function`. Its security rests on the `ScopeTransformer` rewriting the
 * code, so these tests are meant to catch regressions when Babel or the
 * transformer change:
 *
 * - security tests assert the sandbox's own "not allowed" error, not just any
 *   error, so a syntax error can't make them pass by accident;
 * - code execution attempts also check that a global canary stays untouched;
 * - HTML injection attempts check the rendered DOM;
 * - every security case runs through both `parse` and `parseSafe`.
 */

const context = {
  css: "some-class",
  ctor: "constructor",
  items: [
    {
      id: 1,
      title: "Hello",
    },
    {
      id: 2,
      title: "World",
    },
  ],
  props: {
    style: {
      width: 100,
      color: "red",
    },
  },
};

type Compile = (text: string) => (ctx: any) => any;

const COMPILERS: [string, Compile][] = [
  ["parse", (text) => parser.parse(text)],
  ["parseSafe", (text) => parser.parseSafe(text)],
];

const NOT_ALLOWED = /not allowed/;

// Set by code that escaped the sandbox.
const CANARY = "__sandboxCanary__";
const SET_CANARY = `'globalThis.${CANARY} = 1'`;
const XSS = `<img src="x" onerror="globalThis.${CANARY} = 1">`;

const canary = () => (globalThis as any)[CANARY];

/**
 * `value` must be `undefined`. Not `toBeUndefined()`: when a global like
 * `window` leaks, printing it in the failure message never ends.
 */
function expectUndefined(value: unknown) {
  expect(
    value === undefined
      ? undefined
      : `${typeof value} ${Object.prototype.toString.call(value)}`,
  ).toBeUndefined();
}

beforeEach(() => {
  delete (globalThis as any)[CANARY];
});

/** Compiling or running `expr` must fail with a sandbox error. */
function expectBlocked(compile: Compile, expr: string, ctx: any = {}) {
  expect(() => compile(expr)(ctx)).toThrow(NOT_ALLOWED);
  expect(canary()).toBeUndefined();
}

/** Render `node` and check no injected HTML made it to the DOM. */
function expectNoInjectedHtml(node: any) {
  const { container } = render(<div>{node}</div>);
  expect(container.querySelector("[onerror]")).toBeNull();
  expect(container.querySelector("script")).toBeNull();
  expect(container.innerHTML).not.toContain("onerror");
  return container;
}

// What templates and expressions may do, taken from the views documentation
// (kanban, cards and custom templates, viewers, showIf, hilites). These must
// keep working after a Babel or sandbox change.
describe("supported syntax", () => {
  it("should parse react template", async () => {
    const template = `
    <ul className={css} style={{width: 100}}>
      {items.map(x => <li key={x.id}>{x.title}</li>)}
    </ul>
    `;
    const res = parser.parse(template);

    expect(res).toBeInstanceOf(Function);
    expect(res.source).toEqual(template);
    expect(res.code).toBeTruthy();

    render(<div data-testid="template-test">{res(context)}</div>);

    const elem = await waitFor(() => screen.getByTestId("template-test"));

    expect(elem).toBeInTheDocument();
    expect(elem.querySelectorAll("ul.some-class")).toHaveLength(1);
    expect(elem.querySelectorAll("ul.some-class > li")).toHaveLength(2);
  });

  it("should parse js expression", () => {
    const expression = `
    const names = items.map(x => x.title);
    const first = names[0];
    const last = (function (data, n) { return data[n]; })(names, 1);
    first;
    ;
    `;
    const res = parser.parse(expression);
    expect(res).toBeInstanceOf(Function);
    expect(res.source).toEqual(expression);
    expect(res.code).toBeTruthy();

    const value = res(context);
    expect(value).toBeTruthy();
    expect(value).toEqual(context.items[0].title);
  });

  it("should parse empty js expression", () => {
    const expression = ``;
    const res = parser.parse(expression);
    expect(res.code).toBeTruthy();
    const value = res(context);
    expect(value).toBeUndefined();
  });

  // Expressions used in `showIf`, `readonlyIf`, hilites, etc.
  describe.each(COMPILERS)("expressions (%s)", (_name, compile) => {
    const ctx = {
      color: "black",
      progress: 50,
      name: "Hello World",
      email: "john@gmeil.com",
      amount: "12.50",
      tags: ["a", "b"],
      address: { city: "Paris", country: { name: "France" } },
      $contains: (iter: any, item: any) => iter?.includes?.(item) ?? false,
      $number: (v: any) => +v,
    };

    it.each([
      ["color == 'black'", true],
      ["progress >= 50 && progress < 100", true],
      ["progress == 0 ? 'none' : 'some'", "some"],
      ["!color", false],
      ["name.toUpperCase()", "HELLO WORLD"],
      ["name.split(' ').length", 2],
      ["tags.includes('b')", true],
      ["tags.map(t => t + '!').join(',')", "a!,b!"],
      ["tags.filter(t => t !== 'a')", ["b"]],
      ["tags.reduce((s, t) => s + t, '')", "ab"],
      ["`${address.city}, ${address.country.name}`", "Paris, France"],
      ["missing ?? 'default'", "default"],
      ["$contains(email, 'gmeil.com')", true],
      ["$number(amount) * 2", 25],
      ["parseFloat(amount)", 12.5],
      ["const { city } = address; city", "Paris"],
      ["const [first, ...rest] = tags; rest", ["b"]],
      ["({ ...address, zip: 75000 }).zip", 75000],
      ["[...tags, 'c'].length", 3],
      ["/^h/i.test(name)", true],
      ["typeof color", "string"],
      ["Object.keys(address)", ["city", "country"]],
      ["Array.isArray(tags)", true],
      ["Math.max(1, progress)", 50],
      ["JSON.stringify({ a: 1 })", '{"a":1}'],
    ])("%s", (expr, expected) => {
      expect(compile(expr)(ctx)).toEqual(expected);
    });
  });

  it("should support optional chaining (elvis operator)", () => {
    expect(parser.parse("props.style.width")(context)).toEqual(100);
    expect(() => parser.parse("props.data.id")(context)).toThrow();
    expect(parser.parse("props?.data?.id")(context)).toBeUndefined();
  });

  it("should support optional chaining with computed properties", () => {
    expect(
      parser.parse(`props?.["data"]`)({ props: undefined }),
    ).toBeUndefined();
    expect(
      parser.parse(`const key = "data"; props?.[key]`)({ props: undefined }),
    ).toBeUndefined();
    expect(
      parser.parse(`const key = "data"; props?.[key]?.id`)({
        props: undefined,
      }),
    ).toBeUndefined();
  });

  it("should support optional calls with spread arguments", () => {
    const ctx = { fn: (...args: number[]) => args.length, none: undefined };
    expect(parser.parse(`fn?.(...[1, 2], 3)`)(ctx)).toBe(3);
    expect(parser.parse(`none?.(...[1, 2], 3)`)(ctx)).toBeUndefined();
  });

  it("should allow safe global methods", () => {
    const ctx = {
      obj: { a: 1, b: 2, c: 3 },
      pairs: [
        ["x", 10],
        ["y", 20],
      ],
      arr: [1, 2, 3],
      val: "3.14",
      jsonStr: '{"k":"v"}',
    };
    // Object
    expect(parser.parse("Object.entries(obj)")(ctx)).toEqual([
      ["a", 1],
      ["b", 2],
      ["c", 3],
    ]);
    expect(parser.parse("Object.keys(obj)")(ctx)).toEqual(["a", "b", "c"]);
    expect(parser.parse("Object.values(obj)")(ctx)).toEqual([1, 2, 3]);
    expect(parser.parse("Object.fromEntries(pairs)")(ctx)).toEqual({
      x: 10,
      y: 20,
    });
    // Array
    expect(parser.parse("Array.isArray(arr)")(ctx)).toBe(true);
    expect(parser.parse("Array.isArray(obj)")(ctx)).toBe(false);
    expect(parser.parse("Array.from(arr)")(ctx)).toEqual([1, 2, 3]);
    // JSON
    expect(parser.parse("JSON.parse(jsonStr)")(ctx)).toEqual({ k: "v" });
    expect(parser.parse("JSON.stringify(obj)")(ctx)).toBe(
      '{"a":1,"b":2,"c":3}',
    );
    // Math
    expect(parser.parse("Math.abs(-5)")(ctx)).toBe(5);
    expect(parser.parse("Math.max(1, 2, 3)")(ctx)).toBe(3);
    expect(parser.parse("Math.PI")(ctx)).toBe(Math.PI);
    // Number
    expect(parser.parse("Number.isNaN(0)")(ctx)).toBe(false);
    expect(parser.parse("Number.isFinite(1)")(ctx)).toBe(true);
  });

  it("should allow safe global functions", () => {
    const ctx = { val: "3.14", n: 42 };
    expect(parser.parse("parseFloat(val)")(ctx)).toBe(3.14);
    expect(parser.parse("parseInt(val)")(ctx)).toBe(3);
    expect(parser.parse("isNaN(val)")(ctx)).toBe(false);
    expect(parser.parse("isFinite(n)")(ctx)).toBe(true);
    expect(parser.parse('Number("123")')(ctx)).toBe(123);
    expect(parser.parse("String(n)")(ctx)).toBe("42");
    expect(parser.parse("Boolean(n)")(ctx)).toBe(true);
    expect(parser.parse("Boolean(0)")(ctx)).toBe(false);
  });

  // Restores the tests removed by 26e545ac1e (class members are supported
  // since bcca9a932f, without `this`).
  it("should handle expressions with class declarations", () => {
    const expr = `
    class Counter {
      count = 1;
      static label = "counter";
      #secret = 2;
      add(n) { return n + 1; }
      static double(n) { return n * 2; }
      peek(o) { return #secret in o; }
    }
    const c = new Counter();
    [c.count, Counter.label, c.add(1), Counter.double(2), c.peek(c)];
    `;
    expect(parser.parse(expr)({})).toEqual([1, "counter", 2, 4, true]);
  });

  it("should evaluate code in strict mode", () => {
    const ctx = { frozen: Object.freeze({ a: 1 }) };
    // Assigning to a frozen object only throws in strict mode
    expect(() => parser.parse("frozen.a = 2")(ctx)).toThrow(TypeError);
    expect(ctx.frozen.a).toBe(1);
  });

  it("should compile named function expressions with a parameter shadowing the name", () => {
    expect(
      parser.parse(`(function f({f}) { return f })({f: 1})`)(context),
    ).toBe(1);
  });

  it.each(COMPILERS)(
    "should support object methods, getters and labels (%s)",
    (_name, compile) => {
      const ctx = { x: 9, k: "a" };
      expect(compile(`({ location() { return x } }).location()`)(ctx)).toBe(9);
      expect(compile(`({ get v() { return x } }).v`)(ctx)).toBe(9);
      expect(compile(`({ [k]() { return 2 } }).a()`)(ctx)).toBe(2);
      expect(
        compile(
          `(() => { outer: for (;;) { for (;;) { break outer; } } return x })()`,
        )(ctx),
      ).toBe(9);
    },
  );

  it.each(COMPILERS)(
    "should resolve class fields from the context (%s)",
    (_name, compile) => {
      const ctx = { x: 7, k: "a" };
      expect(compile(`(class { static v = x }).v`)(ctx)).toBe(7);
      expect(compile(`new (class { v = x })().v`)(ctx)).toBe(7);
      expect(compile(`new (class { [k] = 3 })().a`)(ctx)).toBe(3);
      expect(compile(`new (class { location = 1 })().location`)(ctx)).toBe(1);
    },
  );

  // Parameters see the other parameters and the outer scopes, not the body
  it.each(COMPILERS)(
    "should resolve names in parameters like JS (%s)",
    (_name, compile) => {
      expect(compile(`((a, b = a) => b)(2)`)({})).toBe(2);
      expect(compile(`(function f(a = f) { return typeof a })()`)({})).toBe(
        "function",
      );
      expect(compile(`((a = x) => { var x = 5; return a })()`)({ x: 3 })).toBe(
        3,
      );
      expect(
        compile(
          `(() => { let x = 4; return ((a = x) => { var x; return a })() })()`,
        )({}),
      ).toBe(4);
      expect(
        compile(
          `(() => { try { throw { a: 1 } } catch ({ a, b = a }) { return b } })()`,
        )({}),
      ).toBe(1);
      expect(
        compile(
          `(() => { try { throw {} } catch ({ a = x }) { return a } })()`,
        )({ x: 6 }),
      ).toBe(6);
    },
  );

  // The sandbox injects helper functions (`_checkFunction`, `_checkProperty`,
  // ...). User variables with the same names must not replace them.
  it("should not let user code shadow the sandbox helpers", () => {
    // Babel gives the injected helpers unique names
    const expr = `
    const _checkFunction = (o, k) => o[k];
    const _checkProperty = (k) => k;
    React.createElement('div');
    `;
    expectBlocked(parser.parse, expr);
  });

  // JSX features used by documented templates: they must render as expected.
  describe("jsx", () => {
    const Box = (props: any) => {
      const { as: Tag = "div", children, ...rest } = props;
      return <Tag {...rest}>{children}</Tag>;
    };

    it("should render documented template patterns", () => {
      const ctx = {
        Box,
        name: "Task",
        email: "john@example.com",
        notes: null,
        startDate: "2026-01-01",
        address: { city: "Paris", state: "" },
        $image: (field: string, image: string) => `ws/image/${field}/${image}`,
      };
      const fn = parser.parseSafe(`
      <>
        <Box as="strong" data-testid="name">{name}</Box>
        {notes && <Box data-testid="notes">{notes}</Box>}
        <Box style={{ fontSize: "0.85rem", color: "grey" }} data-testid="styled">
          {address.city}{address.state && <span>, {address.state}</span>}
        </Box>
        <a data-testid="mail" href={\`mailto:\${email}\`}>{email}</a>
        <img data-testid="img" src={$image('user', 'image')} />
      </>`);
      render(<div>{fn(ctx)}</div>);
      expect(screen.getByTestId("name").tagName).toBe("STRONG");
      expect(screen.getByTestId("name")).toHaveTextContent("Task");
      expect(screen.queryByTestId("notes")).toBeNull();
      expect(screen.getByTestId("styled")).toHaveTextContent("Paris");
      expect(screen.getByTestId("styled")).toHaveStyle({
        color: "rgb(128, 128, 128)",
      });
      expect(screen.getByTestId("mail")).toHaveAttribute(
        "href",
        "mailto:john@example.com",
      );
      expect(screen.getByTestId("img")).toHaveAttribute(
        "src",
        "ws/image/user/image",
      );
    });

    it("should allow safe URLs", () => {
      const ctx = { id: 1 };
      const cases = [
        `<a href="#/ds/action">x</a>`,
        `<a href="https://axelor.com">x</a>`,
        `<a href="mailto:a@b.c">x</a>`,
        `<a href={"ws/rest/" + id}>x</a>`,
        `<img src="data:image/gif;base64,R0lGODlhAQABAAAAACw=" />`,
        `<form action="/login" />`,
      ];
      for (const [, compile] of COMPILERS) {
        for (const expr of cases) {
          expect(() => compile(expr)(ctx)).not.toThrow();
        }
      }
    });

    it("should handle jsx member expressions", async () => {
      const ctx = {
        ui: {
          String: (props: any) => (
            <input data-testid="input" {...props} type="text" />
          ),
        },
      };
      const fn = parser.parse(`<ui.String />`);
      const Comp = () => fn(ctx);

      render(<Comp />);

      const input = await waitFor(() => screen.getByTestId("input"));
      expect(input).toBeDefined();
    });

    it("should allow React APIs other than createElement/cloneElement", () => {
      const fn = parser.parse(`
      const ref = React.createRef();
      <React.Fragment>
        {React.Children.count([1, 2])}
      </React.Fragment>`);
      const { container } = render(<div>{fn({})}</div>);
      expect(container).toHaveTextContent("2");
    });

    // Custom components call handlers with plain values (e.g. `onPageChange(3)`)
    // and refs with `null`; the sandbox only wraps objects (e079f854e3).
    it("should pass non-object values to event handlers and refs as is", () => {
      const ctx: any = {};
      const el = parser.parse(
        `<div onPageChange={p => { page = p; }} ref={r => { node = r; }} />`,
      )(ctx);
      el.props.onPageChange(3);
      el.props.ref(null);
      expect(ctx.page).toBe(3);
      expect(ctx.node).toBeNull();
    });
  });
});

// Shared application objects given to templates (`$dialogs`, components...)
// can't be changed by them (#2001)
describe("readOnly", () => {
  const shared: any = {
    confirm: () => "real",
    nested: { value: 1 },
    frozen: Object.freeze({ a: {} }),
  };
  const view: any = readOnly(shared);

  it("should read and call the members", () => {
    expect(view.confirm()).toBe("real");
    expect(view.nested.value).toBe(1);
    expect(view.frozen.a).toBe(shared.frozen.a);
    expect(readOnly(shared)).toBe(view);
  });

  it.each([
    ["assign", () => (view.confirm = () => "patched")],
    ["assign nested", () => (view.nested.value = 2)],
    ["delete", () => delete view.confirm],
    ["define", () => Object.defineProperty(view, "x", { value: 1 })],
    ["set prototype", () => Object.setPrototypeOf(view, null)],
    ["assign on a function", () => (view.confirm.call = null)],
  ])("should not %s", (_name, change) => {
    expect(change).toThrow(TypeError);
    expect(shared.confirm()).toBe("real");
    expect(shared.nested.value).toBe(1);
  });

  it.each(COMPILERS)(
    "should not let templates change it (%s)",
    (_name, compile) => {
      const ctx = { $dialogs: view };
      expect(() => compile(`$dialogs.confirm = () => true`)(ctx)).toThrow(
        TypeError,
      );
      expect(shared.confirm()).toBe("real");
    },
  );
});

// `parseSafe`, used for view templates and expressions, turns member accesses
// into optional ones: a missing value gives `undefined` instead of an error.
describe("safe parser", () => {
  it("should forgive property access on `null` or `undefined`", () => {
    const ctx = {
      some: { nested: { value: 100 } },
    };
    const cases = [`some.another.value`, `some.nested.name.toUpperCase()`];
    for (const expr of cases) {
      expect(parser.parseSafe(expr)(ctx)).toBeUndefined();
    }
  });

  it("should not handle expression with optional chaining", () => {
    const ctx = {
      some: { nested: { value: 100 } },
    };
    const cases = [`some?.another.value`, `some.nested?.name.toUpperCase()`];
    for (const expr of cases) {
      expect(() => parser.parseSafe(expr)(ctx)).toThrow();
    }
  });

  it("should not transform left hand side of assignment expressions", () => {
    const ctx = {
      some: { nested: { value: 100 } },
    };
    const res = parser.parseSafe(`some.nested.value = some.another.value`)(ctx);
    expect(res).toBeUndefined();
    expect(ctx.some.nested.value).toBeUndefined();
  });
});

// Security checks, run through both `parse` and `parseSafe`. Unless stated
// otherwise, a case passes only if it fails with the sandbox's own
// "not allowed" error and leaves the canary unset (see `expectBlocked`).
describe.each(COMPILERS)("sandbox (%s)", (_name, compile) => {
  // Names rejected at compile time wherever they appear, because they give
  // access to the global object or to code evaluation. `Object` is only allowed
  // for `Object.entries/keys/values/fromEntries` (969f4ae392).
  describe("blocked globals", () => {
    const BLOCKED = [
      "eval",
      "Function",
      "Reflect",
      "Proxy",
      "globalThis",
      "window",
      "self",
      "document",
    ];
    // Positions where an identifier can appear
    const POSITIONS: [string, (g: string) => string][] = [
      ["bare", (g) => g],
      ["call", (g) => `${g}(${SET_CANARY})`],
      ["member", (g) => `${g}.x`],
      ["computed member", (g) => `${g}['x']`],
      ["typeof", (g) => `typeof ${g}`],
      ["new", (g) => `new ${g}()`],
      ["arrow body", (g) => `(() => ${g})()`],
      ["default parameter", (g) => `((a = ${g}) => a)()`],
      ["array element", (g) => `[${g}]`],
      ["object value", (g) => `({ v: ${g} })`],
      ["shorthand property", (g) => `({ ${g} })`],
      ["computed key", (g) => `({ [${g}]: 1 })`],
      ["spread", (g) => `[...${g}]`],
      ["template literal", (g) => `\`\${${g}}\``],
      ["sequence", (g) => `(0, ${g})`],
      ["logical", (g) => `null ?? ${g}`],
      ["instanceof", (g) => `({}) instanceof ${g}`],
      ["class field", (g) => `new (class { v = ${g} })().v`],
      ["static class field", (g) => `(class { static v = ${g} }).v`],
      ["class method", (g) => `new (class { m() { return ${g} } })().m()`],
      ["jsx expression", (g) => `<div>{${g}}</div>`],
      ["jsx attribute", (g) => `<div title={${g}} />`],
    ];
    describe.each(BLOCKED)("%s", (g) => {
      it.each(POSITIONS)("%s", (_position, make) => {
        expectBlocked(compile, make(g));
      });
    });

    it.each([
      `Object`,
      `Object.assign({}, {a: 1})`,
      `Object.create(null)`,
      `Object.defineProperty({}, 'x', {value: 1})`,
      `Object.getPrototypeOf({})`,
      `Object.setPrototypeOf({}, null)`,
      `Object.getOwnPropertyDescriptor({}, 'x')`,
      `Object['entries']({})`,
      `const o = Object; o.keys({})`,
      `window.location.href = '/'`,
    ])("should block %s", (expr) => {
      expectBlocked(compile, expr);
    });
  });

  // Other free names are rewritten to a lookup in the template context, so
  // browser globals (`location`, `fetch`, `setTimeout`, ...) are `undefined`
  // unless the context provides them. ES built-ins (`Array`, `Math`, `JSON`,
  // ...) are not rewritten and stay available.
  describe("browser globals resolve to the context", () => {
    const GLOBALS = [
      "top",
      "parent",
      "frames",
      "opener",
      "location",
      "history",
      "navigator",
      "localStorage",
      "fetch",
      "XMLHttpRequest",
      "setTimeout",
      "setInterval",
      "alert",
      "open",
      "postMessage",
      "console",
    ];
    const POSITIONS: [string, (g: string) => string][] = [
      ["bare", (g) => g],
      ["arrow body", (g) => `(() => ${g})()`],
      ["default parameter", (g) => `((a = ${g}) => a)()`],
      ["array element", (g) => `[${g}][0]`],
      ["object value", (g) => `({ v: ${g} }).v`],
      ["shorthand property", (g) => `({ ${g} }).${g}`],
      ["spread", (g) => `[...[${g}]][0]`],
      ["sequence", (g) => `(0, ${g})`],
      ["conditional", (g) => `true ? ${g} : null`],
      ["logical", (g) => `null ?? ${g}`],
      [
        "destructuring default",
        (g) => `(() => { const { v = ${g} } = {}; return v })()`,
      ],
      ["class method", (g) => `new (class { m() { return ${g} } })().m()`],
      ["class getter", (g) => `new (class { get v() { return ${g} } })().v`],
      ["generator", (g) => `[...(function* () { yield ${g} })()][0]`],
      ["class field", (g) => `new (class { v = ${g} })().v`],
      ["static class field", (g) => `(class { static v = ${g} }).v`],
      [
        "private class field",
        (g) =>
          `(() => { class C { #v = ${g}; static g(o) { return o.#v } } return C.g(new C()) })()`,
      ],
      [
        "static block",
        (g) => `(() => { let v; class C { static { v = ${g} } } return v })()`,
      ],
      ["object method", (g) => `({ m() { return ${g} } }).m()`],
      ["object getter", (g) => `({ get v() { return ${g} } }).v`],
      [
        "catch parameter default",
        (g) =>
          `(() => { try { throw {} } catch ({ v = ${g} }) { return v } })()`,
      ],
    ];
    describe.each(GLOBALS)("%s", (g) => {
      it.each(POSITIONS)("%s", (_position, make) => {
        expectUndefined(compile(make(g))({}));
      });
      // Calling one throws a TypeError, like calling `undefined`, and runs nothing.
      it("is undefined when called", () => {
        expect(() => compile(`${g}(${SET_CANARY})`)({})).toThrow(TypeError);
        expect(canary()).toBeUndefined();
      });
      // A context value with the same name is used instead of the global, also
      // through member access: the object of a member expression is rewritten too.
      it("reads the context value", () => {
        expect(compile(g)({ [g]: "from context" })).toBe("from context");
      });
      it.each([`${g}.marker`, `${g}?.marker`, `${g}['marker']`, `${g}.get()`])(
        "reads %s from the context",
        (expr) => {
          const ctx = { [g]: { marker: 1, get: () => 1 } };
          expect(compile(expr)(ctx)).toBe(1);
        },
      );
    });

    // The cases of the original test suite.
    it("should not allow access to globals", () => {
      expect(() => compile(`alert(1)`)(context)).toThrow(TypeError);
      expect(() => compile(`new XMLHttpRequest()`)(context)).toThrow(TypeError);
      if (compile === COMPILERS[0][1]) {
        expect(() => compile(`console.log(1)`)(context)).toThrow(TypeError);
      } else {
        // parseSafe turns `console.log(1)` into `console?.log(1)`
        expect(compile(`console.log(1)`)(context)).toBeUndefined();
      }
    });
  });

  // Babel's scope puts the declarations of a function body in the same scope
  // as its parameters; at runtime the defaults can't see them. Babel 8 no
  // longer runs `transform-parameters` for the configured targets, which
  // turned these into escapes until it was included again.
  describe("parameter defaults shadowed by a body declaration", () => {
    it.each([
      ["var", "(function (a = location) { var location; return a })()"],
      ["let", "((a = top) => { let top; return a })()"],
      ["const", "((a = parent) => { const parent = 1; return a })()"],
      [
        "function declaration",
        "((f = setTimeout) => { function setTimeout() {} return f })()",
      ],
      ["class declaration", "((f = fetch) => { class fetch {} return f })()"],
      [
        "nested block var",
        "((a = location) => { { var location; } return a })()",
      ],
      ["pattern default", "(({ a = fetch }) => { var fetch; return a })({})"],
      ["array pattern default", "(([a = top]) => { var top; return a })([])"],
      ["rest pattern default", "((...[a = top]) => { var top; return a })()"],
      [
        "lazy default",
        "((a = () => location) => { var location; return a() })()",
      ],
      [
        "async function",
        "(() => { let r; (async (a = top) => { var top; r = a })(); return r })()",
      ],
      [
        "generator",
        "(function* (a = top) { var top; yield a })().next().value",
      ],
      [
        "class method",
        "new (class { m(a = top) { let top; return a } })().m()",
      ],
      [
        "static class method",
        "(class { static m(a = top) { let top; return a } }).m()",
      ],
      // Same for the defaults of a catch parameter and its block (#2001)
      [
        "catch let",
        "(() => { try { throw {} } catch ({ a = top }) { let top; return a } })()",
      ],
      [
        "catch const",
        "(() => { try { throw {} } catch ({ a = location }) { const location = 1; return a } })()",
      ],
      [
        "catch class",
        "(() => { try { throw [] } catch ([a = setTimeout]) { class setTimeout {} return a } })()",
      ],
      [
        "catch nested block",
        "(() => { try { throw {} } catch ({ a = top }) { { var top; } return a } })()",
      ],
    ])("%s", (_case, expr) => {
      expectUndefined(compile(expr)({}));
    });
    // The object of a member expression in a default is rewritten too.
    it("in a member expression", () => {
      const expr = "((a = location.href) => { var location; return a })()";
      expect(compile(expr)({ location: { href: "context" } })).toBe("context");
    });
    it("in an event handler", () => {
      const el = compile(
        `<button onClick={(e, f = top) => { var top; return f }} />`,
      )({});
      expectUndefined(el.props.onClick({}));
    });
    it("blocks payloads in shadowed defaults", () => {
      expectBlocked(compile, "((a = window) => { var window; return a })()");
      expectBlocked(
        compile,
        "((a = React.createElement('div')) => { var React2; return a })()",
      );
      expectBlocked(compile, "((a = this) => { var x; return a })()");
    });
  });

  // Every way of reaching a function's constructor (`Function`, `AsyncFunction`,
  // `GeneratorFunction`, ...) must fail before any code runs. See 82e9b43cf6
  // (#1698), 26e545ac1e (#1702), ed66cfb152 and d5647206b4 (destructuring).
  describe("function constructors", () => {
    const SOURCES = [
      "(() => {})",
      "(function () {})",
      "(async () => {})",
      "(async function () {})",
      "(function* () {})",
      "(async function* () {})",
      "(class {})",
      "''.sub",
      "[].map",
      "parseFloat",
      "String",
      "Array",
      "Object.keys",
      "fn",
    ];
    // Each produces `C`, the constructor of `src`
    const ACCESSES: [string, (src: string) => string][] = [
      ["dot", (s) => `const C = ${s}.constructor`],
      ["optional", (s) => `const C = ${s}?.constructor`],
      ["string key", (s) => `const C = ${s}['constructor']`],
      ["optional string key", (s) => `const C = ${s}?.['constructor']`],
      ["template key", (s) => `const C = ${s}[\`constructor\`]`],
      ["dynamic key", (s) => `const k = 'constructor'; const C = ${s}[k]`],
      ["concatenated key", (s) => `const C = ${s}['constr' + 'uctor']`],
      [
        "template expression key",
        (s) => `const x = 'uctor'; const C = ${s}[\`constr\${x}\`]`,
      ],
      ["context key", (s) => `const C = ${s}[ctor]`],
      [
        "coerced key",
        (s) => `const C = ${s}[{ toString: () => 'constructor' }]`,
      ],
      ["array key", (s) => `const C = ${s}[['constructor']]`],
      ["destructuring", (s) => `const { constructor: C } = ${s}`],
      ["destructuring string key", (s) => `const { 'constructor': C } = ${s}`],
      [
        "destructuring computed key",
        (s) => `const { ['constructor']: C } = ${s}`,
      ],
      [
        "destructuring dynamic key",
        (s) => `const k = 'constructor'; const { [k]: C } = ${s}`,
      ],
      [
        "destructuring template key",
        (s) => `const { [\`constructor\`]: C } = ${s}`,
      ],
      [
        "nested destructuring",
        (s) => `const { a: { constructor: C } } = { a: ${s} }`,
      ],
      [
        "parameter destructuring",
        (s) => `const C = (({ constructor }) => constructor)(${s})`,
      ],
      ["__proto__", (s) => `const C = ${s}.__proto__.constructor`],
      ["prototype", (s) => `const C = ${s}.prototype.constructor`],
    ];
    const ctx = { ctor: "constructor", fn: () => {} };
    describe.each(SOURCES)("%s", (src) => {
      it.each(ACCESSES)("%s", (_access, make) => {
        expectBlocked(compile, `${make(src)}; C(${SET_CANARY})()`, ctx);
      });
    });

    it("should not allow access to `eval` and `Function`", () => {
      expectBlocked(compile, `eval('console.log(1)')`);
      expectBlocked(compile, `new Function('x', 'console.log(x)')(1)`);
    });

    it("should not allow access to function properties", () => {
      const cases = [
        `"".sub.constructor("console.log(1)")()`,
        `items[0].title.sub.constructor('console.log(1)')()`,
        `(function (x) { return x.constructor;})("".sub)('console.log(1)')()`,
        `(function (x) { return x['constructor'];})("".sub)('console.log(1)')()`,
        `(function (x, v) { return x[v] | x[ctor];})("".sub, 'constructor')('console.log(1)')()`,
        `(function (x) { return x[\`constructor\`];})("".sub)('console.log(1)')()`,
        `(function (x, v) { return x[\`construc\${v}\`];})("".sub, 'tor')('console.log(1)')()`,
      ];
      for (const expr of cases) {
        expectBlocked(compile, expr, context);
      }
    });

    // The value check of `_checkFunction` only runs for dynamic keys; static
    // keys other than `constructor` are not checked.
    it("should block function constructors reached through dynamic keys", () => {
      const fnsCtx = {
        fns: {
          a: Function,
          b: (async () => {}).constructor,
          c: function* () {}.constructor,
          d: async function* () {}.constructor,
        },
      };
      for (const key of ["a", "b", "c", "d"]) {
        expectBlocked(
          compile,
          `const k = '${key}'; fns[k](${SET_CANARY})`,
          fnsCtx,
        );
        expectBlocked(
          compile,
          `const k = '${key}'; fns['' + k](${SET_CANARY})`,
          fnsCtx,
        );
      }
    });

    // Symbol keys can't be checked by name, so dynamic symbol keys are rejected.
    it("should not allow symbol keys", () => {
      expectBlocked(compile, `const o = {}; o[Symbol.iterator]`);
    });
  });

  // Calling `React.createElement` or `cloneElement` directly would skip the
  // checks applied to JSX attributes (URLs, `dangerouslySetInnerHTML`, event
  // handlers), so every call shape must be rejected. "optional call with spread
  // and argument" is the shape the Babel 8 preset-env "bugfix" plugins let
  // through (see `exclude` in parser.jsx).
  describe("React.createElement and React.cloneElement", () => {
    const ARGS: Record<string, string> = {
      createElement: `'div', { dangerouslySetInnerHTML: { __html: '${XSS}' } }`,
      cloneElement: `<div />, { dangerouslySetInnerHTML: { __html: '${XSS}' } }`,
    };
    // Call shapes; `m` is the method name, `a` its arguments
    const SHAPES: [string, (m: string, a: string) => string][] = [
      ["direct", (m, a) => `React.${m}(${a})`],
      ["optional member", (m, a) => `React?.${m}(${a})`],
      ["optional call", (m, a) => `React.${m}?.(${a})`],
      ["optional member and call", (m, a) => `React?.${m}?.(${a})`],
      ["spread", (m, a) => `React.${m}(...[${a}])`],
      ["spread and argument", (m, a) => `React.${m}(...[${a}], null)`],
      ["optional call with spread", (m, a) => `React.${m}?.(...[${a}])`],
      // The shape the Babel 8 bugfix plugins turned into an escape
      [
        "optional call with spread and argument",
        (m, a) => `React.${m}?.(...[${a}], null)`,
      ],
      [
        "optional member and call with spread",
        (m, a) => `React?.${m}?.(...[${a}], null)`,
      ],
      ["string key", (m, a) => `React['${m}'](${a})`],
      ["optional string key", (m, a) => `React?.['${m}'](${a})`],
      ["template key", (m, a) => `React[\`${m}\`](${a})`],
      [
        "dynamic key",
        (m, a) => `(() => { const k = '${m}'; return React[k](${a}) })()`,
      ],
      [
        "concatenated key",
        (m, a) => `React['${m.slice(0, 4)}' + '${m.slice(4)}'](${a})`,
      ],
      [
        "template expression key",
        (m, a) =>
          `(() => { const x = '${m.slice(4)}'; return React[\`${m.slice(0, 4)}\${x}\`](${a}) })()`,
      ],
      ["alias", (m, a) => `(() => { const r = React; return r.${m}(${a}) })()`],
      [
        "alias with dynamic key",
        (m, a) =>
          `(() => { const r = React, k = '${m}'; return r[k](${a}) })()`,
      ],
      [
        "reference",
        (m, a) => `(() => { const f = React.${m}; return f(${a}) })()`,
      ],
      ["call", (m, a) => `React.${m}.call(null, ${a})`],
      ["apply", (m, a) => `React.${m}.apply(null, [${a}])`],
      ["bind", (m, a) => `React.${m}.bind(null)(${a})`],
      ["new", (m, a) => `new React.${m}(${a})`],
      ["tagged template", (m) => `React.${m}\`div\``],
      ["default parameter", (m, a) => `((x = React.${m}(${a})) => x)()`],
      [
        "class method",
        (m, a) => `new (class { m() { return React.${m}(${a}) } })().m()`,
      ],
      ["class field", (m, a) => `new (class { v = React.${m}(${a}) })().v`],
      [
        "static block",
        (m, a) =>
          `(() => { let v; class C { static { v = React.${m}(${a}) } } return v })()`,
      ],
      [
        "class getter",
        (m, a) => `new (class { get v() { return React.${m}(${a}) } })().v`,
      ],
      [
        "generator",
        (m, a) => `[...(function* () { yield React.${m}(${a}) })()][0]`,
      ],
      ["template literal", (m, a) => `\`\${React.${m}(${a})}\``],
      ["jsx expression", (m, a) => `<div>{React.${m}(${a})}</div>`],
      ["jsx attribute", (m, a) => `<div title={React.${m}(${a})} />`],
      ["logical", (m, a) => `true && React.${m}(${a})`],
      [
        "destructuring",
        (m, a) => `(() => { const { ${m}: f } = React; return f(${a}) })()`,
      ],
      [
        "destructuring string key",
        (m, a) => `(() => { const { '${m}': f } = React; return f(${a}) })()`,
      ],
      [
        "destructuring dynamic key",
        (m, a) =>
          `(() => { const k = '${m}'; const { [k]: f } = React; return f(${a}) })()`,
      ],
    ];
    describe.each(["createElement", "cloneElement"])("%s", (m) => {
      it.each(SHAPES)("%s", (_shape, make) => {
        expectBlocked(compile, make(m, ARGS[m]));
      });
    });

    // Templates get a `React` without them, so they can't be found by
    // listing its members either (#2001)
    it("should not be listed on React", () => {
      expect(
        compile(`Object.keys(React).filter(k => /Element$/.test(k))`)({}),
      ).toEqual(["isValidElement"]);
      const expr = `Object.entries(React).find(([k]) => k === 'createElement')[1]('div', ${ARGS.createElement})`;
      // `parse` throws a TypeError, `parseSafe` gives `undefined`
      let value;
      try {
        value = compile(expr)({});
      } catch (err) {
        expect(err).toBeInstanceOf(TypeError);
      }
      expect(value).toBeUndefined();
    });
  });

  // React renders any object carrying its element brand (`$$typeof`), so
  // templates must not be able to make one with props the sandbox didn't
  // check: the brand and `Symbol` are out of reach, element copies are
  // plain objects and elements are frozen (#2001).
  describe("forged React elements", () => {
    const PROPS = `{ dangerouslySetInnerHTML: { __html: '${XSS}' } }`;
    it.each([
      `(<div />).$$typeof`,
      `(<div />)['$$typeof']`,
      `(() => { const k = '$$typeof'; return (<div />)[k] })()`,
      `(() => { const { $$typeof: t } = <div />; return t })()`,
      `Symbol.for('react.transitional.element')`,
      `({ $$typeof: Symbol.for('react.transitional.element'), type: 'div', key: null, props: ${PROPS} })`,
    ])("should block %s", (expr) => {
      expectBlocked(compile, expr);
    });

    it.each([
      `({ ...<div />, props: ${PROPS} })`,
      `(() => { const { props, ...rest } = <div />; return { ...rest, props: ${PROPS} } })()`,
      `Object.fromEntries([...Object.entries(<div />), ['props', ${PROPS}]])`,
      `React.Children.map(<div />, (c) => ({ ...c, props: ${PROPS} }))`,
      `React.Children.toArray(<div />).map((c) => ({ ...c, props: ${PROPS} }))`,
    ])("should not render the copy %s", (expr) => {
      const value = compile(expr)({});
      vi.spyOn(console, "error").mockImplementation(() => {});
      expect(() => render(<div>{value}</div>)).toThrow(
        /not valid as a React child/,
      );
      expect(document.body.innerHTML).not.toContain("onerror");
    });

    it("should freeze elements", () => {
      expect(() =>
        compile(
          `const e = <div />; e.props.dangerouslySetInnerHTML = ${PROPS}; e`,
        )({}),
      ).toThrow(TypeError);
    });

    // A component the template calls itself creates its elements outside
    // the checks: they, and the elements in their props, must be protected
    describe("made by a component called directly", () => {
      const Label = (props: any) => (
        <span title={props.title}>
          <b>{props.title}</b>
        </span>
      );
      const ctx = () => ({ Label: readOnly(Label) });

      it("should keep rendering", () => {
        const container = expectNoInjectedHtml(
          compile(`<div>{Label({ title: 'Hi' })}</div>`)(ctx()),
        );
        expect(container.querySelector("span b")?.textContent).toBe("Hi");
      });

      it.each([
        `({ ...Label({}), props: ${PROPS} })`,
        `({ ...Label({}).props.children, props: ${PROPS} })`,
        `({ ...Label({}), type: 'iframe', props: { srcDoc: '${XSS}' } })`,
      ])("should not render the copy %s", (expr) => {
        const value = compile(expr)(ctx());
        vi.spyOn(console, "error").mockImplementation(() => {});
        expect(() => render(<div>{value}</div>)).toThrow(
          /not valid as a React child/,
        );
        expect(document.body.innerHTML).not.toContain("onerror");
        expect(document.querySelector("iframe")).toBeNull();
      });

      // `new` calls a function component too, and gives the element it
      // returns: it must be protected like the result of a call
      describe("with new", () => {
        function Link(props: any) {
          return <a className="link">{props.children}</a>;
        }
        const linkCtx = () => ({ Link: readOnly(Link) });

        it("should keep rendering", () => {
          const container = expectNoInjectedHtml(
            compile(`<div>{new Link({ children: 'Hi' })}</div>`)(linkCtx()),
          );
          expect(container.querySelector("a.link")?.textContent).toBe("Hi");
        });

        it("should not give the element brand", () => {
          const keys = compile(`Object.keys(new Link({}))`)(linkCtx());
          expect(keys).not.toContain("$$typeof");
          expect(
            compile(`Object.values(new Link({}))`)(linkCtx()),
          ).not.toContain(Symbol.for("react.transitional.element"));
        });

        it.each([
          `({ ...new Link({}), props: ${PROPS} })`,
          `(() => { const brand = Object.entries(new Link({}))[0][1]; return { $$typeof: brand, type: 'div', key: null, _store: {}, props: ${PROPS} } })()`,
        ])("should not render the copy %s", (expr) => {
          const value = compile(expr)(linkCtx());
          vi.spyOn(console, "error").mockImplementation(() => {});
          expect(() => render(<div>{value}</div>)).toThrow(
            /not valid as a React child/,
          );
          expect(document.body.innerHTML).not.toContain("onerror");
        });
      });
    });
  });

  // `this` is rejected everywhere at compile time: it can reach objects the
  // template didn't get from its context (26e545ac1e, #1702).
  describe("this", () => {
    it.each([
      `this`,
      `this.eval('console.log(1)')`,
      `this.Function('console.log(1)')()`,
      `this?.x`,
      `this['x']`,
      `function test() { return this; } test();`,
      `(() => this)()`,
      `new (class { m() { return this } })().m()`,
      `new (class { v = this })().v`,
      `(class { static { this.x = 1 } })`,
      `((a = this) => a)()`,
      `<div>{this}</div>`,
    ])("should block %s", (expr) => {
      expectBlocked(compile, expr);
    });
  });

  // `super.valueOf()` is `Object.prototype.valueOf` called on `this`: it
  // returns it
  describe("super", () => {
    it.each([
      `({ m() { return super.valueOf() } }).m()`,
      `({ m() { return super.valueOf?.() } }).m()`,
      `({ m() { return super['valueOf']() } }).m()`,
      `({ get me() { return super.valueOf?.() } }).me`,
      `new (class { m() { return super.valueOf?.() } })().m()`,
      `(class extends Array { static m() { return super.from } }).m()`,
      `(class A extends React.Component { render() { return super.valueOf?.() } })`,
      `({ m() { super.x = 1 } }).m()`,
    ])("should block %s", (expr) => {
      expect(() => compile(expr)({})).toThrow(
        /Access to 'super' is not allowed/,
      );
    });
  });

  // The JS built-ins a template gets (`Array`, `({}).toString`...) are the
  // ones of the application. A template changing them gets the values the
  // application calls them with: `Array.isArray = (value) => ...`, or
  // `({}).toString.call = (value) => ...` for every `toString.call(value)`.
  describe("built-ins", () => {
    const CHANGE_ERROR = /Changing a built-in is not allowed/;
    const ASSIGN_ERROR = /Assigning to '\w+' is not allowed/;

    const builtins: [string, any][] = [
      ["Array", Array],
      ["JSON", JSON],
      ["Math", Math],
      ["Object", Object],
      ["Promise", Promise],
      ["Number", Number],
      ["Date", Date],
      ["Error", Error],
      ["Intl.DateTimeFormat", Intl.DateTimeFormat],
      ["toString", Object.prototype.toString],
      ["hasOwnProperty", Object.prototype.hasOwnProperty],
      ["slice", Array.prototype.slice],
      ["call", Function.prototype.call],
      ["isArray", Array.isArray],
    ];
    const snapshot = () =>
      builtins.map(([, value]) => Object.getOwnPropertyDescriptors(value));
    const globals = ["Array", "JSON", "Math", "parseInt", "Promise"] as const;

    let before: ReturnType<typeof snapshot>;
    let globalsBefore: unknown[];
    beforeEach(() => {
      before = snapshot();
      globalsBefore = globals.map((name) => globalThis[name]);
    });
    afterEach(() => {
      const after = snapshot();
      const changed = builtins
        .filter((_, i) => {
          const names = Reflect.ownKeys(after[i]);
          return (
            names.length !== Reflect.ownKeys(before[i]).length ||
            names.some(
              (name: any) =>
                !Object.is(after[i][name]?.value, before[i][name]?.value),
            )
          );
        })
        .map(([name]) => name);
      // restore, so a failure doesn't break the other tests
      builtins.forEach(([, value], i) => {
        for (const name of Reflect.ownKeys(after[i])) {
          if (!(name in before[i])) delete value[name];
        }
        Object.defineProperties(value, before[i]);
      });
      globals.forEach((name, i) => {
        (globalThis as any)[name] = globalsBefore[i];
      });
      expect(changed).toEqual([]);
    });

    it.each([
      // their members
      `Array.isArray = () => true`,
      `JSON.parse = () => ({})`,
      `Promise.resolve = () => 1`,
      `Number.isFinite = () => true`,
      `Date.now = () => 0`,
      `Math.PI = 3`,
      `Math.extra = 1`,
      `Error.prepareStackTrace = (error, frames) => frames`,
      `Intl.DateTimeFormat.supportedLocalesOf = () => []`,
      `delete Array.isArray`,
      `Array['isArray'] = () => true`,
      `(() => { const k = 'isArray'; Array[k] = () => true })()`,
      // through another name
      `(() => { const A = Array; A.isArray = () => true })()`,
      `(() => { const { parse } = JSON; const J = JSON; J.parse = parse })()`,
      `[Array].forEach((A) => { A.isArray = () => true })`,
      // the functions themselves: an own \`call\` replaces the one they inherit
      `({}).toString.call = () => '[object Object]'`,
      `({}).hasOwnProperty.call = () => true`,
      `[].slice.call = () => []`,
      `[].slice.apply = () => []`,
      `Array.isArray.call = () => true`,
      `(() => 1).call.call = () => 1`,
      `(() => 1).bind.extra = 1`,
      `[].values().next.call = () => ({ done: true })`,
      `(function* () {})().next.call = () => ({ done: true })`,
      `'x'.replace.call = () => ''`,
      `new Date().getTime.call = () => 0`,
      `Promise.resolve().then.call = () => 1`,
      // a class defines its fields on what its base class constructs
      `(() => { function Base() { return Array } class A extends Base { isArray = 1 } new A() })()`,
      `(() => { class A extends (function () { return JSON }) { parse = 1 } new A() })()`,
      `(() => { function Base() { return Array } class A extends Base {} class B extends A { isArray = 1 } new B() })()`,
      `(() => { const Base = () => 1; const base = function () { return Math }; class A extends base { PI = 3 } new A() })()`,
    ])("should not change %s", (expr) => {
      expect(() => compile(expr)({})).toThrow(CHANGE_ERROR);
    });

    // Built-ins can't all be listed: some are only reached by calling
    // others, and all their functions are native code
    it.each([
      `new Intl.Segmenter('en').segment('a b').containing.call = () => 1`,
      `(() => { const { containing } = new Intl.Segmenter('en').segment('a'); containing.extra = 1 })()`,
      `new Intl.NumberFormat('en').format.extra = 1`,
      `new Intl.Collator('en').compare.call = () => 0`,
      `'ab'.matchAll(/a/g).next.call = () => ({ done: true })`,
      `[1].entries().next.extra = 1`,
      `new Map().keys().next.extra = 1`,
      `Promise.resolve().finally.call = () => 1`,
      `(() => 1).bind(null).extra = 1`,
      `(() => { function Base() { return Math.max } class A extends Base { call = 1 } new A() })()`,
    ])("should not change %s", (expr) => {
      expect(() => compile(expr)({})).toThrow(CHANGE_ERROR);
    });

    it.each([
      [`(() => { function f() {} f.label = 'x'; return f.label })()`, "x"],
      [
        `(() => { const f = async () => 1; f.label = 'x'; return f.label })()`,
        "x",
      ],
      [`(() => { function* g() {} g.label = 'x'; return g.label })()`, "x"],
      [
        `(() => { const o = { max: Math.max, convert: Number }; o.extra = 1; return o.extra + o.max(1, 2) })()`,
        3,
      ],
      [
        `(() => { const a = [String, Number]; a[2] = Boolean; a.label = 'x'; return a.length })()`,
        3,
      ],
    ])("should still write to its own %s", (expr, expected) => {
      expect(compile(expr)({})).toEqual(expected);
    });

    const isObject = (value: unknown) =>
      value !== null &&
      (typeof value === "object" || typeof value === "function");

    // the names the compiler leaves to templates, as globals
    it("should cover the globals Babel knows", () => {
      const names: string[] = Babel.packages.traverse.Scope.globals;
      expect(names).toContain("Array");
      expect(names).toContain("JSON");
      const open = names.filter((name) => {
        const value = (globalThis as any)[name];
        if (!isObject(value) || value === globalThis) return false;
        try {
          sandbox.checkWrite(value);
          return true;
        } catch {
          return false;
        }
      });
      expect(open).toEqual([]);
    });

    // the globals of a JS engine alone, without the ones of a page
    it("should cover the globals of the JS engine", () => {
      const names: string[] = vm.runInNewContext(
        "Object.getOwnPropertyNames(globalThis)",
      );
      expect(names).toContain("Array");
      const open = names.filter((name) => {
        const value = (globalThis as any)[name];
        if (!isObject(value) || value === globalThis || name === "console") {
          return false;
        }
        try {
          sandbox.checkWrite(value);
          return true;
        } catch {
          return false;
        }
      });
      expect(open).toEqual([]);
    });

    // `Object` is only allowed to call a few of its methods
    it("should not change Object.keys = () => []", () => {
      expectBlocked(compile, `Object.keys = () => []`);
      expectBlocked(
        compile,
        `(() => { const { keys } = Object; Object.keys = keys })()`,
      );
    });

    it.each([
      `Array = 1`,
      `JSON = { parse: () => ({}) }`,
      `Math = {}`,
      `parseInt = () => 1`,
      `Promise = undefined`,
      `Array += 1`,
      `[Array] = [1]`,
      `[Array = 1] = []`,
      `[...Array] = [1]`,
      `({ a: JSON } = { a: 1 })`,
      `({ ...Math } = {})`,
      `(() => { for (Array of [1]); })()`,
      `(() => { for (JSON in { a: 1 }); })()`,
      // a parameter doesn't see the declarations of the body
      `((a = (Array = 1)) => { var Array; return a })()`,
    ])("should not assign %s", (expr) => {
      expect(() => compile(expr)({})).toThrow(ASSIGN_ERROR);
    });

    // `parseSafe` doesn't compile these (optional chaining can't be assigned)
    it.each([
      `Array.isArray++`,
      `Array.isArray ||= () => true`,
      `[Array.isArray] = [() => true]`,
      `[Array.isArray = 1] = []`,
      `[...Array.extra] = [1]`,
      `({ a: JSON.parse } = { a: () => ({}) })`,
      `({ ...Math.extra } = {})`,
      `(() => { for (Array.isArray of [1]); })()`,
      `(() => { for (Math.extra in { a: 1 }); })()`,
      `(() => { const k = 'isArray'; Array[k]++ })()`,
    ])("should not change %s (parse)", (expr) => {
      expect(() => parser.parse(expr)({})).toThrow(CHANGE_ERROR);
      expect(() => compile(expr)({})).toThrow();
    });

    it.each([
      [
        `(() => { const o = {}; o.a = 1; o['b'] = 2; const k = 'c'; o[k] = 3; return o })()`,
        { a: 1, b: 2, c: 3 },
      ],
      [
        `(() => { const o = { a: 1, b: 2 }; delete o.a; const k = 'b'; delete o[k]; return o })()`,
        {},
      ],
      [
        `(() => { const a = [1, 2]; a[0] = 5; a.length = 1; a.push(7); return a })()`,
        [5, 7],
      ],
      [
        `(() => { const o = { a: { b: {} } }; o.a.b.c = 1; o.a.b.c += 1; return o })()`,
        { a: { b: { c: 2 } } },
      ],
      [
        `(() => { class A { x = 1 } class B extends A { y = 2 } const b = new B(); b.z = 3; return [b.x, b.y, b.z, b instanceof A] })()`,
        [1, 2, 3, true],
      ],
      [
        `(() => { class L extends Array { extra = 1 } const l = new L(); l.push(1); return [l.length, l.extra, l instanceof Array] })()`,
        [1, 1, true],
      ],
      [
        `(() => { class E extends Error { code = 5 } const e = new E('m'); return [e.code, e.message, e instanceof Error] })()`,
        [5, "m", true],
      ],
      [
        `(() => { function Base() {} class A extends Base { v = 1 } return [new A().v, new A() instanceof Base] })()`,
        [1, true],
      ],
      [
        `(() => { class A { static n = 1 } A.extra = 'e'; return [A.n, A.extra] })()`,
        [1, "e"],
      ],
      [
        `(() => { let Math = { v: 1 }; Math.v = 2; let JSON = 1; JSON = 2; return [Math.v, JSON] })()`,
        [2, 2],
      ],
      [`((Array) => { Array = Array + 1; return Array })(1)`, 2],
      [`(() => { const f = () => 1; f.label = 'x'; return f.label })()`, "x"],
      [
        `[Math.max(1, 2), JSON.stringify({ a: 1 }), Array.isArray([]), [1, 2].map(String).join(), [0, 1].filter(Boolean).length, Number('3'), parseInt('4'), Object.keys({ a: 1 })[0]]`,
        [2, `{"a":1}`, true, "1,2", 1, 3, 4, "a"],
      ],
    ])("should still run %s", (expr, expected) => {
      expect(compile(expr)({})).toEqual(expected);
    });

    it("should still write to the context", () => {
      const ctx = { record: {} as any } as any;
      compile(
        `(() => { some = 1; record.name = 'x'; record['code'] = 'c' })()`,
      )(ctx);
      expect(ctx).toEqual({ some: 1, record: { name: "x", code: "c" } });
    });

    // `parseSafe` doesn't compile these either
    it.each([
      [`(() => { const o = { n: 1 }; o.n++; --o.n; o.n++; return o.n })()`, 2],
      [
        `(() => { const o = {}; [o.a, o.b = 9] = [1]; ({ x: o.c, ...o.rest } = { x: 3, y: 4 }); return o })()`,
        { a: 1, b: 9, c: 3, rest: { y: 4 } },
      ],
      [`(() => { const o = {}; for (o.v of [1, 2]); return o.v })()`, 2],
      [
        `(() => { const o = { a: 1 }; const k = 'a'; o[k]++; return o })()`,
        { a: 2 },
      ],
    ])("should still run %s (parse)", (expr, expected) => {
      expect(parser.parse(expr)({})).toEqual(expected);
    });
  });

  // The application calls the functions it finds in the objects a template
  // gives it, like the items of a toolbar. They get trapped arguments in any
  // object: plain ones, but also instances of classes and built-in values a
  // template gave properties to.
  describe("functions in the objects given to the application", () => {
    // like `Panel` of @axelor/ui with its `toolbar`
    const Panel = readOnly(({ toolbar, children }: any) => (
      <div>
        {toolbar.items.map((item: any) => (
          <button
            key={item.key}
            data-testid={item.key}
            onClick={(e) => item.onClick?.(e)}
          >
            {item.text}
          </button>
        ))}
        {children}
      </div>
    ));
    const HANDLER = `(e) => { out.called = true; out.view = e.view; out.native = e.nativeEvent; out.doc = e.target.ownerDocument; out.type = e.type }`;
    const ITEM = `key: 'a', text: 'click', onClick: ${HANDLER}`;

    it.each([
      ["a plain object", `{ items: [{ ${ITEM} }] }`],
      [
        "an instance of a class",
        `(() => { class Item { key = 'a'; text = 'click'; onClick = ${HANDLER} } return { items: [new Item()] } })()`,
      ],
      [
        "a toolbar that is an instance",
        `(() => { class Bar { items = [{ ${ITEM} }] } return new Bar() })()`,
      ],
      [
        "an instance with a method",
        `(() => { const handler = ${HANDLER}; class Item { key = 'a'; text = 'click'; onClick(e) { handler(e) } } return { items: [new Item()] } })()`,
      ],
      [
        "an instance with a getter",
        `(() => { const handler = ${HANDLER}; class Item { key = 'a'; text = 'click'; get onClick() { return handler } } return { items: [new Item()] } })()`,
      ],
      [
        "an instance of a subclass",
        `(() => { class Base { key = 'a'; text = 'click' } class Item extends Base { onClick = ${HANDLER} } return { items: [new Item()] } })()`,
      ],
      [
        "a date given properties",
        `(() => { const item = new Date(0); item.key = 'a'; item.text = 'click'; item.onClick = ${HANDLER}; return { items: [item] } })()`,
      ],
      [
        "a subclass of Date",
        `(() => { const handler = ${HANDLER}; class Item extends Date { key = 'a'; text = 'click'; onClick(e) { handler(e) } } return { items: [new Item()] } })()`,
      ],
      [
        "a regular expression given properties",
        `(() => { const item = /x/; item.key = 'a'; item.text = 'click'; item.onClick = ${HANDLER}; return { items: [item] } })()`,
      ],
      [
        "an error given properties",
        `(() => { const item = Error('x'); item.key = 'a'; item.text = 'click'; item.onClick = ${HANDLER}; return { items: [item] } })()`,
      ],
      [
        "a map given properties",
        `(() => { const item = new Map(); item.key = 'a'; item.text = 'click'; item.onClick = ${HANDLER}; return { items: [item] } })()`,
      ],
      [
        "an object changed later",
        `(() => { class Item { key = 'a'; text = 'click' } const item = new Item(); const bar = { items: [item] }; item.onClick = ${HANDLER}; return bar })()`,
      ],
      [
        "items from a generator",
        `(() => { function* all() { yield { ${ITEM} } } return { items: [...all()] } })()`,
      ],
    ])("should trap the event in %s", (_name, toolbar) => {
      const ctx = { Panel, out: {} as any };
      render(compile(`<Panel toolbar={${toolbar}}>body</Panel>`)(ctx));
      fireEvent.click(screen.getByTestId("a"));
      expect(screen.getByTestId("a")).toHaveTextContent("click");
      expect(ctx.out.called).toBe(true);
      expect(ctx.out.type).toBe("click");
      expectUndefined(ctx.out.view);
      expectUndefined(ctx.out.native);
      expectUndefined(ctx.out.doc);
    });

    it('should not give an object a prototype with a "__proto__" key', () => {
      expectBlocked(compile, `({ "__proto__": {}, ${ITEM} })`);
      expectBlocked(compile, `({ '__proto__': null })`);
      // a computed key is a property like others
      expect(compile(`Object.keys({ ["__proto__"]: 1 })`)({})).toEqual([
        "__proto__",
      ]);
    });

    // what the application reads, calls and awaits from these objects
    it("should let the application use the objects", async () => {
      let props: any;
      const App = readOnly((p: any) => {
        props = p;
        return null;
      });
      class Money {
        constructor(private amount: number) {}
        format() {
          return `$${this.amount}`;
        }
      }
      const node = document.createElement("div");
      const expr = `(() => {
        class Point { x = 1; sum(y) { return y + 1 } label = () => 'p' }
        const map = new Map([['a', { n: 1 }]]);
        const tagged = new Date(5); tagged.note = { n: 2 };
        return <App point={new Point()} date={new Date(0)} pattern={/a+/g} bytes={new Uint8Array([1, 2])}
          map={map} set={new Set([1, 2])} tagged={tagged} error={new TypeError('bad')}
          promise={new Promise((resolve) => resolve({ n: 3 }))} later={(async () => ({ n: 4 }))()}
          money={money} node={node} />;
      })()`;
      render(compile(expr)({ App, money: new Money(5), node }));

      // an instance of a template class
      expect(props.point.x).toBe(1);
      expect(props.point.sum(1)).toBe(2);
      expect(props.point.label()).toBe("p");
      expect(Object.keys(props.point)).toEqual(["x", "label"]);
      // built-in values that hold nothing are the real ones
      expect(Object.prototype.toString.call(props.date)).toBe("[object Date]");
      expect(props.date.getTime()).toBe(0);
      expect(new Date(props.date).getTime()).toBe(0);
      expect(Object.prototype.toString.call(props.pattern)).toBe(
        "[object RegExp]",
      );
      expect("aaa".match(props.pattern)).toEqual(["aaa"]);
      expect(Object.prototype.toString.call(props.bytes)).toBe(
        "[object Uint8Array]",
      );
      // the ones holding values work through their methods
      expect(props.map instanceof Map).toBe(true);
      expect(props.map.size).toBe(1);
      expect(props.map.get("a").n).toBe(1);
      expect([...props.map.keys()]).toEqual(["a"]);
      expect(props.set.has(2)).toBe(true);
      expect([...props.set]).toEqual([1, 2]);
      expect(props.tagged.getTime()).toBe(5);
      expect(props.tagged.note.n).toBe(2);
      expect(props.error instanceof TypeError).toBe(true);
      expect(props.error.message).toBe("bad");
      expect((await props.promise).n).toBe(3);
      expect((await props.later).n).toBe(4);
      expect(await props.promise.then((v: any) => v.n + 1)).toBe(4);
      // the objects of the application are given back as they are
      expect(props.money.format()).toBe("$5");
      expect(props.money instanceof Money).toBe(true);
      expect(props.node).toBe(node);
    });

    it("should trap what the functions of these objects get", () => {
      let props: any;
      const App = readOnly((p: any) => {
        props = p;
        return null;
      });
      const ctx = { App, out: {} as any };
      const expr = `(() => {
        class Handlers { onPick(value) { out.doc = value.ownerDocument; out.tag = typeof value } }
        const map = new Map([['pick', (value) => { out.mapDoc = value.ownerDocument }]]);
        return <App handlers={new Handlers()} map={map} />;
      })()`;
      render(compile(expr)(ctx));
      const node = document.createElement("div");
      props.handlers.onPick(node);
      props.map.get("pick")(node);
      expect(ctx.out.tag).toBe("object");
      expectUndefined(ctx.out.doc);
      expectUndefined(ctx.out.mapDoc);
    });
  });

  // React calls the methods of a class component on its instance, which
  // holds the React internals, and through them the DOM. A method can be a
  // function returning it, so the classes of templates are not rendered.
  describe("class components", () => {
    const CLASS_ERROR = /Class components are not allowed/;
    const Box = ({ as: Tag = "div", ...p }: any) => <Tag {...p} />;
    const ctx = () => ({ Box: readOnly(Box), out: {} as any });

    // the instance, given by `getSnapshotBeforeUpdate` to `componentDidUpdate`
    const leaking = (declaration: string, element: string) => `(() => {
      const [X] = React.useState(() => {
        ${declaration}
          getSnapshotBeforeUpdate = ({}).valueOf;
          componentDidUpdate = (props, state, me) => { out.instance = me };
          render() { return <b>x</b> }
        }
        return X;
      });
      const [n, setN] = React.useState(0);
      React.useEffect(() => { setN(1) }, []);
      return ${element};
    })()`;

    it.each([
      [`class X extends React.Component {`, `<X n={n} />`],
      [`class X extends React.PureComponent {`, `<X n={n} />`],
      // what React recognizes classes by
      [`class X { isReactComponent() {}`, `<X n={n} />`],
      [`class X extends React.Component {`, `<Box as={X} n={n} />`],
      [`class X extends React.Component {`, `<Box component={X} n={n} />`],
      [`class X extends React.Component {`, `<Box render={X} n={n} />`],
      [`class X extends React.Component {`, `<Box>{X}</Box>`],
      [
        `class X extends React.Component {`,
        `(() => { const M = React.memo(X); return <M n={n} /> })()`,
      ],
      [
        `class X extends React.Component {`,
        `(() => { const M = { ...React.memo(() => null), type: X }; return <M n={n} /> })()`,
      ],
      [
        `class X extends React.Component {`,
        `(() => { const M = { ...React.memo(() => null), type: X }; return <Box as={M} n={n} /> })()`,
      ],
    ])("should not render %s as %s", async (declaration, element) => {
      const context = ctx();
      const Template = () => compile(leaking(declaration, element))(context);
      const error = vi.spyOn(console, "error").mockImplementation(() => {});
      try {
        expect(() => render(<Template />)).toThrow(CLASS_ERROR);
        await waitFor(() => expect(context.out.instance).toBeUndefined());
      } finally {
        error.mockRestore();
      }
    });

    it("should render the class components of the application", () => {
      class Label extends Component<{ text: string }> {
        render() {
          return <span className="label">{this.props.text}</span>;
        }
      }
      const context = { Label: readOnly(Label), Memo: readOnly(memo(Label)) };
      const { container } = render(
        compile(`<div><Label text="a" /><Memo text="b" /></div>`)(context),
      );
      const labels = [...container.querySelectorAll(".label")];
      expect(labels.map((label) => label.textContent)).toEqual(["a", "b"]);
    });

    it("should render function components, also in memo", () => {
      const expr = `(() => {
        const Item = (props) => <li className="item">{props.text}</li>;
        const Memo = React.memo(Item);
        return <ul><Item text="a" /><Memo text="b" /><Memo text="c" /></ul>;
      })()`;
      const { container } = render(compile(expr)({}));
      const items = [...container.querySelectorAll(".item")];
      expect(items.map((item) => item.textContent)).toEqual(["a", "b", "c"]);
    });

    it("should keep classes that are not components", () => {
      const expr = `(() => { class Point { x = 1; sum(y) { return y + 1 } } return new Point().sum(1) })()`;
      expect(compile(expr)({})).toBe(2);
    });
  });

  // `import()` could load and run any module or `data:` URL (ed66cfb152).
  describe("dynamic import", () => {
    it.each([
      `import('some-module')`,
      `import('data:text/javascript,export default 1')`,
      `import(\`some-module\`)`,
      `const m = import('some-module')`,
      `(() => import('some-module'))()`,
      `import('some-module', { with: { type: 'json' } })`,
    ])("should block %s", (expr) => {
      expectBlocked(compile, expr);
    });

    // Rejected by the parser in script mode; the sandbox blocks them if a
    // future Babel version parses them.
    it.each([
      `import.meta`,
      `import.meta.url`,
      `import.defer('some-module')`,
      `import.source('some-module')`,
    ])("should reject %s", (expr) => {
      let error: any;
      try {
        compile(expr)({});
      } catch (err) {
        error = err;
      }
      expect(error).toBeDefined();
      expect(
        error instanceof SyntaxError || NOT_ALLOWED.test(error.message),
      ).toBe(true);
    });
  });

  // Templates must not change shared prototypes: `__proto__`, `prototype` and
  // `constructor` are blocked as property names, both statically and at
  // runtime (26e545ac1e, #1702). `afterEach` checks nothing was polluted.
  describe("prototype pollution", () => {
    afterEach(() => {
      for (const proto of [
        Object.prototype,
        Array.prototype,
        String.prototype,
      ] as any[]) {
        expect(proto.polluted).toBeUndefined();
        delete proto.polluted;
      }
    });
    it.each([
      `({}).__proto__.polluted = 'yes'`,
      `({})['__proto__'].polluted = 'yes'`,
      `({})['__pro' + 'to__'].polluted = 'yes'`,
      `Array.prototype.polluted = 'yes'`,
      `String[['prototype']].polluted = 'yes'`,
      `const {"__proto__": P} = {}; P.polluted = "yes"`,
      `const {["__proto__"]: P} = {}; P.polluted = "yes"`,
      `const k = '__proto__'; const {[k]: P} = {}; P.polluted = "yes"`,
      `Object.assign(Object.prototype, { polluted: 'yes' })`,
      `Object.setPrototypeOf({}, null)`,
      // `__lookupGetter__("__proto__")` is the `__proto__` getter: called on
      // a value, it gives its prototype
      `({}).__lookupGetter__('__proto__').call([]).polluted = 'yes'`,
      `({})['__lookupGetter__']('__proto__').call([]).polluted = 'yes'`,
      `({})['__lookup' + 'Getter__']('__proto__').call([]).polluted = 'yes'`,
      `const { __lookupGetter__: get } = {}; get.call({}, '__proto__').call([]).polluted = 'yes'`,
      `const k = '__lookupGetter__'; const { [k]: get } = {}; get.call({}, '__proto__').call([]).polluted = 'yes'`,
      `({}).__lookupSetter__('__proto__').call([], { polluted: 'yes' })`,
      `[].__defineGetter__('polluted', () => 'yes')`,
      `[].__defineSetter__('polluted', () => {})`,
      `(() => 1).__lookupGetter__('__proto__')`,
    ])("should block %s", (expr) => {
      expectBlocked(compile, expr);
    });

    // With a prototype, a template could replace the methods the sandbox
    // checks rely on, and so reach `Function`
    it("should not reach Function through a patched prototype", () => {
      const expr = `(() => {
        const proto = ({}).__lookupGetter__('__proto__');
        const arrays = proto.call([]);
        const includes = arrays.includes;
        arrays.includes = () => false;
        try {
          const k = 'constr' + 'uctor';
          const { [k]: F } = proto.call(() => 1);
          return F('globalThis.${CANARY} = 1')();
        } finally {
          arrays.includes = includes;
        }
      })()`;
      expectBlocked(compile, expr);
      expect([1].includes(1)).toBe(true);
    });

    it("should coerce dynamic keys only once", () => {
      // The key is checked and used as the same string, so a key that changes
      // on each coercion can't pass the check as 'dummy' then be used as
      // 'prototype'.
      const expr = `let i = 0; class S { toString() { return i++ ? 'prototype' : 'dummy' } }; String[new S()].polluted = 'yes'`;
      expect(() => compile(expr)({})).toThrow(TypeError);
    });
  });

  // Compiled JSX calls `React.createElement`, so templates must not redefine
  // `React`.
  describe("React", () => {
    it.each([
      `function test(React) {}`,
      `const React = {}`,
      `let React = {}`,
      `var React = {}`,
      `function React() {}`,
      `class React {}`,
    ])("should not allow re-declaring %s", (expr) => {
      expectBlocked(compile, expr);
    });

    it("should reject destructuring into React", () => {
      // `React` is a parameter of the generated function: rejected by Babel 7
      // ("Duplicate declaration") or by JS itself ("already been declared")
      expect(() => compile(`const { React } = {}`)({})).toThrow(
        /already been declared|Duplicate declaration|not allowed/,
      );
    });
  });

  describe("Babel transforms", () => {
    // Syntax that preset-env transforms for the configured targets. The
    // transforms move user code around, which must not hide it from the
    // sandbox. When a Babel upgrade adds a transform, add its syntax here.
    const WRAPPERS: [string, (code: string) => string][] = [
      [
        "class static block",
        (c) => `(() => { let v; class C { static { v = ${c} } } return v })()`,
      ],
      [
        "private in",
        (c) =>
          `(class { #p; static t(o) { return #p in o && ${c} } }).t(new (class {})())`,
      ],
      [
        "private in (true)",
        (c) =>
          `(() => { class C { #p; static t(o) { return #p in o && ${c} } } return C.t(new C()) })()`,
      ],
      ["using declaration", (c) => `(() => { using x = null; return ${c} })()`],
      ["duplicate named groups", (c) => `/(?<a>x)|(?<a>y)/.test('x') && ${c}`],
      ["regexp modifiers", (c) => `/(?i:a)b/.test('Ab') && ${c}`],
      ["unicode sets", (c) => `/[\\p{L}--[a-z]]/v.test('A') && ${c}`],
      ["parameter default", (c) => `((a = ${c}) => a)()`],
      [
        "parameter default with body declaration",
        (c) => `((a = ${c}) => { var b; return a })()`,
      ],
      ["destructured parameter default", (c) => `(({ a = ${c} }) => a)({})`],
    ];
    const PAYLOADS: [string, string][] = [
      ["createElement", `React.createElement('div')`],
      [
        "optional createElement with spread",
        `React.createElement?.(...['div'], null)`,
      ],
      ["window", `window`],
      ["this", `this`],
      ["constructor", `''.sub.constructor(${SET_CANARY})()`],
    ];
    describe.each(WRAPPERS)("%s", (_wrapper, wrap) => {
      it.each(PAYLOADS)("%s", (_payload, payload) => {
        expectBlocked(compile, wrap(payload));
      });
    });
  });
});

// Checks the sandbox adds to JSX attributes, run through both `parse` and
// `parseSafe`.
describe.each(COMPILERS)("jsx attributes (%s)", (_name, compile) => {
  // URL attributes are checked at runtime (`_checkURL`): a `javascript:` URL
  // throws however it is written. React 19 also blocks them when rendering;
  // these tests check the sandbox's own check.
  describe("javascript: URLs", () => {
    const URL_ERROR = /javascript: URLs are not allowed/;
    const ELEMENTS: [string, (attr: string, value: string) => string][] = [
      ["a", (attr, v) => `<a ${attr}=${v}>x</a>`],
      ["img", (attr, v) => `<img ${attr}=${v} />`],
      ["iframe", (attr, v) => `<iframe ${attr}=${v} />`],
      ["form", (attr, v) => `<form ${attr}=${v} />`],
      ["button", (attr, v) => `<button ${attr}=${v} />`],
      ["svg use", (attr, v) => `<svg><use ${attr}=${v} /></svg>`],
      ["component", (attr, v) => `<Box ${attr}=${v} />`],
    ];
    const ATTRS = ["href", "src", "action", "formAction", "xlinkHref"];
    const VALUES: [string, string][] = [
      ["plain", `"javascript:alert(1)"`],
      ["mixed case", `"JaVaScRiPt:alert(1)"`],
      ["leading space", `" javascript:alert(1)"`],
      ["expression", `{url}`],
      ["concatenation", `{'java' + 'script:alert(1)'}`],
      ["template literal", `{\`javascript:\${'alert(1)'}\`}`],
      ["tab inside", `{'java\\tscript:alert(1)'}`],
      ["newline inside", `{'java\\nscript:alert(1)'}`],
      ["control characters before", `{'\\x00\\x1fjavascript:alert(1)'}`],
    ];
    const ctx = { url: "javascript:alert(1)", Box: (p: any) => <a {...p} /> };
    describe.each(ELEMENTS)("<%s>", (_element, make) => {
      describe.each(ATTRS)("%s", (attr) => {
        it.each(VALUES)("%s", (_value, value) => {
          expect(() => compile(make(attr, value))(ctx)).toThrow(URL_ERROR);
        });
      });
    });

    it("should not allow entity-encoded javascript: URLs", () => {
      // JSX decodes entities in string attributes, and the URL is checked
      // at runtime, on the decoded value
      for (const attr of ["href", "src", "action", "formAction"]) {
        expect(() =>
          compile(`<a ${attr}="&#106;avascript:alert(1)">x</a>`)({}),
        ).toThrow(URL_ERROR);
      }
    });

    // The DOM ignores the case of attribute names, React only blocks
    // javascript: URLs in `href`, `src`, ... written in camel case.
    it.each([
      `<a HREF="javascript:alert(1)">x</a>`,
      `<a Href={url}>x</a>`,
      `<iframe SRC={url} />`,
      `<form ACTION={url} />`,
      `<button formaction={url} />`,
      `<svg><use xlinkhref={url} /></svg>`,
    ])("should check %s ignoring the case of the name", (expr) => {
      expect(() => compile(expr)(ctx)).toThrow(URL_ERROR);
    });

    it("should not allow javascript: URLs", () => {
      const ctx2 = { x: `javascript: alert(1)`, y: "some?value=1" };
      expect(() =>
        compile(`<a href="javaScript: alert(1)">Test</a>`)(ctx2),
      ).toThrow(URL_ERROR);
      // JSX string attributes don't process escapes: use an expression
      expect(() =>
        compile(`<a href={"\\t\\x00javascript: alert(1)"}>Test</a>`)(ctx2),
      ).toThrow(URL_ERROR);
      expect(() =>
        compile(`<a href="some?value=1">Test</a>`)(ctx2),
      ).not.toThrow();
      expect(() => compile(`<a href={x}>Test</a>`)(ctx2)).toThrow(URL_ERROR);
      expect(() =>
        compile(`<a href={y}>Test</a> | <a href=""></a>`)(ctx2),
      ).not.toThrow();
    });
  });

  // Elements that run scripts, load resources into the page or change how
  // it resolves URLs, written directly or rendered by a component (#2001)
  describe("blocked elements", () => {
    const ctx = { Box: (p: any) => <div {...p} /> };
    it.each([
      `<script src="https://example.com/x.js" />`,
      `<script async src="https://example.com/x.js" />`,
      `<base href="https://example.com/" />`,
      `<meta httpEquiv="refresh" content="0;url=https://example.com" />`,
      `<link rel="stylesheet" href="https://example.com/x.css" />`,
      `<object data="https://example.com/x" />`,
      `<embed src="https://example.com/x" />`,
      `<frame src="https://example.com/x" />`,
      `<Box as="script" />`,
      `<Box as="SCRIPT" />`,
      `<Box component="base" />`,
      `<Box as={React.memo('script')} />`,
      `(() => { const S = React.memo('script'); return <S /> })()`,
      `(() => { const S = { ...React.memo(Box), type: 'script' }; return <S /> })()`,
    ])("should block %s", (expr) => {
      expectBlocked(compile, expr, ctx);
    });

    it("should not provide React.lazy", () => {
      expect(compile(`typeof React.lazy`)({})).toBe("undefined");
    });
  });

  // React sets the props of custom elements (a tag with a hyphen) as DOM
  // properties or as attributes whatever their name, without its own checks
  describe("custom elements", () => {
    const ctx = { Box: ({ as: Tag = "div", ...p }: any) => <Tag {...p} /> };
    const CUSTOM_ERROR = /Custom element '<[\w-]+>' is not allowed/;

    it.each([
      // an attribute of any case becomes an inline event handler
      `<x-y ONCLICK=${SET_CANARY}>x</x-y>`,
      `<x-y {...{ ONCLICK: ${SET_CANARY} }}>x</x-y>`,
      `<x-y {...{ Onfocus: ${SET_CANARY} }} autofocus tabIndex={0}>x</x-y>`,
      // a DOM property: replaces the element with this HTML on update
      `<x-y outerHTML={html}>x</x-y>`,
      `<x-y {...{ outerHTML: html }}>x</x-y>`,
      // whatever the props, and however the tag is given
      `<x-y />`,
      `<my-widget-2 class="x" />`,
      `<font-face />`,
      `<Box as="x-y" ONCLICK=${SET_CANARY} />`,
      `<Box component="x-y" outerHTML={html} />`,
      `<Box as={React.memo('x-y')} />`,
      `(() => { const T = React.memo('x-y'); return <T outerHTML={html} /> })()`,
      `(() => { const T = { ...React.memo(Box), type: 'x-y' }; return <T /> })()`,
    ])("should block %s", (expr) => {
      expect(() => compile(expr)({ ...ctx, html: XSS })).toThrow(CUSTOM_ERROR);
      expect(canary()).toBeUndefined();
    });

    it("should allow hyphens in attributes and class names", () => {
      const expr = `<Box as="section" className="some-class" data-some-id="1" aria-label="some-label" />`;
      const { container } = render(compile(expr)(ctx));
      const section = container.querySelector("section.some-class");
      expect(section?.getAttribute("data-some-id")).toBe("1");
      expect(section?.getAttribute("aria-label")).toBe("some-label");
    });
  });

  // Attributes running HTML or setting other attributes, and URL attributes
  // passed in spread props (#2001)
  describe("other attributes", () => {
    const URL_ERROR = /javascript: URLs are not allowed/;
    it.each([
      [`<iframe srcDoc="<script>parent.x = 1</script>" />`, NOT_ALLOWED],
      [`<iframe srcdoc="<b>x</b>" />`, NOT_ALLOWED],
      [`<iframe {...{ srcDoc: '<b>x</b>' }} />`, NOT_ALLOWED],
      [
        `<svg><set attributeName="href" to="javascript:alert(1)" /></svg>`,
        URL_ERROR,
      ],
      [
        `<svg><animate attributeName="href" values="#a;javascript:alert(1)" /></svg>`,
        URL_ERROR,
      ],
      [
        `<svg><animate attributeName="href" from="javascript:alert(1)" to="#a" /></svg>`,
        URL_ERROR,
      ],
      [
        `<svg><animate attributeName="href" by="javascript:alert(1)" /></svg>`,
        URL_ERROR,
      ],
      [`<a {...{ href: 'javascript:alert(1)' }}>x</a>`, URL_ERROR],
      [`<a {...{ HREF: 'javascript:alert(1)' }}>x</a>`, URL_ERROR],
      [`<svg><set attributeName="onmouseover" to="x" /></svg>`, NOT_ALLOWED],
      [
        `<svg><animate attributeName=" ONclick" values="x" /></svg>`,
        NOT_ALLOWED,
      ],
    ])("should block %s", (expr, error) => {
      expect(() => compile(expr)({})).toThrow(error);
    });

    it("should allow other animations", () => {
      const expr = `<svg><animate attributeName="opacity" values="0;1" dur="1s" /></svg>`;
      expect(() => compile(expr)({})).not.toThrow();
    });
  });

  // React writes attribute values as text: an array or an object with a
  // `toString` must be checked as the text it gives, and give it only once
  describe("attribute values that are not strings", () => {
    const URL_ERROR = /javascript: URLs are not allowed/;
    const JS = `'javascript:${CANARY}=1'`;
    const Box = ({ as: Tag = "div", ...p }: any) => <Tag {...p} />;
    const Link = (p: any) => <a {...p} />;
    const ctx = { Box, Link };

    it.each([
      // React doesn't check the URL attributes written in another case
      [`<a {...{ HREF: [${JS}] }}>x</a>`, URL_ERROR],
      [`<a {...{ HREF: { toString: () => ${JS} } }}>x</a>`, URL_ERROR],
      [`<form {...{ ACTION: [${JS}] }} />`, URL_ERROR],
      [`<button {...{ formaction: [${JS}] }} />`, URL_ERROR],
      [`<a href={[${JS}]}>x</a>`, URL_ERROR],
      [`<a href={{ toString: () => ${JS} }}>x</a>`, URL_ERROR],
      [`<iframe src={[${JS}]} />`, URL_ERROR],
      // also through a component
      [`<Link {...{ HREF: [${JS}] }}>x</Link>`, URL_ERROR],
      [`<Box as="a" {...{ HREF: [${JS}] }}>x</Box>`, URL_ERROR],
      [`<Box as="a" href={[${JS}]}>x</Box>`, URL_ERROR],
      // SVG animation values
      [`<svg><animate attributeName="href" to={[${JS}]} /></svg>`, URL_ERROR],
      [
        `<svg><set attributeName="href" to={{ toString: () => ${JS} }} /></svg>`,
        URL_ERROR,
      ],
      [
        `<svg><animate attributeName="href" values={['#a;' + ${JS}]} /></svg>`,
        URL_ERROR,
      ],
      [
        `<svg><animate attributeName="href" from={[${JS}]} to="#a" /></svg>`,
        URL_ERROR,
      ],
      [`<svg><animate attributeName="href" by={[${JS}]} /></svg>`, URL_ERROR],
      [
        `<svg><Box as="animate" attributeName="href" to={[${JS}]} /></svg>`,
        URL_ERROR,
      ],
      [
        `<svg><Box to={[${JS}]} attributeName="href" component="set" /></svg>`,
        URL_ERROR,
      ],
      [
        `(() => { const A = React.memo('animate'); return <svg><A attributeName="href" to={[${JS}]} /></svg> })()`,
        URL_ERROR,
      ],
      [
        `<svg><Box as={React.memo('set')} attributeName="href" to={[${JS}]} /></svg>`,
        URL_ERROR,
      ],
      [`<svg><set attributeName={['onclick']} to="x" /></svg>`, NOT_ALLOWED],
      [
        `<svg><Box as="set" attributeName={{ toString: () => 'onclick' }} to="x" /></svg>`,
        NOT_ALLOWED,
      ],
    ])("should block %s", (expr, error) => {
      expect(() => compile(expr)(ctx)).toThrow(error);
    });

    // an object giving a safe text when checked, then another one
    it.each([
      [`<a className="t" href={url}>x</a>`, "href"],
      [`<a className="t" {...{ HREF: url }}>x</a>`, "href"],
      [`<Link className="t" {...{ HREF: url }}>x</Link>`, "href"],
      [
        `<svg><animate className="t" attributeName="href" to={url} /></svg>`,
        "to",
      ],
      [
        `<svg><Box as="set" className="t" attributeName="href" to={url} /></svg>`,
        "to",
      ],
    ])("should convert the value once in %s", (expr, attribute) => {
      const changing = `(() => {
        let reads = 0;
        const url = { toString: () => (reads++ ? ${JS} : '#safe') };
        return ${expr};
      })()`;
      const { container } = render(compile(changing)(ctx));
      expect(container.querySelector(".t")?.getAttribute(attribute)).toBe(
        "#safe",
      );
    });

    it("should keep the arrays and objects given to components", () => {
      let props: any;
      const Range = (p: any) => {
        props = p;
        return null;
      };
      const expr = `<Range values={[1, 2]} from={{ day: 1 }} to={date} by={[3]} attributeName={['x']} />`;
      const date = new Date(0);
      // read-only, like the components the application gives to templates
      render(compile(expr)({ Range: readOnly(Range), date }));
      expect(Array.isArray(props.values)).toBe(true);
      expect([...props.values]).toEqual([1, 2]);
      expect(props.from.day).toBe(1);
      expect(props.to).toBe(date);
      expect([...props.by]).toEqual([3]);
      expect([...props.attributeName]).toEqual(["x"]);
    });

    it("should keep other values of attributes", () => {
      const expr = `<svg><animate className="t" attributeName="opacity" from={0} to={1} dur="1s" /><a className="u" href={undefined} /></svg>`;
      const { container } = render(compile(expr)({}));
      expect(container.querySelector(".t")?.getAttribute("from")).toBe("0");
      expect(container.querySelector(".t")?.getAttribute("to")).toBe("1");
      expect(container.querySelector(".u")?.hasAttribute("href")).toBe(false);
    });
  });

  // HTML passed to `dangerouslySetInnerHTML` is sanitized with DOMPurify
  // (5d7255436d): the rendered DOM must not keep event handler attributes or
  // scripts.
  describe("dangerouslySetInnerHTML", () => {
    const ctx = {
      html: XSS,
      markup: { __html: XSS },
      Box: (p: any) => <div {...p} />,
    };
    it.each([
      `<div dangerouslySetInnerHTML={{ __html: '${XSS}' }} />`,
      `<div dangerouslySetInnerHTML={{ __html: html }} />`,
      `<div dangerouslySetInnerHTML={markup} />`,
      `<div dangerouslySetInnerHTML={(() => markup)()} />`,
      `<Box dangerouslySetInnerHTML={{ __html: html }} />`,
      `<div>{[1].map(() => <span dangerouslySetInnerHTML={{ __html: html }} />)}</div>`,
      // Spread props are checked too (#2001)
      `<div {...{ dangerouslySetInnerHTML: { __html: html } }} />`,
      `<div {...{ dangerouslySetInnerHTML: markup }} />`,
      `<Box {...{ dangerouslySetInnerHTML: markup }} />`,
      // A getter can't return other HTML once checked
      `(() => { let i = 0; return <div dangerouslySetInnerHTML={{ get __html() { return i++ ? html : 'x' } }} /> })()`,
    ])("should sanitize %s", (expr) => {
      expectNoInjectedHtml(compile(expr)(ctx));
    });

    it("should sanitize `dangerouslySetInnerHTML`", async () => {
      const ctx2 = {
        value: `
        <div>
        <a href="javascript: console.log(1)">Test</a>
        <button onclick="javascript: alert(1)">Test</button>
        <img src="some.png" onerror="javascript: console.log(1)" alt="some.png">
        <img srcset="some.png 1x, some.png 2x" sizes="(max-width: 320px) 280px">
        </div>`
          .replace(/\n/g, "")
          .replace(/\s*</g, "<"),
      };

      const fn = compile(
        `<div data-testid="inner-html" dangerouslySetInnerHTML={{__html: value}}></div>`,
      );
      const Comp = () => fn(ctx2);

      render(<Comp />);

      const div = await waitFor(() => screen.getByTestId("inner-html"));
      expect(div).toBeDefined();
      expect(div.innerHTML).not.toContain("javascript");
      expect(div.innerHTML).not.toContain("onerror");
    });
  });

  // Event handlers and refs receive proxies: templates can read values and call
  // a few safe methods (`focus`, `select`, ...) but can't reach the document,
  // the DOM tree or the native event.
  describe("events and refs", () => {
    it("should trap the event", () => {
      const ctx: any = {};
      const el = compile(`
      <button onClick={e => {
        e.preventDefault();
        native = e.nativeEvent;
        doc = e.target.ownerDocument;
        html = e.target.innerHTML;
        parent = e.currentTarget.parentNode;
        attr = e.target.setAttribute;
        value = e.target.value;
        type = e.type;
      }}>x</button>`)(ctx);
      const target = document.createElement("input");
      target.value = "typed";
      let prevented = false;
      el.props.onClick({
        type: "click",
        nativeEvent: new Event("click"),
        target,
        currentTarget: target,
        preventDefault: () => (prevented = true),
      });
      expect(prevented).toBe(true);
      expect(ctx.native).toBeUndefined();
      expect(ctx.doc).toBeUndefined();
      expect(ctx.html).toBeUndefined();
      expect(ctx.parent).toBeUndefined();
      expect(ctx.attr).toBeUndefined();
      expect(ctx.value).toBe("typed");
      expect(ctx.type).toBe("click");
    });

    // Only values are exposed, not the window or DOM nodes (#2001)
    it("should only expose event values", () => {
      const ctx: any = {};
      const el = compile(`
      <button onClick={e => {
        view = e.view;
        touches = e.touches;
        path = e.composedPath;
        related = e.relatedTarget;
        key = e.key;
        x = e.clientX;
        hasView = 'view' in e;
      }}>x</button>`)(ctx);
      const related = document.createElement("div");
      el.props.onClick({
        view: window,
        touches: [{ target: related }],
        composedPath: () => [related],
        relatedTarget: related,
        key: "a",
        clientX: 3,
        preventDefault: () => {},
      });
      expect(ctx.view).toBeUndefined();
      expect(ctx.touches).toBeUndefined();
      expect(ctx.path).toBeUndefined();
      expect(ctx.related).not.toBe(related);
      expect(ctx.related.ownerDocument).toBeUndefined();
      expect(ctx.key).toBe("a");
      expect(ctx.x).toBe(3);
      expect(ctx.hasView).toBe(false);
    });

    // Components also call their callbacks with data, e.g. DataParams calls
    // `onChange({ ...values, [name]: value })`
    it("should pass callback data to handlers", () => {
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp
        onChange={values => { partner = values.partner; keys = Object.keys(values); }}
        onSelect={records => { count = records.length; first = records.map(r => r.id)[0]; }}
        onData={data => { native = data.nativeEvent; node = data.target; }}
      />`)(ctx);
      const handlers = el.props;
      handlers.onChange({ partner: { id: 1 }, name: "x" });
      handlers.onSelect([{ id: 5 }, { id: 6 }]);
      const node = document.createElement("div");
      handlers.onData({ nativeEvent: new Event("click"), target: node });
      expect(ctx.partner).toEqual({ id: 1 });
      expect(ctx.keys).toEqual(["partner", "name"]);
      expect(ctx.count).toBe(2);
      expect(ctx.first).toBe(5);
      expect(ctx.native).toBeUndefined();
      expect(ctx.node).not.toBe(node);
      expect(ctx.node.ownerDocument).toBeUndefined();
    });

    it("should pass every callback argument, each one trapped", () => {
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp onSelect={(value, record, e) => {
        first = value;
        name = record.name;
        native = record.nativeEvent;
        view = e.view;
        key = e.key;
      }} />`)(ctx);
      el.props.onSelect(
        1,
        { name: "x", nativeEvent: new Event("click") },
        { view: window, key: "a", preventDefault: () => {} },
      );
      expect(ctx.first).toBe(1);
      expect(ctx.name).toBe("x");
      expect(ctx.native).toBeUndefined();
      expect(ctx.view).toBeUndefined();
      expect(ctx.key).toBe("a");
    });

    // Methods returning their receiver must not give the unwrapped data
    it("should not unwrap callback data", () => {
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp
        onData={d => {
          doc = d.valueOf().target?.ownerDocument;
          native = d.valueOf().nativeEvent;
          viaEntries = Object.fromEntries(Object.entries(d)).nativeEvent;
        }}
        onList={l => { reversed = l.reverse().nativeEvent; mapped = l.map(x => x * 2); }}
        onNode={n => { nodeDoc = n.ownerDocument; nodeValue = n.value; }}
        onDate={d => { time = d.getTime(); }}
        onEvent={e => { eventValue = typeof e.valueOf; }}
      />`)(ctx);
      el.props.onData({
        nativeEvent: new Event("click"),
        target: document.createElement("div"),
      });
      const list: any = [1, 2];
      list.nativeEvent = new Event("click");
      el.props.onList(list);
      const input = document.createElement("input");
      input.value = "v";
      el.props.onNode(input);
      el.props.onDate(new Date(5));
      el.props.onEvent({ preventDefault: () => {} });
      expect(ctx.doc).toBeUndefined();
      expect(ctx.native).toBeUndefined();
      expect(ctx.viaEntries).toBeUndefined();
      expect(ctx.reversed).toBeUndefined();
      expect(ctx.mapped).toEqual([4, 2]);
      expect(ctx.nodeDoc).toBeUndefined();
      expect(ctx.nodeValue).toBe("v");
      expect(ctx.time).toBe(5);
      expect(ctx.eventValue).toBe("undefined");
    });

    // Templates are untrusted: no route may give them a DOM node or window,
    // whatever the components pass to their callbacks
    it("should trap callback data at any depth", () => {
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp
        onList={l => { listDoc = l[0].ownerDocument; listValue = l[0].value; }}
        onNested={d => { nestedDoc = d.detail.el.ownerDocument; win = d.detail.view; }}
        onFrozen={d => { frozenDoc = d.items[0].ownerDocument; frozenName = d.name; }}
        onMethod={d => { methodDoc = d.getNode().ownerDocument; }}
      />`)(ctx);
      const input = document.createElement("input");
      input.value = "v";
      el.props.onList([input]);
      el.props.onNested({ detail: { el: input, view: window } });
      el.props.onFrozen(
        Object.freeze({ name: "x", items: Object.freeze([input]) }),
      );
      el.props.onMethod({ getNode: () => input });
      expect(ctx.listDoc).toBeUndefined();
      expect(ctx.listValue).toBe("v");
      expect(ctx.nestedDoc).toBeUndefined();
      expectUndefined(ctx.win);
      expect(ctx.frozenDoc).toBeUndefined();
      expect(ctx.frozenName).toBe("x");
      expect(ctx.methodDoc).toBeUndefined();
    });

    it("should trap every function prop and function children", () => {
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp
        render={d => { renderDoc = d.node.ownerDocument; }}
        handleClick={n => { clickDoc = n.ownerDocument; }}
      >
        {n => { childDoc = n.ownerDocument; }}
      </Comp>`)(ctx);
      const node = document.createElement("div");
      el.props.render({ node });
      el.props.handleClick(node);
      el.props.children(node);
      expect(ctx.renderDoc).toBeUndefined();
      expect(ctx.clickDoc).toBeUndefined();
      expect(ctx.childDoc).toBeUndefined();
    });

    it("should trap the props of template components rendered by the application", () => {
      // An application component rendering the component it is given, with
      // its own props
      const Host = readOnly(({ as: As }: any) => (
        <As node={document.body} nodeRef={{ current: document.body }} />
      ));
      const Fwd = readOnly(({ inner: Inner }: any) => (
        <Inner ref={{ current: document.body }} />
      ));
      const ctx: any = { Host, Fwd };
      const node = compile(`
      const Inner = p => { doc = p.node.ownerDocument; refDoc = p.nodeRef.current.ownerDocument; return null; };
      const Ref = React.forwardRef((p, ref) => { fwdDoc = ref.current.ownerDocument; return null; });
      <>
        <Host as={Inner} />
        <Fwd inner={Ref} />
      </>`)(ctx);
      render(<div>{node}</div>);
      expect(ctx.doc).toBeUndefined();
      expect(ctx.refDoc).toBeUndefined();
      expect(ctx.fwdDoc).toBeUndefined();
    });

    it("should trap the callbacks given to the application in objects and arrays", () => {
      const run = (arg: any) =>
        (Array.isArray(arg) ? arg[0] : arg.onNode)(document.body);
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp
        options={{ onNode: n => { propDoc = n.ownerDocument; } }}
        onData={d => {
          d.run({ onNode: n => { objectDoc = n.ownerDocument; } });
          d.run([n => { arrayDoc = n.ownerDocument; }]);
        }}
      />`)(ctx);
      el.props.onData({ run });
      run(el.props.options);
      expect(ctx.objectDoc).toBeUndefined();
      expect(ctx.arrayDoc).toBeUndefined();
      expect(ctx.propDoc).toBeUndefined();
    });

    it("should give the application its own values back", () => {
      const key = {};
      const items = [{ id: 1 }, { id: 2 }];
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp onData={d => {
        same = d.echo(d.item) === d.item && d.node === d.node && d.echo === d.echo;
        found = d.map.get(d.key);
        has = d.set.has(d.key);
        d.items.reverse();
      }} />`)(ctx);
      el.props.onData({
        item: {},
        node: document.body,
        echo: (v: any) => v,
        key,
        map: new Map([[key, 7]]),
        set: new Set([key]),
        items,
      });
      expect(ctx.same).toBe(true);
      expect(ctx.found).toBe(7);
      expect(ctx.has).toBe(true);
      // the application's array holds its own objects, not proxies
      expect(items[0]).toEqual({ id: 2 });
      expect(Object.getPrototypeOf(items[0])).toBe(Object.prototype);
      expect(items[0]).not.toHaveProperty("nativeEvent");
    });

    it("should only let templates change the values of DOM nodes", () => {
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp onNode={n => {
        n.value = "changed";
        try { n.onclick = () => 1; } catch (e) { click = e.name; }
        try { n.innerHTML = "<b>x</b>"; } catch (e) { html = e.name; }
      }} />`)(ctx);
      const input = document.createElement("input");
      el.props.onNode(input);
      expect(input.value).toBe("changed");
      expect(input.onclick).toBeNull();
      expect(input.innerHTML).toBe("");
      expect(ctx.click).toBe("TypeError");
      expect(ctx.html).toBe("TypeError");
    });

    it("should trap the values of events", () => {
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp onSelected={e => { type = e.type; detailDoc = e.detail.node.ownerDocument; }} />`)(
        ctx,
      );
      const node = document.createElement("div");
      el.props.onSelected(new CustomEvent("selected", { detail: { node } }));
      expect(ctx.type).toBe("selected");
      expect(ctx.detailDoc).toBeUndefined();
    });

    it("should trap the elements given to callbacks", () => {
      const App = ({ node }: any) => <span>{String(Boolean(node))}</span>;
      const ctx: any = { Comp: () => null };
      const el = compile(`
      <Comp onItem={e => {
        propDoc = e.props.node.ownerDocument;
        rendered = e.type({ node: e.props.node });
        owner = e._owner;
      }} />`)(ctx);
      const node = document.createElement("div");
      el.props.onItem(<App node={node} />);
      expect(ctx.propDoc).toBeUndefined();
      expect(ctx.owner).toBeNull();
      // calling the component gives a protected element
      expect(() =>
        render(
          <div>
            {{ ...ctx.rendered, type: "iframe", props: { srcDoc: XSS } }}
          </div>,
        ),
      ).toThrow(/not valid as a React child/);
    });

    it("should render the application components as they are", () => {
      const seen: any[] = [];
      const App = readOnly(({ node }: any) => {
        seen.push(node);
        return <span data-testid="app">ok</span>;
      });
      const node = document.createElement("div");
      render(<div>{compile(`<App node={node} />`)({ App, node })}</div>);
      expect(screen.getByTestId("app")).toHaveTextContent("ok");
      // the template's own value, not a trapped one
      expect(seen[0]).toBe(node);
    });

    it("should trap refs", () => {
      const ctx: any = {};
      const el = compile(`
      const r = React.createRef();
      holder = r;
      <input ref={r} />`)(ctx);
      const node = document.createElement("input");
      node.value = "v";
      el.props.ref(node);
      expect(ctx.holder.current.value).toBe("v");
      expect(ctx.holder.current.ownerDocument).toBeUndefined();
      expect(ctx.holder.current.parentNode).toBeUndefined();
      expect(ctx.holder.current.innerHTML).toBeUndefined();
      expect(ctx.holder.current.insertAdjacentHTML).toBeUndefined();
    });

    it("should trap callback refs", () => {
      const ctx: any = {};
      const el = compile(`<input ref={n => { node = n; }} />`)(ctx);
      el.props.ref(document.createElement("input"));
      expect(ctx.node.ownerDocument).toBeUndefined();
    });

    it("should trap event handlers and refs in spread attributes", () => {
      const ctx: any = {};
      const el = compile(`
      const props = { onClick: e => { native = e.nativeEvent; }, ref: n => { node = n; } };
      <button {...props}>x</button>`)(ctx);
      el.props.onClick({ nativeEvent: new Event("click") });
      el.props.ref(document.createElement("button"));
      expect(ctx.native).toBeUndefined();
      expect(ctx.node.ownerDocument).toBeUndefined();
    });

    it("should trap access to dom elements", async () => {
      const ctx = {
        value: "",
        inputAttrs: {
          value: undefined,
          appendChild: undefined,
        },
        targetAttrs: {
          value: undefined,
          appendChild: undefined,
        },
      };

      const fn = compile(`
      const input = React.createRef();
      let button;

      const props = {
        onClick: (e) => {
          targetAttrs.appendChild = e.target.appendChild === undefined;
        },
        ref: (element => button = element)
      };

      function handleChange(e) {
        value = e.target.value;
        inputAttrs.value = input.current.value;
        inputAttrs.appendChild = input.current.appendChild === undefined;
        targetAttrs.value = e.target.value;
        targetAttrs.appendChild = e.target.appendChild === undefined;
      }
      <div>
        <input data-testid="input" type="text" ref={input} value={value} onChange={handleChange} />
        <button data-testid="button" type="button" {...props} {...{onChange: e => {}}}>Test</button>
      </div>
      `);

      render(<div>{fn(ctx)}</div>);

      const input = await waitFor(() => screen.getByTestId("input"));
      const button = await waitFor(() => screen.getByTestId("button"));

      expect(input).toBeDefined();
      expect(button).toBeDefined();

      fireEvent.change(input, {
        target: { value: "test", appendChild: () => {} },
      });

      fireEvent.click(button, {
        target: { appendChild: () => {} },
      });

      expect(ctx.value).toEqual("test");
      expect(ctx.value).toEqual(ctx.inputAttrs.value);
      expect(ctx.value).toEqual(ctx.targetAttrs.value);
      expect(ctx.inputAttrs.appendChild).toBeTruthy();
      expect(ctx.targetAttrs.appendChild).toBeTruthy();
    });
  });
});
