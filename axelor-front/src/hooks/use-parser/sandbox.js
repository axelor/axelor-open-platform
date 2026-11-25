import React from "react";

import { sanitize } from "@/utils/sanitize";

/**
 * Runtime side of the template sandbox.
 *
 * Compiled templates get `SafeReact` as `React`, which has no
 * `createElement` or `cloneElement`, and their JSX is compiled to
 * `__sandbox__.h`, which checks every element before creating it. So the
 * checks apply however the props were built (literal attributes, spread
 * objects, computed values).
 */

const { createElement, cloneElement, isValidElement, Children } = React;

// Elements that run scripts, load resources into the page or change how it
// resolves URLs. React 19 also moves some of them to the document `<head>`.
const BLOCKED_ELEMENTS = new Set([
  "base",
  "embed",
  "frame",
  "frameset",
  "link",
  "meta",
  "object",
  "script",
]);

// Attribute names are compared in lower case: the DOM ignores their case.
const BLOCKED_PROPS = new Set(["srcdoc"]);
const URL_PROPS = new Set([
  "action",
  "formaction",
  "href",
  "src",
  "xlinkhref",
  "xlink:href",
]);
// SVG animations can set any attribute, e.g.
// `<set attributeName="href" to="javascript:…" />`
const ANIMATION_PROPS = new Set(["by", "from", "to", "values"]);
// Browsers don't animate event handler attributes, block them anyway
const isEventAttribute = (value) =>
  typeof value === "string" && /^\s*on/i.test(value);
// Props naming the element a component renders, e.g. `<Box as="script" />`
const ELEMENT_TYPE_PROPS = new Set(["as", "component"]);

const JAVASCRIPT_URL =
  /^[\u0000-\u001F ]*j[\r\n\t]*a[\r\n\t]*v[\r\n\t]*a[\r\n\t]*s[\r\n\t]*c[\r\n\t]*r[\r\n\t]*i[\r\n\t]*p[\r\n\t]*t[\r\n\t]*:/i;

function checkURL(value) {
  if (typeof value === "string" && JAVASCRIPT_URL.test(value)) {
    throw new Error("javascript: URLs are not allowed.");
  }
  return value;
}

// React writes attribute values as text. An object (an array, an object with
// a `toString`) is converted here, once, so the text checked is the text
// written: it could give another one each time it is converted.
const toText = (value) =>
  value !== null && typeof value === "object" ? String(value) : value;

// React sets the props of custom elements (a tag with a hyphen) without the
// checks it has for other elements: as DOM properties when they exist
// (`outerHTML` replaces the element with unchecked HTML), else as attributes
// whatever their name (`ONCLICK="…"` gives an inline event handler).
const isCustomElement = (type) => type.includes("-");

// How to check a type, with the `memo()` results already checked this way:
// they are checked once, then frozen so their `type` can't change.
//
// - `customElements`: whether tags with a hyphen are allowed;
// - `component`: applied to the functions, also the ones in `memo()`.
const typeChecks = (checks = {}) => ({ ...checks, checked: new WeakMap() });

// The types of the application
const APP_TYPE = typeChecks();
// The tags of legacy templates: their attribute names are all lower case,
// so they can't name a property or a handler of a custom element
const LEGACY_TYPE = typeChecks({ customElements: true });

function checkType(type, checks = APP_TYPE) {
  if (typeof type === "string") {
    if (BLOCKED_ELEMENTS.has(type.toLowerCase())) {
      throw new Error(`Element '<${type}>' is not allowed.`);
    }
    if (!checks.customElements && isCustomElement(type)) {
      throw new Error(`Custom element '<${type}>' is not allowed.`);
    }
    return type;
  }
  if (typeof type === "function") {
    return checks.component ? checks.component(type) : type;
  }
  if (type === null || typeof type !== "object") return type;
  // `lazy()` resolves its type later, out of reach of the checks
  if ("_init" in type) {
    throw new Error("Lazy components are not allowed.");
  }
  // `memo()` renders its `type`
  if (!Object.prototype.hasOwnProperty.call(type, "type")) return type;
  let checked = checks.checked.get(type);
  if (checked === undefined) {
    const descriptors = Object.getOwnPropertyDescriptors(type);
    descriptors.type = {
      ...descriptors.type,
      value: checkType(type.type, checks),
    };
    delete descriptors.type.get;
    delete descriptors.type.set;
    checked = Object.freeze(
      Object.create(Object.getPrototypeOf(type), descriptors),
    );
    checks.checked.set(type, checked);
  }
  return checked;
}

// Whether React renders this checked type as a DOM element, writing its
// props as attributes: a tag name, also in `memo()`
const isHostType = (type) =>
  typeof type === "string" ||
  (type !== null &&
    typeof type === "object" &&
    Object.prototype.hasOwnProperty.call(type, "type") &&
    isHostType(type.type));

const ELEMENT_PROPS = new Set([
  "dir",
  "class",
  "style",
  "draggable",
  "value",
  "checked",
  "selected",
  "multiple",
  "cols",
  "placeholder",
  "clientTop",
  "clientLeft",
  "clientWidth",
  "clientHeight",
  "offsetTop",
  "offsetLeft",
  "offsetWidth",
  "offsetHeight",
  "scrollTop",
  "scrollLeft",
  "scrollWidth",
  "scrollHeight",
  "focus",
  "blur",
  "click",
  "select",
  "setRangeText",
  "setSelectionRange",
  "scrollIntoView",
]);

// Element fields templates can change: values only. Writing others (e.g.
// `innerHTML`, `onclick`) could run code outside the sandbox.
const WRITABLE_ELEMENT_PROPS = new Set([
  "value",
  "checked",
  "selected",
  "scrollTop",
  "scrollLeft",
]);

// The application values behind the proxies given to template code, so they
// are given back as they were (see `toApp`)
const appValues = new WeakMap();
// The template values behind the proxies given to the application
const templateValues = new WeakMap();

const REFUSE_CHANGES = {
  defineProperty: () => false,
  deleteProperty: () => false,
  setPrototypeOf: () => false,
};

const trappedElements = new WeakMap();

function trapElement(element) {
  if (element == null || typeof element !== "object") return element;
  let proxy = trappedElements.get(element);
  if (proxy !== undefined) return proxy;
  proxy = new Proxy(element, {
    ...REFUSE_CHANGES,
    has(target, name) {
      return ELEMENT_PROPS.has(name);
    },
    get(target, name) {
      const value = ELEMENT_PROPS.has(name)
        ? Reflect.get(target, name)
        : undefined;
      return typeof value === "function" ? value.bind(target) : value;
    },
    set(target, name, value) {
      return (
        WRITABLE_ELEMENT_PROPS.has(name) &&
        Reflect.set(target, name, toApp(value))
      );
    },
  });
  trappedElements.set(element, proxy);
  appValues.set(proxy, element);
  return proxy;
}

// Event fields templates can read: values only. Fields holding DOM nodes
// (`view`, `touches[].target`, `nativeEvent`, ...) are left out, except
// the targets below, which are wrapped.
const EVENT_PROPS = new Set([
  // Event
  "type",
  "bubbles",
  "cancelable",
  "defaultPrevented",
  "eventPhase",
  "isTrusted",
  "timeStamp",
  "preventDefault",
  "stopPropagation",
  "isDefaultPrevented",
  "isPropagationStopped",
  "persist",
  // Targets, wrapped
  "target",
  "currentTarget",
  "relatedTarget",
  // Keyboard
  "key",
  "code",
  "keyCode",
  "charCode",
  "which",
  "location",
  "repeat",
  "isComposing",
  "altKey",
  "ctrlKey",
  "metaKey",
  "shiftKey",
  "getModifierState",
  // Mouse, pointer and wheel
  "button",
  "buttons",
  "clientX",
  "clientY",
  "pageX",
  "pageY",
  "screenX",
  "screenY",
  "offsetX",
  "offsetY",
  "movementX",
  "movementY",
  "pointerId",
  "pointerType",
  "isPrimary",
  "pressure",
  "width",
  "height",
  "deltaX",
  "deltaY",
  "deltaZ",
  "deltaMode",
  // Input, composition and others
  "data",
  "inputType",
  "detail",
  "animationName",
  "propertyName",
  "elapsedTime",
  "pseudoElement",
]);

// DOM and React events. Components also call their callbacks with data
// (e.g. `onChange(values)`), which must stay readable.
const isEvent = (value) =>
  value instanceof Event || typeof value.preventDefault === "function";

// Duck-typed, so nodes and windows of other frames are recognized too
const isNode = (value) =>
  typeof value.nodeType === "number" && typeof value.nodeName === "string";
const isWindow = (value) => value.window === value;

const trappedEvents = new WeakMap();

function trapEventObject(event) {
  let proxy = trappedEvents.get(event);
  if (proxy !== undefined) return proxy;
  proxy = new Proxy(event, {
    ...REFUSE_CHANGES,
    has(target, name) {
      return EVENT_PROPS.has(name) && Reflect.has(target, name);
    },
    get(target, name) {
      if (!EVENT_PROPS.has(name)) return undefined;
      const value = Reflect.get(target, name);
      // values like `detail` or `data` can hold DOM nodes too
      return typeof value === "function" ? value.bind(target) : trapArg(value);
    },
    set: () => false,
  });
  trappedEvents.set(event, proxy);
  appValues.set(proxy, event);
  return proxy;
}

/**
 * Trap a value the application gives to template code (callback arguments,
 * props of template components, results of application functions), at any
 * depth: DOM nodes are wrapped, windows hidden, events reduced to their
 * values, elements protected, and objects and functions trapped in turn.
 * Template values the application gives back are given as they were.
 */
function trapArg(arg) {
  if (arg === null || (typeof arg !== "object" && typeof arg !== "function")) {
    return arg;
  }
  if (templateValues.has(arg)) return templateValues.get(arg);
  if (appValues.has(arg) || readOnlyValues.has(arg)) return arg;
  if (typeof arg === "function") return trapFunction(arg);
  if (isWindow(arg)) return undefined;
  if (isNode(arg)) return trapElement(arg);
  if (isValidElement(arg)) return protect(arg, true);
  if (isEvent(arg)) return trapEventObject(arg);
  return membrane(arg, true);
}

/**
 * The other way: a template value given to the application. The values the
 * template got from the application are given back as they were, and the
 * template functions, also in objects and arrays, get trapped arguments.
 *
 * Not only plain objects and arrays hold functions the application calls
 * (`toolbar.items[0].onClick(event)`): an instance of a class or a `Date`
 * given properties does too. So the objects a template made with `new` or
 * changed are wrapped as well (see `own`), and the ones that give other
 * values (promises, iterators). The other objects come from the application,
 * through the context, and are given back as they are.
 */
function toApp(value) {
  if (
    value === null ||
    (typeof value !== "object" && typeof value !== "function")
  ) {
    return value;
  }
  if (appValues.has(value)) return appValues.get(value);
  if (readOnlyValues.has(value)) return readOnlyTargets.get(value);
  if (templateValues.has(value)) return value;
  if (typeof value === "function") return trapCallback(value);
  // elements are checked when they are made (see `h`)
  if (isValidElement(value)) return value;
  if (isPlainData(value)) return membrane(value, false);
  if (isLeaf(value)) return value;
  if (templateObjects.has(value) || isContainer(value)) {
    return membrane(value, false);
  }
  return value;
}

// A template function the application calls: all its arguments are trapped
// (e.g. `onChange(value, record)`)
const trappedCallbacks = new WeakMap();

function trapEvent(handler) {
  let trapped = trappedCallbacks.get(handler);
  if (trapped === undefined) {
    trapped = (...args) => toApp(handler(...args.map(trapArg)));
    trappedCallbacks.set(handler, trapped);
    templateValues.set(trapped, handler);
  }
  return trapped;
}

// An application function the template calls: its result is trapped, and
// its arguments are given to the application (see `toApp`)
const trappedFunctions = new WeakMap();

function trapFunction(fn, thisArg) {
  // kept per function and receiver, so a trapped value keeps its identity
  let byReceiver = trappedFunctions.get(fn);
  if (byReceiver === undefined) {
    byReceiver = new Map();
    trappedFunctions.set(fn, byReceiver);
  }
  let trapped = byReceiver.get(thisArg);
  if (trapped === undefined) {
    trapped = (...args) => trapArg(Reflect.apply(fn, thisArg, args.map(toApp)));
    byReceiver.set(thisArg, trapped);
    appValues.set(trapped, fn);
  }
  return trapped;
}

const isPlainData = (value) => {
  if (Array.isArray(value)) return true;
  const proto = Object.getPrototypeOf(value);
  return proto === Object.prototype || proto === null;
};

// The objects template code made with `new` or changed, which can hold its
// functions: the compiled code tells about them (see `own` and `checkWrite`).
const templateObjects = new WeakSet();

function own(value) {
  if (value !== null && typeof value === "object") templateObjects.add(value);
  return value;
}

// Values that give other values: what a promise resolves to, what an
// iterator or a generator yields
const isContainer = (value) =>
  typeof value.then === "function" || typeof value.next === "function";

// Built-in values that hold no other value: dates, regular expressions and
// binary data. The application gets them as they are, as its code and the
// browser need the real ones (`new Date(date)`, `Intl` formats).
const LEAF_PROTOTYPES = new Set(
  [
    ...[Date, RegExp, ArrayBuffer, DataView],
    ...[Int8Array, Uint8Array, Uint8ClampedArray, Int16Array, Uint16Array],
    ...[Int32Array, Uint32Array, Float32Array, Float64Array],
    ...[BigInt64Array, BigUint64Array],
  ].map((type) => type.prototype),
);

// Only the ones a template gave nothing: not a subclass, which can have
// methods, and no property holding an object or a function
function isLeaf(value) {
  if (!LEAF_PROTOTYPES.has(Reflect.getPrototypeOf(value))) return false;
  return Reflect.ownKeys(value).every((name) => {
    const descriptor = Reflect.getOwnPropertyDescriptor(value, name);
    const type = typeof descriptor.value;
    return (
      !descriptor.get &&
      !descriptor.set &&
      type !== "function" &&
      (type !== "object" || descriptor.value === null)
    );
  });
}

// A function of a template object that is not plain (an instance of a class,
// a `Map`, a promise...), read by the application. It is called on the
// object, as methods need it (`map.get(key)`, `promise.then(...)`), with
// trapped arguments, and its result is given to the application.
const trappedMethods = new WeakMap();

function trapMethod(method, object) {
  if (appValues.has(method)) return appValues.get(method);
  if (readOnlyValues.has(method)) return readOnlyTargets.get(method);
  if (templateValues.has(method)) return method;
  let byObject = trappedMethods.get(method);
  if (byObject === undefined) {
    byObject = new WeakMap();
    trappedMethods.set(method, byObject);
  }
  let trapped = byObject.get(object);
  if (trapped === undefined) {
    trapped = (...args) =>
      toApp(Reflect.apply(method, object, args.map(trapArg)));
    byObject.set(object, trapped);
    templateValues.set(trapped, method);
  }
  return trapped;
}

const membranes = [new WeakMap(), new WeakMap()];

/**
 * An object crossing the sandbox: given to template code (`inward`), its
 * values are trapped (`trapArg`); given to the application, its values are
 * given back (`toApp`). Values written through it go the other way.
 *
 * The proxy has an empty copy as its target, so it can return other values
 * for the properties of frozen objects too.
 */
function membrane(data, inward) {
  const cache = membranes[inward ? 0 : 1];
  let proxy = cache.get(data);
  if (proxy !== undefined) return proxy;

  const read = inward ? trapArg : toApp;
  const write = inward ? toApp : trapArg;

  // Methods of arrays and plain objects run on the proxy, so they read and
  // write through it; the ones of other objects (dates...) need their
  // target.
  const plain = isPlainData(data);
  const get = (name) => {
    if (inward && name === "nativeEvent") return undefined;
    const value = Reflect.get(data, name, plain ? proxy : data);
    if (typeof value !== "function") return read(value);
    if (plain && !Object.prototype.hasOwnProperty.call(data, name)) {
      return value;
    }
    if (inward) return trapFunction(value, data);
    return plain ? trapCallback(value) : trapMethod(value, data);
  };

  const shadow = Array.isArray(data)
    ? []
    : Object.create(Object.getPrototypeOf(data));
  const keys = () =>
    Reflect.ownKeys(data).filter((k) => !inward || k !== "nativeEvent");
  const describe = (name) => {
    if (inward && name === "nativeEvent") return undefined;
    const descriptor = Reflect.getOwnPropertyDescriptor(data, name);
    if (descriptor === undefined) return undefined;
    // the `length` of the target array is non-configurable and writable,
    // it must be reported so
    if (Array.isArray(data) && name === "length") {
      return { ...descriptor, writable: true };
    }
    return {
      value: get(name),
      writable: true,
      enumerable: descriptor.enumerable,
      configurable: true,
    };
  };

  // Once frozen (React freezes `style` objects in development), the proxy
  // serves a snapshot of the values, copied to its target.
  let sealed = false;
  const traps = {
    get: (_, name) => get(name),
    has: (_, name) =>
      (!inward || name !== "nativeEvent") && Reflect.has(data, name),
    ownKeys: () => keys(),
    getOwnPropertyDescriptor: (_, name) => describe(name),
    set: (_, name, value) => Reflect.set(data, name, write(value)),
    deleteProperty: (_, name) => Reflect.deleteProperty(data, name),
    defineProperty: () => false,
  };
  const handler = Object.fromEntries(
    Object.entries(traps).map(([name, trap]) => [
      name,
      (target, ...args) =>
        sealed ? Reflect[name](target, ...args) : trap(target, ...args),
    ]),
  );

  proxy = new Proxy(shadow, {
    ...handler,
    preventExtensions(target) {
      if (!sealed) {
        for (const name of keys()) {
          Reflect.defineProperty(target, name, describe(name));
        }
        sealed = true;
      }
      return Reflect.preventExtensions(target);
    },
    setPrototypeOf: () => false,
  });
  cache.set(data, proxy);
  (inward ? appValues : templateValues).set(proxy, data);
  return proxy;
}

function trapRef(ref) {
  return typeof ref === "function"
    ? (element) => ref(trapElement(element))
    : (element) => {
        ref.current = element ? trapElement(element) : null;
        return ref;
      };
}

function sanitizeMarkup(markup) {
  if (markup == null) return markup;
  // Read once: a getter could return checked HTML first and other HTML later
  const html = markup.__html;
  return { __html: html ? sanitize(String(html)) : html };
}

// Checks of the attributes, for template and legacy template elements.
//
// `text`: whether the element is a DOM element (see `isHostType`). The
// animation attributes are then text; else they are props of a component
// (`values`, `to`...), which can be arrays or objects. URLs are always text.
function checkAttribute(name, value, text = true) {
  const key = name.toLowerCase();
  if (BLOCKED_PROPS.has(key)) {
    throw new Error(`Attribute '${name}' is not allowed.`);
  }
  if (URL_PROPS.has(key)) return checkURL(toText(value));
  if (ANIMATION_PROPS.has(key)) {
    if (text) value = toText(value);
    if (typeof value === "string") value.split(";").forEach(checkURL);
    return value;
  }
  if (key === "attributename") {
    if (text) value = toText(value);
    if (isEventAttribute(value)) {
      throw new Error(`Animating '${value}' is not allowed.`);
    }
    return value;
  }
  if (ELEMENT_TYPE_PROPS.has(key)) return checkType(value);
  if (name === "dangerouslySetInnerHTML") return sanitizeMarkup(value);
  return value;
}

// Template functions given to the application (event handlers, `render`
// props, function children, components...) get trapped arguments. The
// application's own functions, e.g. a component passed as a prop, are left
// as they are.
//
// Class components are refused: React calls their methods on the instance,
// from which the DOM can be reached, and a method can be a function that
// returns it (`getSnapshotBeforeUpdate = ({}).valueOf`). Templates can't use
// `this`, so they can't read the props or the state of a class anyway.
const trapCallback = (value) => {
  if (typeof value !== "function") return value;
  if (readOnlyValues.has(value) || templateValues.has(value)) return value;
  if (value.prototype?.isReactComponent) {
    throw new Error("Class components are not allowed.");
  }
  return trapEvent(value);
};

// The types of templates: their functions are trapped, also in `memo()`
const TEMPLATE_TYPE = typeChecks({ component: trapCallback });

// The type of an element of a template. The application components it got
// read-only are rendered as they are: only template code calling them gets
// trapped values. Template components get trapped props.
function elementType(type) {
  if (readOnlyValues.has(type)) return checkType(readOnlyTargets.get(type));
  return checkType(type, TEMPLATE_TYPE);
}

// Template props: the callbacks and refs are trapped too
function checkProp(name, value, text) {
  if (name === "ref") return value == null ? value : trapRef(value);
  if (ELEMENT_TYPE_PROPS.has(name.toLowerCase())) return elementType(value);
  if (typeof value === "function") return trapCallback(value);
  return checkAttribute(name, value, text);
}

// Props of components: they can also call the callbacks in objects and
// arrays (e.g. `options={{ onSelect }}`)
function checkComponentProp(name, value, text) {
  const checked = checkProp(name, value, text);
  if (
    name === "ref" ||
    name === "children" ||
    ELEMENT_TYPE_PROPS.has(name.toLowerCase())
  ) {
    return checked;
  }
  return toApp(checked);
}

function checkProps(props, check, type) {
  if (props == null) return props;
  // Copy the props, reading each once, so the element gets checked values
  const checked = {};
  // First the props naming the element a component renders: with a tag
  // name, the other props are attributes of a DOM element too
  let text = isHostType(type);
  const others = [];
  for (const name of Object.keys(props)) {
    if (ELEMENT_TYPE_PROPS.has(name.toLowerCase())) {
      checked[name] = check(name, props[name], text);
      text = text || isHostType(checked[name]);
    } else {
      others.push(name);
    }
  }
  for (const name of others) {
    checked[name] = check(name, props[name], text);
  }
  return checked;
}

/**
 * Check an element of a legacy template like the JSX ones, except for its
 * event handlers, which are not template code, and for custom elements,
 * which are allowed (see `checkType`).
 *
 * @returns the checked type and props
 */
export function checkElement(type, props) {
  const checkedType = checkType(type, LEGACY_TYPE);
  return [checkedType, checkProps(props, checkAttribute, checkedType)];
}

const readOnlyProxies = new WeakMap();
const readOnlyValues = new WeakSet();
// the values behind the read-only proxies
const readOnlyTargets = new WeakMap();

const READ_ONLY = {
  get(target, name, receiver) {
    const value = Reflect.get(target, name, receiver);
    // a proxy must return non-writable, non-configurable values as they are
    const descriptor = Reflect.getOwnPropertyDescriptor(target, name);
    if (descriptor && !descriptor.configurable && !descriptor.writable) {
      return value;
    }
    return readOnly(value);
  },
  // The results are trapped: e.g. a component called directly (`Link(props)`)
  // returns elements made outside the checks, which must be protected so a
  // template can't copy them with other props
  apply(target, thisArg, args) {
    return trapArg(Reflect.apply(target, toApp(thisArg), args.map(toApp)));
  },
  // `new Link(props)` calls the component too, and gives what it returns
  construct(target, args) {
    return trapArg(Reflect.construct(target, args.map(toApp)));
  },
  set: () => false,
  defineProperty: () => false,
  deleteProperty: () => false,
  setPrototypeOf: () => false,
};

/**
 * A read-only view of a shared application object (`$dialogs`, the
 * components of React templates...), so a template can't replace its
 * members for the whole application.
 */
export function readOnly(value) {
  if (
    value === null ||
    (typeof value !== "object" && typeof value !== "function")
  ) {
    return value;
  }
  let proxy = readOnlyProxies.get(value);
  if (proxy === undefined) {
    proxy = new Proxy(value, READ_ONLY);
    readOnlyProxies.set(value, proxy);
    readOnlyValues.add(proxy);
    readOnlyTargets.set(proxy, value);
  }
  return proxy;
}

const protectedElements = new WeakSet();

// Protect the elements of an array, keeping the array if none changed
function protectArray(array) {
  const result = array.map((value) => protect(value));
  return result.some((value, i) => value !== array[i]) ? result : array;
}

// Development fields of React elements: `_owner` is a fiber, from which the
// DOM nodes can be reached
const ELEMENT_DEBUG_FIELDS = ["_owner", "_debugStack", "_debugTask"];

const dataDescriptor = (descriptor, value) => {
  const { get, set, ...rest } = descriptor;
  return { ...rest, value, writable: false };
};

// React recognizes elements by their `$$typeof`. Make it non-enumerable on
// the elements templates get, so copying one (`{ ...el, props }`,
// `Object.entries`) gives a plain object, not an element with other props.
// Freeze it, so its props can't change after the checks. The elements in its
// props (`children`, ...) are protected too: an element made by a component
// can hold elements made outside the checks.
//
// With `trap`, for elements the application gives to template code, the
// props are trapped (they can hold DOM nodes) and so is the type (calling an
// application component gives elements made outside the checks).
function protect(value, trap = false) {
  if (Array.isArray(value)) return protectArray(value);
  if (!isValidElement(value) || protectedElements.has(value)) return value;
  const props = {};
  for (const [name, prop] of Object.entries(value.props)) {
    props[name] = trap ? trapArg(prop) : protect(prop);
  }
  const descriptors = Object.getOwnPropertyDescriptors(value);
  descriptors.$$typeof = { ...descriptors.$$typeof, enumerable: false };
  descriptors.props = dataDescriptor(descriptors.props, Object.freeze(props));
  if (trap && typeof value.type !== "string") {
    descriptors.type = dataDescriptor(descriptors.type, readOnly(value.type));
  }
  for (const name of ELEMENT_DEBUG_FIELDS) {
    if (descriptors[name]) {
      descriptors[name] = dataDescriptor(descriptors[name], null);
    }
  }
  const element = Object.freeze(
    Object.create(Object.getPrototypeOf(value), descriptors),
  );
  protectedElements.add(element);
  return element;
}

function h(type, props, ...children) {
  const checkedType = elementType(type);
  return protect(
    createElement(
      checkedType,
      checkProps(
        props,
        typeof type === "string" ? checkProp : checkComponentProp,
        checkedType,
      ),
      ...children.map(trapCallback),
    ),
  );
}

const SafeChildren = Object.freeze({
  ...Children,
  map: (...args) => protect(Children.map(...args)),
  toArray: (...args) => protect(Children.toArray(...args)),
});

// The `React` templates get: no element factories, no internals, and
// `memo` checks the type it wraps.
const SafeReact = Object.freeze(
  Object.fromEntries(
    Object.entries(React)
      .filter(
        ([name]) =>
          !name.startsWith("_") &&
          !["createElement", "cloneElement", "lazy"].includes(name),
      )
      .map(([name, value]) => {
        if (name === "Children") return [name, SafeChildren];
        if (name === "memo") {
          return [
            name,
            (type, compare) =>
              React.memo(elementType(type), compare && trapCallback(compare)),
          ];
        }
        // the application calls `render` with its props and ref
        if (name === "forwardRef") {
          return [name, (render) => React.forwardRef(trapCallback(render))];
        }
        return [name, value];
      }),
  ),
);

// The built-ins of JS: the template gets the ones of the application
// (`Array`, `({}).toString`...), so it must not change them. A template
// could replace `Array.isArray`, or give `({}).toString` its own `call`, and
// get the values the application calls them with.
//
// They can't all be listed: some are only reached by calling others (the
// result of `new Intl.Segmenter().segment(text)` has its own prototype), and
// browsers add new ones. So `checkWrite` refuses:
//
// - the functions that are native code, which all built-in functions are,
//   listed here or not;
// - the objects collected here, for the built-ins that are not functions
//   (`Math`, `JSON`, the prototypes): the ones of the globals below, plus
//   the globals the template compiler leaves to templates (`addBuiltins`).

// The globals of JS itself, without the ones of a page (`document`...).
//
// They are the properties of the global object in the ECMAScript
// specification ("The Global Object": its functions, its constructors,
// `Atomics`, `JSON`, `Math` and `Reflect`, plus `escape` and `unescape` of
// its annex B), and `Intl` of the internationalization specification
// (ECMA-402). A JS engine lists the ones it has, in a context without a page:
//
//   node -p 'require("vm").runInNewContext(
//     "Object.getOwnPropertyNames(globalThis)")'
//
// which gives all these names but `Temporal` (in Chrome and Firefox, not in
// Node yet). It also gives the values `undefined`, `NaN` and `Infinity`, and
// `globalThis` and `console`, left out: they are not built-ins to collect.
// `WebAssembly` is not ECMAScript, but engines have it. The parser tests
// compare this list with the one of the engine they run on.
const BUILTIN_NAMES = [
  ...["Object", "Function", "Array", "Number", "Boolean", "String", "Symbol"],
  ...["BigInt", "Math", "JSON", "Reflect", "Proxy", "Promise", "Date"],
  ...["RegExp", "Map", "Set", "WeakMap", "WeakSet", "WeakRef", "Intl"],
  ...["FinalizationRegistry", "Iterator", "Atomics", "ArrayBuffer"],
  ...["SharedArrayBuffer", "DataView", "Int8Array", "Uint8Array"],
  ...["Uint8ClampedArray", "Int16Array", "Uint16Array", "Int32Array"],
  ...["Uint32Array", "Float16Array", "Float32Array", "Float64Array"],
  ...["BigInt64Array", "BigUint64Array", "Error", "AggregateError"],
  ...["EvalError", "RangeError", "ReferenceError", "SyntaxError", "TypeError"],
  ...["URIError", "parseInt", "parseFloat", "isNaN", "isFinite", "eval"],
  ...["decodeURI", "decodeURIComponent", "encodeURI", "encodeURIComponent"],
  ...["escape", "unescape", "Temporal", "SuppressedError", "DisposableStack"],
  ...["AsyncDisposableStack", "WebAssembly"],
];

// Values whose prototype is a built-in no global gives: collecting the
// globals doesn't find it, only a value that has it.
//
// These prototypes are the "well-known intrinsic objects" of the ECMAScript
// specification that are not reachable from a global (named `%...%` below),
// and the two of `Intl.Segmenter` in ECMA-402. The list was checked in Chrome
// and Firefox by calling the methods of values of each built-in type and
// looking for prototypes not collected. It is not a proof: `checkWrite` also
// refuses native functions for the ones that would be missing.
const BUILTIN_SAMPLES = [
  // %ArrayIteratorPrototype%
  () => [][Symbol.iterator](),
  // %StringIteratorPrototype%
  () => ""[Symbol.iterator](),
  // %MapIteratorPrototype%
  () => new Map()[Symbol.iterator](),
  // %SetIteratorPrototype%
  () => new Set()[Symbol.iterator](),
  // %RegExpStringIteratorPrototype%
  () => "".matchAll(/x/g),
  // %IteratorHelperPrototype%
  () => [].values().map((x) => x),
  // %WrapForValidIteratorPrototype%
  () => Iterator.from({ next: () => ({ done: true }) }),
  // %SegmentsPrototype%
  () => new Intl.Segmenter().segment(""),
  // %SegmentIteratorPrototype%
  () => new Intl.Segmenter().segment("")[Symbol.iterator](),
  // %GeneratorFunction.prototype%, which gives %GeneratorFunction% and the
  // prototype of generators
  () => function* () {},
  // %AsyncFunction.prototype%, which gives %AsyncFunction%
  () => async function () {},
  // %AsyncGeneratorFunction.prototype%, which gives %AsyncGeneratorFunction%
  // and the prototypes of async generators and async iterators
  () => async function* () {},
];

const builtins = new WeakSet();

// A built-in, with all it gives: its prototype, its members, their accessors
function addBuiltin(value) {
  if (value === null) return;
  if (typeof value !== "object" && typeof value !== "function") return;
  // `globalThis` holds the application too
  if (value === globalThis || builtins.has(value)) return;
  builtins.add(value);
  addBuiltin(Reflect.getPrototypeOf(value));
  for (const key of Reflect.ownKeys(value)) {
    const descriptor = Reflect.getOwnPropertyDescriptor(value, key);
    addBuiltin(descriptor.value);
    addBuiltin(descriptor.get);
    addBuiltin(descriptor.set);
  }
}

/**
 * Add the globals with these names to the built-ins templates can't change.
 *
 * The template compiler gives the names it doesn't resolve to the context.
 */
export function addBuiltins(names) {
  for (const name of names) {
    addBuiltin(globalThis[name]);
  }
}

addBuiltins(BUILTIN_NAMES);
for (const sample of BUILTIN_SAMPLES) {
  try {
    // the sample itself is new: only its prototype is shared
    addBuiltin(Reflect.getPrototypeOf(sample()));
  } catch {
    // not in this browser
  }
}

const functionToString = Function.prototype.toString;
const NATIVE_CODE = /\{\s*\[native code\]\s*\}\s*$/;

// All built-in functions are native code, and so are the ones `bind` gives
const isNative = (value) =>
  NATIVE_CODE.test(Reflect.apply(functionToString, value, []));

// Called with the object of every assignment, update or `delete` of a
// template (`object.name = value`)
function checkWrite(object) {
  const type = typeof object;
  if (
    (type === "object" && builtins.has(object)) ||
    (type === "function" && (builtins.has(object) || isNative(object)))
  ) {
    throw new Error("Changing a built-in is not allowed.");
  }
  // changed by the template: it can now hold its functions
  return own(object);
}

const checkedBases = new WeakMap();

// Called with the base class of every class of a template. The fields of
// the class are defined on what the base constructs, so it must not be a
// built-in: `function Base() { return Array }`.
function checkBase(base) {
  if (typeof base !== "function" || builtins.has(base)) return base;
  let checked = checkedBases.get(base);
  if (checked === undefined) {
    checked = new Proxy(base, {
      construct: (target, args, newTarget) =>
        checkWrite(Reflect.construct(target, args, newTarget)),
    });
    checkedBases.set(base, checked);
  }
  return checked;
}

function checkReactAccess(value) {
  if (value === createElement) {
    throw new Error("Access to 'React.createElement' is not allowed.");
  }
  if (value === cloneElement) {
    throw new Error("Access to 'React.cloneElement' is not allowed.");
  }
}

/** Passed to compiled templates as `__sandbox__` */
export const sandbox = Object.freeze({
  h,
  React: SafeReact,
  checkReactAccess,
  checkWrite,
  checkBase,
  own,
});
