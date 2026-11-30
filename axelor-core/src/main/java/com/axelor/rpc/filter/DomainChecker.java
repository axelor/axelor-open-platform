/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.rpc.filter;

import com.axelor.auth.AuthUtils;
import com.axelor.db.JPA;
import com.axelor.db.Query;
import com.axelor.db.mapper.Mapper;
import com.axelor.db.mapper.Property;
import jakarta.persistence.Parameter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.hibernate.metamodel.model.domain.EntityDomainType;
import org.hibernate.metamodel.model.domain.ManagedDomainType;
import org.hibernate.metamodel.model.domain.PluralPersistentAttribute;
import org.hibernate.query.hql.spi.SqmQueryImplementor;
import org.hibernate.query.sqm.spi.BaseSemanticQueryWalker;
import org.hibernate.query.sqm.tree.domain.SqmBasicValuedSimplePath;
import org.hibernate.query.sqm.tree.domain.SqmCorrelation;
import org.hibernate.query.sqm.tree.domain.SqmEmbeddedValuedSimplePath;
import org.hibernate.query.sqm.tree.domain.SqmEntityValuedSimplePath;
import org.hibernate.query.sqm.tree.domain.SqmPath;
import org.hibernate.query.sqm.tree.domain.SqmPathWrapper;
import org.hibernate.query.sqm.tree.domain.SqmPluralPartJoin;
import org.hibernate.query.sqm.tree.domain.SqmPluralValuedSimplePath;
import org.hibernate.query.sqm.tree.domain.SqmPolymorphicRootDescriptor;
import org.hibernate.query.sqm.tree.domain.SqmTreatedPath;
import org.hibernate.query.sqm.tree.expression.SqmFunction;
import org.hibernate.query.sqm.tree.from.SqmAttributeJoin;
import org.hibernate.query.sqm.tree.from.SqmCrossJoin;
import org.hibernate.query.sqm.tree.from.SqmEntityJoin;
import org.hibernate.query.sqm.tree.from.SqmRoot;

/**
 * Checks the query built from what a client sent, its search criteria and domains, on the query
 * Hibernate resolves from it.
 *
 * <p>Checking the text isn't enough: once Hibernate has resolved the query, comments are gone,
 * quoted names are unquoted, {@code function('x', ...)} is a call to {@code x}, and every path,
 * join and subquery is tied to the model and field it reads. The query is rejected when it:
 *
 * <ul>
 *   <li>calls a function that isn't in {@link #ALLOWED_FUNCTIONS}, which rejects {@code sql()},
 *       {@code column()}, {@code function()}, quoted or schema-qualified names, and database
 *       functions such as {@code pg_sleep} or {@code query_to_xml};
 *   <li>reads a password or encrypted field, whoever the user is;
 *   <li>queries one of the {@link #RESTRICTED_ENTITIES} in a subquery or a join, or reads one of
 *       their fields other than {@code id} through a path; only the model being searched may be one
 *       of them, its permissions being checked as usual. An administrator, who can read every
 *       model, isn't held to this rule;
 *   <li>queries a type that isn't a single model, such as {@code com.axelor.db.Model};
 *   <li>has a named parameter whose binding would break the rules above or use a non-model class
 *       ({@link ParameterChecker}).
 * </ul>
 *
 * <p>A domain can't contain {@code DELETE}, {@code INSERT} or {@code UPDATE}: Hibernate doesn't
 * resolve them inside a condition, so they could only come as raw SQL, which the function rule
 * rejects.
 *
 * <p>Each domain must have passed {@link DomainValidator} before being joined to the others, as
 * {@link JPQLFilter#forDomain} does, so that the query reads it the way it was written.
 */
public final class DomainChecker {

  /** Functions a domain may call, by the name Hibernate resolves them to. */
  static final Set<String> ALLOWED_FUNCTIONS =
      Set.of(
          // numbers
          "abs",
          "ceiling",
          "exp",
          "floor",
          "greatest",
          "least",
          "ln",
          "log",
          "log10",
          "mod",
          "power",
          "round",
          "sign",
          "sqrt",
          "trunc",
          "truncate",
          // strings
          "ascii",
          "bit_length",
          "character_length",
          "chr",
          "concat",
          "initcap",
          "left",
          "length",
          "locate",
          "lower",
          "lpad",
          "ltrim",
          "octet_length",
          "overlay",
          "pad",
          "position",
          "repeat",
          "replace",
          "right",
          "rpad",
          "rtrim",
          "str",
          "substr",
          "substring",
          "translate",
          "trim",
          "upper",
          // dates and times
          "current_date",
          "current_instant",
          "current_time",
          "current_timestamp",
          "date_trunc",
          "extract",
          "format",
          "instant",
          "local_date",
          "local_datetime",
          "local_time",
          "offset_datetime",
          "timestampadd",
          "timestampdiff",
          "to_char",
          "to_date",
          "to_number",
          "to_timestamp",
          // conversions and conditions
          "cast",
          "coalesce",
          "ifnull",
          "nullif",
          // aggregates, in a subquery
          "avg",
          "count",
          "max",
          "min",
          "sum",
          // database functions Hibernate doesn't know, used in domains
          "date",
          "now",
          "unaccent",
          // JSON functions registered by the Axelor dialects, and the PostgreSQL function they
          // resolve to
          "json_extract",
          "json_extract_text",
          "json_extract_boolean",
          "json_extract_integer",
          "json_extract_long",
          "json_extract_decimal",
          "json_extract_date",
          "json_extract_datetime",
          "json_extract_time",
          "jsonb_extract_path_text");

  /**
   * Models a domain may only reach by id, unless they're the model being searched or the user is an
   * administrator.
   *
   * <p>They hold permissions and authentication data. User, Group and Role aren't among them: many
   * views filter on them, and their secret fields are already flagged.
   */
  static final Set<String> RESTRICTED_ENTITIES =
      Set.of(
          "com.axelor.auth.db.Permission",
          "com.axelor.auth.db.MFA",
          "com.axelor.auth.db.UserToken",
          "com.axelor.auth.db.PasswordResetToken",
          "com.axelor.meta.db.MetaPermission",
          "com.axelor.meta.db.MetaPermissionRule");

  private DomainChecker() {}

  /** A field read by a domain: a path ending on it, or going through it. */
  record Field(Class<?> entity, String name) {
    @Override
    public String toString() {
      return entity.getSimpleName() + "." + name;
    }
  }

  /**
   * What a domain does once resolved.
   *
   * @param functions the functions it calls, by resolved name
   * @param queried the models it queries in a subquery, an entity join or a cross join
   * @param fields the fields it reads, on any model
   * @param reachedFields the fields it reads on another model than the one being searched: through
   *     a join, a path or a subquery
   * @param polymorphic the types it queries that aren't a single model
   */
  record Inspection(
      Set<String> functions,
      Set<Class<?>> queried,
      Set<Field> fields,
      Set<Field> reachedFields,
      Set<String> polymorphic) {}

  /**
   * Checks a query built from what a client sent, throwing {@link IllegalArgumentException} with
   * the reasons if it does something it may not.
   *
   * <p>The query must hold only what the client sent: its search criteria and domains, without the
   * permission filter, whose conditions may use what a client can't. It must not be bound yet,
   * since binding loads the records its parameters name.
   *
   * <p>The restricted models are open to the current user if it is an administrator.
   *
   * @param query the query, not bound
   * @param domainContext the {@code _domainContext} its parameters will be bound from
   */
  public static void check(Query<?> query, Map<?, ?> domainContext) {
    var violations = violations(query, domainContext, isAdmin());
    if (!violations.isEmpty()) {
      throw new IllegalArgumentException(String.join("; ", violations));
    }
  }

  /** Lists violations in the query and its named parameters. */
  static List<String> violations(Query<?> query, Map<?, ?> domainContext, boolean admin) {
    var resolved = resolve(query);
    var violations = new LinkedHashSet<>(violations(inspect(resolved), admin));
    var names = resolved.getParameters().stream().map(Parameter::getName).toList();
    violations.addAll(ParameterChecker.violations(names, domainContext, admin));
    return List.copyOf(violations);
  }

  /** Whether the current user is an administrator, which no user at all isn't. */
  private static boolean isAdmin() {
    var user = AuthUtils.getUser();
    return user != null && AuthUtils.isAdmin(user);
  }

  /** Resolves a query with Hibernate, and lists what it does. */
  static Inspection inspect(Query<?> query) {
    return inspect(resolve(query));
  }

  private static SqmQueryImplementor<?> resolve(Query<?> query) {
    return (SqmQueryImplementor<?>) JPA.em().createQuery(query.toString());
  }

  private static Inspection inspect(SqmQueryImplementor<?> resolved) {
    var walker = new Walker();
    resolved.getSqmStatement().accept(walker);
    return new Inspection(
        Collections.unmodifiableSet(walker.functions),
        Collections.unmodifiableSet(walker.queried),
        Collections.unmodifiableSet(walker.fields),
        Collections.unmodifiableSet(walker.reachedFields),
        Collections.unmodifiableSet(walker.polymorphic));
  }

  /**
   * Lists what a query does that it may not.
   *
   * @param admin whether the user is an administrator, who may use the restricted models
   */
  static List<String> violations(Inspection inspection, boolean admin) {
    var violations = new ArrayList<String>();
    for (var function : inspection.functions()) {
      if (!ALLOWED_FUNCTIONS.contains(function)) {
        violations.add("function " + function + "() is not allowed");
      }
    }
    for (var type : inspection.polymorphic()) {
      violations.add("querying " + type + " is not allowed");
    }
    for (var field : inspection.fields()) {
      if (isSecret(field.entity(), field.name())) {
        violations.add("field " + field + " can't be used");
      }
    }
    if (admin) {
      return violations;
    }
    var restricted = new TreeSet<String>();
    for (var entity : inspection.queried()) {
      if (isRestricted(entity)) {
        restricted.add(entity.getSimpleName());
      }
    }
    for (var field : inspection.reachedFields()) {
      if (!"id".equals(field.name()) && isRestricted(field.entity())) {
        restricted.add(field.entity().getSimpleName());
      }
    }
    for (var name : restricted) {
      violations.add("model " + name + " can't be used");
    }
    return violations;
  }

  /** Whether a model is one of the restricted ones, or extends one of them. */
  static boolean isRestricted(Class<?> entity) {
    for (Class<?> type = entity; type != null; type = type.getSuperclass()) {
      if (RESTRICTED_ENTITIES.contains(type.getName())) {
        return true;
      }
    }
    return false;
  }

  /** Whether a field is a password or encrypted. */
  static boolean isSecret(Class<?> entity, String name) {
    Property property = Mapper.of(entity).getProperty(name);
    return property != null && (property.isPassword() || property.isEncrypted());
  }

  /**
   * Collects what a resolved query does.
   *
   * <p>Hibernate's base walker visits subqueries, CTEs, predicates and function arguments, but not
   * the models of roots and joins, nor what a path goes through, so these are recorded here.
   */
  private static final class Walker extends BaseSemanticQueryWalker {

    private final Set<String> functions = new TreeSet<>();
    private final Set<Class<?>> queried = new TreeSet<>(DomainChecker::compareClasses);
    private final Set<Field> fields = new TreeSet<>(DomainChecker::compareFields);
    private final Set<Field> reachedFields = new TreeSet<>(DomainChecker::compareFields);
    private final Set<String> polymorphic = new TreeSet<>();

    /** The root of the query being searched, {@code self}: the first root the walk meets. */
    private SqmRoot<?> mainRoot;

    // from clause

    @Override
    protected void consumeFromClauseRoot(SqmRoot<?> root) {
      if (mainRoot == null) {
        mainRoot = root;
      } else if (!(root instanceof SqmCorrelation<?, ?>)) {
        // a correlated root is the outer query's alias used again in a subquery
        addModel(root);
      }
      super.consumeFromClauseRoot(root);
    }

    @Override
    protected void consumeAttributeJoin(SqmAttributeJoin<?, ?> join, boolean transitive) {
      addPath(join);
      super.consumeAttributeJoin(join, transitive);
    }

    @Override
    protected void consumeEntityJoin(SqmEntityJoin<?> join, boolean transitive) {
      addModel(join);
      super.consumeEntityJoin(join, transitive);
    }

    @Override
    protected void consumeCrossJoin(SqmCrossJoin<?> join, boolean transitive) {
      addModel(join);
      super.consumeCrossJoin(join, transitive);
    }

    @Override
    protected void consumePluralPartJoin(SqmPluralPartJoin<?, ?> join, boolean transitive) {
      addPath(join);
      super.consumePluralPartJoin(join, transitive);
    }

    // paths

    @Override
    public Object visitBasicValuedPath(SqmBasicValuedSimplePath<?> path) {
      addPath(path);
      return super.visitBasicValuedPath(path);
    }

    @Override
    public Object visitEmbeddableValuedPath(SqmEmbeddedValuedSimplePath<?> path) {
      addPath(path);
      return super.visitEmbeddableValuedPath(path);
    }

    @Override
    public Object visitEntityValuedPath(SqmEntityValuedSimplePath<?> path) {
      addPath(path);
      return super.visitEntityValuedPath(path);
    }

    @Override
    public Object visitPluralValuedPath(SqmPluralValuedSimplePath<?> path) {
      addPath(path);
      return super.visitPluralValuedPath(path);
    }

    @Override
    public Object visitTreatedPath(SqmTreatedPath<?, ?> path) {
      addPath(path.getWrappedPath());
      return super.visitTreatedPath(path);
    }

    // functions

    @Override
    public Object visitFunction(SqmFunction<?> function) {
      functions.add(function.getFunctionName().toLowerCase(Locale.ROOT));
      return super.visitFunction(function);
    }

    /** Records the fields a path reads, all the way to its root. */
    private void addPath(SqmPath<?> path) {
      for (SqmPath<?> current = path; current != null; current = current.getLhs()) {
        var lhs = current.getLhs();
        if (lhs == null) {
          return;
        }
        var owner = entityOf(lhs);
        var name = current.getReferencedPathSource().getPathName();
        // treat(x as T) is a cast of x, and {element}, {index}, {key} or {value} is a part of a
        // collection (the element itself when a subquery selects it): neither is a field of x
        if (owner != null && !(current instanceof SqmTreatedPath<?, ?>) && !name.startsWith("{")) {
          for (var model : declaringModels(owner, name)) {
            var field = new Field(model, name);
            fields.add(field);
            if (!isMainRoot(lhs)) {
              reachedFields.add(field);
            }
          }
        }
      }
    }

    /** Whether a path is {@code self}: used directly, treated, or again from a subquery. */
    private boolean isMainRoot(SqmPath<?> path) {
      var current = path;
      while (current instanceof SqmPathWrapper<?, ?> wrapper) {
        current = wrapper.getWrappedPath();
      }
      return current == mainRoot;
    }

    private void addModel(SqmPath<?> path) {
      var source = path.getReferencedPathSource().getSqmPathType();
      if (source instanceof SqmPolymorphicRootDescriptor<?> type) {
        polymorphic.add(type.getTypeName());
      } else if (source instanceof EntityDomainType<?> type) {
        queried.add(type.getJavaType());
      }
    }
  }

  /** The model a path is typed with, element type for a collection, or null if not a model. */
  private static EntityDomainType<?> entityOf(SqmPath<?> path) {
    var source = path.getReferencedPathSource();
    if (source instanceof PluralPersistentAttribute<?, ?, ?> plural
        && plural.getElementType() instanceof EntityDomainType<?> element) {
      return element;
    }
    if (source.getSqmPathType() instanceof SqmPolymorphicRootDescriptor<?>) {
      return null;
    }
    return source.getSqmPathType() instanceof EntityDomainType<?> type ? type : null;
  }

  /**
   * The models a field read on a path to a model belongs to: this model, or the ones extending it
   * that declare the field, as Hibernate resolves on a model the fields of the ones extending it.
   */
  static List<Class<?>> declaringModels(ManagedDomainType<?> model, String field) {
    var models = new ArrayList<Class<?>>();
    if (model.findAttributeInSuperTypes(field) == null) {
      addDeclaringSubTypes(model, field, models);
    }
    return models.isEmpty() ? List.of(model.getJavaType()) : models;
  }

  private static void addDeclaringSubTypes(
      ManagedDomainType<?> model, String field, List<Class<?>> models) {
    for (var subType : model.getSubTypes()) {
      if (subType.findDeclaredAttribute(field) != null) {
        models.add(subType.getJavaType());
      } else {
        addDeclaringSubTypes(subType, field, models);
      }
    }
  }

  private static int compareClasses(Class<?> a, Class<?> b) {
    return a.getName().compareTo(b.getName());
  }

  private static int compareFields(Field a, Field b) {
    int byEntity = compareClasses(a.entity(), b.entity());
    return byEntity != 0 ? byEntity : a.name().compareTo(b.name());
  }
}
