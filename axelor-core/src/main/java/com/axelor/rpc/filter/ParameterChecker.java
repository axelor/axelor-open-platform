/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.rpc.filter;

import com.axelor.auth.db.User;
import com.axelor.db.JPA;
import com.axelor.db.Model;
import com.axelor.db.mapper.Mapper;
import com.axelor.meta.MetaStore;
import com.axelor.meta.db.MetaJsonRecord;
import com.axelor.script.ScriptBindings;
import com.google.common.base.Splitter;
import com.google.common.primitives.Ints;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.hibernate.metamodel.model.domain.ManagedDomainType;

/**
 * Checks what a domain's named parameters would read when bound from {@code _domainContext},
 * without binding them or loading any record.
 *
 * <p>Follows each parameter path ({@code :a$b$c}) on model metadata and custom field definitions,
 * matching {@link com.axelor.rpc.Context}, {@link com.axelor.rpc.JsonContext}, and {@link
 * com.axelor.db.QueryBinder#bind}, and applies {@link DomainChecker}'s field and model rules at
 * every step.
 *
 * <p>A context has a record behind it only when its {@code _model} names a model, which {@link
 * ScriptBindings} then builds the {@link com.axelor.rpc.Context} on. Without a {@code _model}, with
 * one that isn't found, or with {@link ScriptBindings} itself, which the filter forms of charts and
 * search views send, what is read on the context is what the client sent, so there is nothing to
 * check. Any other class that isn't a {@link Model} is rejected.
 *
 * <p>Computed fields are checked through their direct {@link Mapper#getComputeDependencies}; reads
 * through another model aren't followed. Because the client controls a custom record's {@code
 * jsonModel}, custom fields on {@link MetaJsonRecord} are checked against every custom model that
 * defines that name.
 */
final class ParameterChecker {

  private static final String KEY_MODEL = "_model";
  private static final String KEY_PARENT = "_parent";
  private static final String KEY_PARENT_CONTEXT = "parentContext";
  private static final String KEY_JSON_ATTRS = "attrs";
  private static final String KEY_JSON_PREFIX = "$";

  /** Special variables of {@link com.axelor.script.ScriptBindings}. */
  private static final Set<String> SPECIAL_VARIABLES =
      Set.of(
          "__id__",
          "__ids__",
          "__this__",
          "__self__",
          "__user__",
          "__ref__",
          "__parent__",
          "__date__",
          "__time__",
          "__datetime__",
          "__config__");

  /** Intermediate value reached while tracing a parameter path. */
  private sealed interface Value {}

  /** A {@link com.axelor.rpc.Context} on a model, with the values the client sent for it. */
  private record ContextValue(Class<?> model, Map<?, ?> values) implements Value {}

  /** A record of a model, loaded or proxied. */
  private record RecordValue(Class<?> model) implements Value {}

  /** The custom fields of a record, stored in one of its JSON fields. */
  private record JsonValue(Class<?> model, String field) implements Value {}

  /** Aborts checking a parameter on its first violation. */
  private static final class Rejected extends RuntimeException {
    Rejected(String message) {
      super(message, null, false, false);
    }
  }

  /** The class the context is on, or null when {@code _model} is missing or isn't found. */
  private final Class<?> contextModel;

  private final Map<?, ?> context;
  private final boolean admin;

  private ParameterChecker(Map<?, ?> context, boolean admin) {
    this.context = context == null ? Map.of() : context;
    // as ScriptBindings does. Criteria#createQuery builds a context on the searched model when
    // there is no _model, but Query#bind only keeps its values: no record is loaded from it
    this.contextModel = this.context.get(KEY_MODEL) instanceof String name ? findClass(name) : null;
    this.admin = admin;
  }

  /**
   * Returns violations for the given parameter names, and rejects a context class that is neither a
   * {@link Model} nor {@link ScriptBindings} even with no parameters (since {@link
   * com.axelor.rpc.Criteria#createQuery} still builds a context for it).
   */
  static List<String> violations(Collection<String> names, Map<?, ?> context, boolean admin) {
    var checker = new ParameterChecker(context, admin);
    var violations = new LinkedHashSet<String>();
    try {
      checkContext(checker.contextModel);
    } catch (Rejected e) {
      violations.add(e.getMessage());
    }
    for (var name : names) {
      if (name == null || Ints.tryParse(name) != null) {
        continue;
      }
      try {
        checker.check(name);
      } catch (Rejected e) {
        violations.add(e.getMessage());
      }
    }
    return List.copyOf(violations);
  }

  /** Follows a parameter step by step, as {@link com.axelor.db.QueryBinder#bind} reads it. */
  private void check(String name) {
    // mirrors QueryBinder: $ after a word char splits steps; leading $ names a JSON field
    var steps =
        name.indexOf('$', 1) < 0
            ? List.of(name)
            : Splitter.on('.').splitToList(name.replaceAll("(?<=\\w)\\$", "."));
    Set<Value> values = new LinkedHashSet<>(variable(steps.getFirst()));
    for (var step : steps.subList(1, steps.size())) {
      var next = new LinkedHashSet<Value>();
      for (var value : values) {
        next.addAll(read(value, step));
      }
      values = next;
    }
  }

  /** What a variable of the bindings is: a field of the context, or a special variable. */
  private List<Value> variable(String name) {
    // ScriptBindings checks the context before special variables
    if (!SPECIAL_VARIABLES.contains(name) || context.containsKey(name)) {
      return readContext(new ContextValue(contextModel, context), name);
    }
    return switch (name) {
      case "__user__" -> List.of(new RecordValue(User.class));
      case "__this__", "__self__" ->
          contextModel == null ? List.of() : List.of(new RecordValue(checkModel(contextModel)));
      case "__parent__" -> parent(context);
      case "__ref__" -> reference();
      case "__config__" -> throw new Rejected("variable __config__ can't be used");
      default -> List.of();
    };
  }

  private List<Value> read(Value value, String name) {
    return switch (value) {
      case ContextValue c -> readContext(c, name);
      case RecordValue r -> readRecord(r, name);
      case JsonValue j -> readJson(j, name);
    };
  }

  /** Reads a name on a context, as {@link com.axelor.rpc.Context#get} does. */
  private List<Value> readContext(ContextValue value, String name) {
    if (KEY_PARENT_CONTEXT.equals(name)) {
      return parent(value.values());
    }
    var model = checkContext(value.model());
    if (isValuesOnly(model)) {
      // no record to read the name on: it is a value the client sent
      return List.of();
    }
    var mapper = Mapper.of(model);
    // Context reads "name" on MetaJsonRecord from its custom fields, not its column
    if (mapper.getProperty(name) != null
        && !(MetaJsonRecord.class.isAssignableFrom(model) && "name".equals(name))) {
      return readRecord(new RecordValue(model), name);
    }
    if (name.startsWith(KEY_JSON_PREFIX)) {
      var property = mapper.getProperty(name.substring(KEY_JSON_PREFIX.length()));
      if (property != null && property.isJson()) {
        checkField(model, property.getName());
        return List.of(new JsonValue(model, property.getName()));
      }
    }
    // custom field or client-supplied value
    return readJson(new JsonValue(model, KEY_JSON_ATTRS), name);
  }

  /**
   * Reads a field on a record. The field may be one of a model extending the record's, as the
   * record may be one of them.
   */
  private List<Value> readRecord(RecordValue value, String name) {
    var next = new ArrayList<Value>();
    var found = false;
    for (var model : declaringModels(value.model(), name)) {
      checkField(model, name);
      var mapper = Mapper.of(model);
      var property = mapper.getProperty(name);
      if (property == null) {
        continue;
      }
      found = true;
      if (property.isVirtual()) {
        for (var dependency : mapper.getComputeDependencies(property)) {
          checkField(model, dependency);
        }
      }
      if (property.getTarget() != null) {
        next.add(new RecordValue(property.getTarget()));
      }
    }
    if (!found) {
      // a context proxy also reads its record's custom fields
      return readJson(new JsonValue(value.model(), KEY_JSON_ATTRS), name);
    }
    return next;
  }

  /** Reads a custom field, as {@link com.axelor.rpc.JsonContext#get} does. */
  private List<Value> readJson(JsonValue value, String name) {
    var next = new ArrayList<Value>();
    for (var field : jsonFields(value, name)) {
      // reading a custom field also reads the JSON field holding it
      checkField(value.model(), value.field());
      next.addAll(target(field));
    }
    return next;
  }

  /** The custom fields a name may be on a JSON field of a record. */
  private static List<Map<String, Object>> jsonFields(JsonValue value, String name) {
    if (MetaJsonRecord.class.isAssignableFrom(value.model())) {
      return JPA
          .em()
          .createQuery(
              "SELECT DISTINCT f.jsonModel.name FROM MetaJsonField f WHERE f.name = :name",
              String.class)
          .setParameter("name", name)
          .getResultList()
          .stream()
          .map(jsonModel -> jsonField(MetaStore.findJsonFields(jsonModel), name))
          .filter(Objects::nonNull)
          .toList();
    }
    var field = jsonField(MetaStore.findJsonFields(value.model().getName(), value.field()), name);
    return field == null ? List.of() : List.of(field);
  }

  /** The custom field of that name among the custom fields of a model, if any. */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> jsonField(Map<String, Object> fields, String name) {
    return fields != null && fields.get(name) instanceof Map<?, ?> field
        ? (Map<String, Object>) field
        : null;
  }

  /** What a custom field gives, as {@link com.axelor.rpc.JsonContext#get} does. */
  private static List<Value> target(Map<String, Object> field) {
    return switch (field.get("type") instanceof String type ? type : "") {
      case "many-to-one", "one-to-many", "many-to-many" -> {
        var target = field.get("target") instanceof String name ? findClass(name) : null;
        yield target == null ? List.of() : List.of(new RecordValue(checkModel(target)));
      }
      case "json-many-to-one", "json-one-to-many", "json-many-to-many" ->
          List.of(new RecordValue(MetaJsonRecord.class));
      default -> List.of();
    };
  }

  /** The parent context, as {@link com.axelor.rpc.Context#getParent} makes it. */
  private List<Value> parent(Map<?, ?> values) {
    if (values.get(KEY_PARENT) instanceof Map<?, ?> parent
        && parent.get(KEY_MODEL) instanceof String name) {
      var model = findClass(name);
      return model == null ? List.of() : List.of(new ContextValue(checkContext(model), parent));
    }
    return List.of();
  }

  /** The first record a search context names, as {@code __ref__} gets it. */
  private List<Value> reference() {
    if (context.get("_searchContext") instanceof Map<?, ?> search
        && search.get("_results") instanceof List<?> results
        && !results.isEmpty()
        && results.getFirst() instanceof Map<?, ?> result
        && result.get("model") instanceof String name) {
      var model = findClass(name);
      return model == null ? List.of() : List.of(new RecordValue(checkModel(model)));
    }
    return List.of();
  }

  private void checkField(Class<?> model, String name) {
    if (DomainChecker.isSecret(model, name)) {
      throw new Rejected("field " + model.getSimpleName() + "." + name + " can't be used");
    }
    if (!admin && !"id".equals(name) && DomainChecker.isRestricted(model)) {
      throw new Rejected("model " + model.getSimpleName() + " can't be used");
    }
  }

  /**
   * Whether a context on this class only holds the values the client sent: it is on no class, or on
   * {@link ScriptBindings}, the class the filter forms of charts and search views are on.
   */
  private static boolean isValuesOnly(Class<?> type) {
    return type == null || type == ScriptBindings.class;
  }

  /** Rejects the classes a context can't be on: all but models and {@link ScriptBindings}. */
  private static Class<?> checkContext(Class<?> type) {
    return isValuesOnly(type) ? type : checkModel(type);
  }

  /** Rejects non-Model classes, which binding would instantiate. */
  private static Class<?> checkModel(Class<?> type) {
    if (!Model.class.isAssignableFrom(type)) {
      throw new Rejected("model " + type.getSimpleName() + " can't be used");
    }
    return type;
  }

  /** Models declaring {@code name} on {@code model}, or {@code model} if not a JPA entity. */
  private static List<Class<?>> declaringModels(Class<?> model, String name) {
    ManagedDomainType<?> type;
    try {
      type = (ManagedDomainType<?>) JPA.em().getMetamodel().managedType(model);
    } catch (IllegalArgumentException e) {
      return List.of(model);
    }
    return DomainChecker.declaringModels(type, name);
  }

  /** Loads a class by name without initializing it. */
  private static Class<?> findClass(String name) {
    try {
      return Class.forName(name, false, ParameterChecker.class.getClassLoader());
    } catch (ClassNotFoundException | LinkageError e) {
      return null;
    }
  }
}
