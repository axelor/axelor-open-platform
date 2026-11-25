/* eslint-disable no-new-func */
import * as Babel from "@babel/standalone";
import { addBuiltins, sandbox } from "./sandbox";

// The names Babel counts as bound in any program: `ScopeTransformer` leaves
// them to templates, as the globals of the application.
const GLOBALS = Babel.packages.traverse.Scope.globals;
addBuiltins(GLOBALS);

const blockedList = [
  "eval",
  "Function",
  "Reflect",
  "Proxy",
  "Object",
  "globalThis",
  "window",
  "self",
  "document",
  "__proto__",
  "prototype",
  "constructor",
  // gives `Symbol.for(...)`, needed to forge React elements
  "Symbol",
  // the runtime checks passed to the compiled code (see sandbox.js)
  "__sandbox__",
];
const blockedProps = new Set([
  ...blockedList,
  // templates create elements with JSX only, which is checked at runtime
  "createElement",
  "cloneElement",
  // React's brand for elements and component types
  "$$typeof",
  // `({}).__lookupGetter__("__proto__")` is the `__proto__` getter, which
  // gives any prototype; the others define or read accessors the same way
  "__lookupGetter__",
  "__lookupSetter__",
  "__defineGetter__",
  "__defineSetter__",
]);

// Globals allowed as X.method() — only needed for names in blockedList
const allowedGlobals = new Map([
  ["Object", new Set(["entries", "keys", "values", "fromEntries"])],
]);

// Globals allowed as direct function calls (e.g. parseFloat("123"))
const allowedGlobalFunctions = new Set([
  "parseFloat",
  "parseInt",
  "isNaN",
  "isFinite",
  "Number",
  "String",
  "Boolean",
]);

function ScopeTransformer({ types: t, template }) {
  const helpers = [];

  function addHelper(file, name, tmpl, params) {
    if (file.declarations[name]) return file.declarations[name].id;
    const id = file.scope.generateUidIdentifier(name);
    const build = template(tmpl);
    const node = build({ ...params, name: id });
    file.declarations[name] = node;
    file.path.unshiftContainer("body", [node]);
    helpers.push(name);
    return id;
  }

  function validateFunction(file) {
    return addHelper(
      file,
      "checkFunction",
      `function %%name%%(obj, key) {
        const value = obj[key];
        if (value === Function
          || value === (async function(){}).constructor
          || value === (function*(){}).constructor
          || value === (async function*(){}).constructor
        ) throw new Error("Access to 'Function' is not allowed.");
        __sandbox__.checkReactAccess(value);
        return typeof value === "function" ? value.bind(obj) : value;
      }`,
    );
  }

  function validateOptionalFunction(file) {
    return addHelper(
      file,
      "checkOptionalFunction",
      `function %%name%%(obj, key) {
        if (obj == null) return undefined;
        return %%checkFunction%%(obj, key);
      }`,
      {
        checkFunction: validateFunction(file),
      },
    );
  }

  function validateProperty(file) {
    return addHelper(
      file,
      "checkProperty",
      `function %%name%%(key) {
        const blocked = ${JSON.stringify(Array.from(blockedProps))};
        if (typeof key === 'symbol') {
          throw new Error("Access to symbol properties is not allowed.");
        }
        const value = key == null ? key : String(key);
        if (typeof value === 'string' && blocked.includes(value)) {
          throw new Error("Access to '" + key + "' is not allowed.");
        }
        // Return the normalized key so coercion happens once and cannot mutate later.
        return value;
      }`,
    );
  }

  let ctx;

  const visited = new WeakSet();
  const isVisited = (v) => {
    if (visited.has(v)) return true;
    visited.add(v);
  };

  const jsxMemberObject = Symbol();
  const isReact = (node) => t.isIdentifier(node) && node.name === "React";

  // Whether the identifier at `path` declares a name (`let x`, a parameter)
  function isDeclaration(path) {
    const { node } = path;
    for (let scope = path.scope; scope; scope = scope.parent) {
      const binding = scope.getOwnBinding(node.name);
      if (binding) return binding.identifier === node;
    }
    return false;
  }

  // Where `name` resolves when `path` uses it: "template" when the template
  // declares it, "global" for a JS built-in, else nothing (the context).
  // Babel puts the declarations of a function body (or a catch block) in the
  // same scope as its parameters, but at runtime a parameter only sees the
  // other parameters and the outer scopes.
  function resolve(path, name) {
    for (let scope = path.scope; scope; scope = scope.parent) {
      const binding = scope.getOwnBinding(name);
      if (!binding) continue;
      const owner = scope.path;
      const params = owner.isFunction()
        ? owner.get("params")
        : owner.isCatchClause()
          ? [owner.get("param")]
          : [];
      const inParams = params.some(
        (param) => param.node && (path === param || path.isDescendant(param)),
      );
      const isParam =
        binding.kind === "local" || // function or class name
        params.some(
          (param) =>
            param.node &&
            t.getBindingIdentifiers(param.node)[name] === binding.identifier,
        );
      if (inParams && !isParam) continue;
      return "template";
    }
    // JS built-ins (`Math`, `JSON`, ...), which Babel counts as bound
    return path.scope.getProgramParent().hasBinding(name) ? "global" : null;
  }

  const isBound = (path, name) => resolve(path, name) !== null;

  // Whether the member or name at `path` is written to: assigned, updated,
  // deleted, or a target of a destructuring assignment or of a `for` loop
  function isWriteTarget(path) {
    const { node, parentPath: parent } = path;
    if (parent.isAssignmentExpression({ left: node })) return true;
    if (parent.isUpdateExpression()) return true;
    if (parent.isUnaryExpression({ operator: "delete" })) return true;
    if (parent.isForXStatement({ left: node })) return true;
    if (parent.isArrayPattern() || parent.isRestElement()) return true;
    if (parent.isAssignmentPattern({ left: node })) return true;
    return (
      parent.isObjectProperty({ value: node }) &&
      parent.parentPath.isObjectPattern()
    );
  }

  // `__sandbox__.<name>(...args)`, a runtime check (see sandbox.js)
  function sandboxCall(name, args) {
    const callee = t.memberExpression(
      t.identifier("__sandbox__"),
      t.identifier(name),
    );
    isVisited(callee);
    return t.callExpression(callee, args);
  }

  function handleMemberExpression(path, state, isOptional) {
    const { node } = path;
    if (isVisited(node)) return;
    const originalProperty = node.property;
    const makeMember = isOptional
      ? (obj, prop, computed) =>
          t.optionalMemberExpression(obj, prop, computed, true)
      : (obj, prop, computed) => t.memberExpression(obj, prop, computed);

    const isAllowedGlobalAccess = (() => {
      if (!t.isIdentifier(node.object) || node.computed) return false;
      if (!t.isIdentifier(node.property)) return false;
      const methods = allowedGlobals.get(node.object.name);
      if (methods === undefined) return false;
      return methods === null || methods.has(node.property.name);
    })();

    const isWrite = isWriteTarget(path);
    const object =
      node.object.name &&
      !isReact(node.object) &&
      !isAllowedGlobalAccess &&
      !isBound(path, node.object.name)
        ? makeMember(ctx, node.object, false)
        : node.object;
    // the built-ins are shared with the application: no changes
    const obj = isWrite ? sandboxCall("checkWrite", [object]) : object;

    const name =
      t.isTemplateLiteral(node.property) && node.property.quasis.length === 1
        ? node.property.quasis[0].value.raw
        : node.property.name || node.property.value;

    if (blockedProps.has(name)) {
      throw path.buildCodeFrameError(`Access to '${name}' is not allowed.`);
    }

    if (node.computed) {
      node.property = t.callExpression(validateProperty(state.file), [
        originalProperty,
      ]);
    }

    const isConstructor = () => name === "constructor";
    const isStaticComputedProperty =
      t.isStringLiteral(originalProperty) ||
      t.isNumericLiteral(originalProperty) ||
      t.isBooleanLiteral(originalProperty) ||
      t.isNullLiteral(originalProperty) ||
      (t.isTemplateLiteral(originalProperty) &&
        originalProperty.expressions.length === 0);
    const isDynamicComputedProperty =
      node.computed && !isStaticComputedProperty;

    // check the values reached through dynamic keys
    if (
      !isWrite &&
      (isConstructor() ||
        (t.isTemplateLiteral(originalProperty) &&
          originalProperty.expressions.length) ||
        isDynamicComputedProperty)
    ) {
      const validator = isOptional
        ? validateOptionalFunction(state.file)
        : validateFunction(state.file);
      const replacement = t.callExpression(validator, [
        obj,
        t.isIdentifier(node.property) && !node.computed
          ? t.stringLiteral(node.property.name)
          : node.property,
      ]);
      isVisited(replacement);
      path.replaceWith(replacement);
    } else if (
      (node.loc || node.object[jsxMemberObject]) &&
      obj !== node.object
    ) {
      const replacement = makeMember(obj, node.property, node.computed);
      isVisited(replacement);
      path.replaceWith(replacement);
    }
  }

  return {
    visitor: {
      Program: {
        enter(path, state) {
          ctx = state.file.scope.generateUidIdentifier("ctx");
        },

        exit(path, state) {
          if (isVisited(this)) return;
          const { body } = path.node;
          const params = [
            ctx,
            t.identifier("React"),
            t.identifier("__sandbox__"),
          ];

          let lastIndex = -1;
          for (let i = body.length - 1; i >= 0; i--) {
            if (t.isEmptyStatement(body[i])) continue;
            if (t.isExpressionStatement(body[i])) {
              lastIndex = i;
              break;
            }
          }

          if (lastIndex > -1) {
            body[lastIndex] = t.returnStatement(body[lastIndex].expression);
          }

          path.stop();
          path.replaceWith(
            t.program([
              t.expressionStatement(
                t.arrowFunctionExpression(
                  params,
                  t.blockStatement(body, [
                    t.directive(t.directiveLiteral("use strict")),
                  ]),
                ),
              ),
            ]),
          );
        },
      },
      Identifier(path) {
        const { node, parent } = path;
        if (!node.loc) return;
        if (
          blockedList.includes(node.name) &&
          (parent.computed || parent.property !== node)
        ) {
          // Allow access to allowed global methods (e.g. Object.entries)
          const methods = allowedGlobals.get(node.name);
          const isAllowedAccess =
            methods !== undefined &&
            (t.isMemberExpression(parent) ||
              t.isOptionalMemberExpression(parent)) &&
            !parent.computed &&
            parent.object === node &&
            t.isIdentifier(parent.property) &&
            (methods === null || methods.has(parent.property.name));
          if (!isAllowedAccess) {
            throw path.buildCodeFrameError(
              `Access to '${node.name}' is not allowed.`,
            );
          }
        }

        if (isReact(node)) {
          // do not allow re-declaring `React`
          if (
            t.isDeclaration(parent) ||
            (t.isVariableDeclarator(parent) && parent.init !== node)
          ) {
            throw path.buildCodeFrameError(`Declaring 'React' is not allowed.`);
          }
          return;
        }

        if (t.isObjectProperty(parent) && parent.key === node) return;
        if (t.isMemberExpression(parent) && !parent.computed) return;
        if (t.isOptionalMemberExpression(parent) && !parent.computed) return;
        if (isDeclaration(path)) return;
        const resolved = resolve(path, node.name);
        if (resolved === "global" && isWriteTarget(path)) {
          throw path.buildCodeFrameError(
            `Assigning to '${node.name}' is not allowed.`,
          );
        }
        if (resolved) return;

        if (t.isPrivateName(parent)) return;
        // Names of members and labels, but not the values of class fields
        if (
          (t.isClassProperty(parent) ||
            t.isClassMethod(parent) ||
            t.isObjectMethod(parent)) &&
          parent.key === node &&
          !parent.computed
        ) {
          return;
        }
        if (
          (t.isLabeledStatement(parent) ||
            t.isBreakStatement(parent) ||
            t.isContinueStatement(parent)) &&
          parent.label === node
        ) {
          return;
        }

        // Don't rewrite allowed global functions (parseFloat, parseInt, etc.)
        if (allowedGlobalFunctions.has(node.name)) return;

        path.replaceWith(t.memberExpression(ctx, node));
      },
      ThisExpression(path) {
        throw path.buildCodeFrameError("Access to 'this' is not allowed.");
      },
      // `super.valueOf()` is `this`
      Super(path) {
        throw path.buildCodeFrameError("Access to 'super' is not allowed.");
      },
      // What a template makes with `new` can hold its functions like a plain
      // object does (the fields of a class): the sandbox wraps these objects
      // when the application gets them (see `own` in sandbox.js)
      NewExpression(path) {
        const { node } = path;
        if (!node.loc || isVisited(node)) return;
        path.replaceWith(sandboxCall("own", [node]));
      },
      // The fields of a class are defined on what its base class constructs,
      // which a function can choose: `function Base() { return Array }`
      Class(path) {
        const { node } = path;
        if (node.superClass && !isVisited(node)) {
          node.superClass = sandboxCall("checkBase", [node.superClass]);
        }
      },
      "ImportExpression|Import"(path) {
        throw path.buildCodeFrameError("Dynamic import() is not allowed.");
      },
      CallExpression(path) {
        if (path.node.callee.type === "Import") {
          throw path.buildCodeFrameError("Dynamic import() is not allowed.");
        }
      },
      ObjectProperty(path, state) {
        const { node } = path;
        // `{ "__proto__": value }` gives the object a prototype, like the
        // `__proto__` name, which is blocked
        if (
          t.isObjectExpression(path.parent) &&
          !node.computed &&
          t.isStringLiteral(node.key, { value: "__proto__" })
        ) {
          throw path.buildCodeFrameError(
            `Access to '__proto__' is not allowed.`,
          );
        }
        if (!t.isObjectPattern(path.parent)) return;
        let key;
        if (t.isIdentifier(node.key) && !node.computed) {
          key = node.key.name;
        } else if (t.isStringLiteral(node.key)) {
          key = node.key.value;
        } else if (
          t.isTemplateLiteral(node.key) &&
          node.key.quasis.length === 1 &&
          node.key.expressions.length === 0
        ) {
          key = node.key.quasis[0].value.raw;
        }
        if (key && blockedProps.has(key)) {
          throw path.buildCodeFrameError(`Access to '${key}' is not allowed.`);
        }
        // Wrap dynamic computed keys with runtime validation
        if (node.computed && !key) {
          node.key = t.callExpression(validateProperty(state.file), [node.key]);
        }
      },
      JSXMemberExpression(path, state) {
        const { node } = path;
        node.object[jsxMemberObject] = true;
      },
      FunctionDeclaration(path, state) {
        if (
          helpers.some((name) => state.file.declarations[name] === path.node)
        ) {
          path.skip();
        }
      },
      OptionalMemberExpression(path, state) {
        handleMemberExpression(path, state, true);
      },
      MemberExpression(path, state) {
        handleMemberExpression(path, state, false);
      },
    },
  };
}

function SafeTransformer({ types: t }) {
  return {
    visitor: {
      // Refused here too (see `ScopeTransformer`): `super?.x` doesn't parse
      Super(path) {
        throw path.buildCodeFrameError("Access to 'super' is not allowed.");
      },
      "OptionalCallExpression|OptionalMemberExpression"(path) {
        // don't transform optional chaining
        path.skip();
      },
      MemberExpression(path) {
        const { node, parent, container } = path;

        // don't transform left-hand side
        if (t.isAssignmentExpression(parent) && parent.left === node) {
          path.skip();
          return;
        }

        if (t.isMemberExpression(container) || t.isCallExpression(container)) {
          container.type = `Optional${container.type}`;
        }

        node.optional = true;
        node.type = `Optional${node.type}`;
      },
    },
  };
}

Babel.registerPlugin("ScopeTransformer", ScopeTransformer);

const defaultOptions = {
  sourceType: "script",
  presets: [
    [
      "env",
      {
        targets: {
          chrome: "88",
          edge: "88",
          firefox: "91",
          safari: "16",
        },
        exclude: ["proposal-optional-chaining"],
      },
    ],
    // JSX creates elements with the checked `h` (see sandbox.js)
    ["react", { pragma: "__sandbox__.h" }],
  ],
  plugins: ["ScopeTransformer"],
};

export function parse(text, options = {}) {
  const opts = Object.assign({}, defaultOptions, options);
  const code = Babel.transform(text, opts).code;
  const func = new Function(`return ${code}`)();
  const res = (context) => func(context, sandbox.React, sandbox);

  // store source and transform code for debug
  res.source = text;
  res.code = code;

  return res;
}

export function parseSafe(text, options = {}) {
  const safeOptions = {
    sourceType: "script",
    plugins: [SafeTransformer, "syntax-jsx"],
  };
  const code = Babel.transform(text, safeOptions).code;
  return parse(code, options);
}
