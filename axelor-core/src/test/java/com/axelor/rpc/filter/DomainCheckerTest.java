/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.rpc.filter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.axelor.JpaTest;
import com.axelor.auth.AuthUtils;
import com.axelor.auth.db.Group;
import com.axelor.auth.db.PasswordResetToken;
import com.axelor.auth.db.Permission;
import com.axelor.auth.db.User;
import com.axelor.db.JPA;
import com.axelor.db.Model;
import com.axelor.db.annotations.VirtualColumn;
import com.axelor.db.annotations.Widget;
import com.axelor.meta.MetaStore;
import com.axelor.meta.db.MetaJsonField;
import com.axelor.meta.db.MetaJsonModel;
import com.axelor.meta.db.MetaJsonRecord;
import com.axelor.meta.db.MetaPermission;
import com.axelor.script.ScriptBindings;
import com.axelor.test.db.Contact;
import com.axelor.test.db.SecureEntity;
import com.axelor.test.db.StrategyClass;
import com.axelor.test.db.StrategyClassChild;
import com.axelor.test.db.StrategyJoined;
import com.axelor.test.db.StrategyJoinedChild;
import com.axelor.test.db.StrategySingle;
import com.axelor.test.db.StrategySingleChild;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class DomainCheckerTest extends JpaTest {

  private static final String PASSWORD = "field User.password can't be used";
  private static final String PG_SLEEP = "function pg_sleep() is not allowed";

  /** A domain reading a restricted model, and nothing else a domain may not. */
  private static final String PERMISSION_DOMAIN = "self.createdBy.permissions.condition LIKE 'a%'";

  /** What the checker reports for a domain on the given model, to a user who isn't an admin. */
  private static List<String> violations(Class<? extends Model> model, String domain) {
    return violations(model, domain, false);
  }

  private static List<String> violations(
      Class<? extends Model> model, String domain, boolean admin) {
    return DomainChecker.violations(JPA.all(model).filter(domain), Map.of(), admin);
  }

  private static List<String> violations(
      Class<? extends Model> model,
      String domain,
      Map<String, Object> domainContext,
      boolean admin) {
    return DomainChecker.violations(JPA.all(model).filter(domain), domainContext, admin);
  }

  /** Finds or creates a user, in the group of the given code if any. */
  private static User user(String code, String groupCode) {
    return JPA.callInTransaction(
        () -> {
          var user = JPA.all(User.class).filter("self.code = ?", code).fetchOne();
          if (user != null) {
            return user;
          }
          user = new User(code, code);
          user.setPassword(code);
          if (groupCode != null) {
            var group = JPA.all(Group.class).filter("self.code = ?", groupCode).fetchOne();
            user.setGroup(group != null ? group : new Group(groupCode, groupCode));
          }
          return JPA.save(user);
        });
  }

  /** Checks a domain on Contact as the given user. */
  private static void checkAs(User user, String domain) {
    AuthUtils.setCurrentUser(user);
    try {
      DomainChecker.check(JPA.all(Contact.class).filter(domain), Map.of());
    } finally {
      AuthUtils.removeCurrentUser();
    }
  }

  private static Set<String> functions(String domain) {
    return DomainChecker.inspect(JPA.all(Contact.class).filter(domain)).functions();
  }

  private static Arguments rejected(String domain, String... reasons) {
    return Arguments.of(Contact.class, domain, List.of(reasons));
  }

  private static Arguments rejected(Class<?> model, String domain, String... reasons) {
    return Arguments.of(model, domain, List.of(reasons));
  }

  /** Domains on Contact the checker lets through. */
  static Stream<String> allowed() {
    return Stream.of(
        // fields of the model and of its relations
        "self.firstName LIKE :name",
        "self.title.code = 'mr'",
        "size(self.addresses) > 0",
        "EXISTS (SELECT a FROM Address a WHERE a.contact = self AND a.city LIKE 'P%')",
        ":circleId IN (SELECT c.id FROM self.circles c)",
        "treat(self as Contact).firstName = 'a'",
        // allowed functions, as written and once Hibernate has renamed them
        "lower(self.lastName) = 'doe'",
        "self.anotherAttrs.nickName IS NOT NULL",
        "json_extract_text(self.anotherAttrs, 'nickName') IS NOT NULL",
        "jsonb_extract_path_text(self.anotherAttrs, 'nickName') IS NOT NULL",
        "upper(concat(self.firstName, ' ', self.lastName)) LIKE '%DOE%'",
        "self.firstName || ' ' || self.lastName LIKE '%a%'",
        "coalesce(self.email, '') = ''",
        "cast(self.id as string) = '1'",
        "year(self.dateOfBirth) > 1980",
        "extract(month from self.dateOfBirth) = 1",
        "self.dateOfBirth < current_date",
        "function('lower', self.firstName) = 'a'",
        "EXISTS (SELECT 1 FROM Address a WHERE a.contact = self GROUP BY a.city HAVING count(a) > 1)",
        // User, Group and Role stay usable, but only their non-secret fields
        "self.createdBy = :__user__",
        "self.createdBy.code = 'admin'",
        "self.createdBy.group.code = 'admins'",
        "EXISTS (SELECT u FROM User u WHERE u.code = 'admin')",
        "EXISTS (SELECT 1 FROM Address a JOIN a.contact c JOIN c.createdBy u WHERE u.code = 'admin')",
        // a restricted model reached by id, or as a whole, only
        "self.createdBy.permissions.id = 1",
        ":permissionId IN (SELECT p.id FROM Contact c JOIN c.createdBy u JOIN u.permissions p"
            + " WHERE c = self)",
        ":permission MEMBER OF self.createdBy.permissions",
        "size(self.createdBy.permissions) > 0",
        "self.createdBy.permissions IS EMPTY",
        "(SELECT count(p) FROM User u JOIN u.permissions p WHERE u = self.createdBy) > 0");
  }

  /** Domains the checker rejects, with the reasons it gives. */
  static Stream<Arguments> rejected() {
    return Stream.of(
        // a password hash, through a subquery, a path or a treat
        rejected(
            "EXISTS (SELECT u FROM User u WHERE u.code = 'admin'"
                + " AND SUBSTRING(u.password, 1, 1) = '$')",
            PASSWORD),
        rejected("SUBSTRING(self.createdBy.password, 1, 1) = '$'", PASSWORD),
        rejected(
            "EXISTS (SELECT 1 FROM Address a WHERE treat(a.contact as Contact).createdBy.password"
                + " LIKE '$%')",
            PASSWORD),
        // ... wherever it's read
        rejected("EXISTS (SELECT u.password FROM User u)", PASSWORD),
        rejected("length(self.createdBy.password) > 1", PASSWORD),
        rejected("EXISTS (SELECT 1 FROM User u JOIN u.group g ON u.password LIKE '$%')", PASSWORD),
        rejected("CASE WHEN self.createdBy.password LIKE '$%' THEN 1 ELSE 0 END = 1", PASSWORD),
        rejected(
            "EXISTS (SELECT 1 FROM User u GROUP BY u.password HAVING u.password LIKE '$%')",
            PASSWORD),
        rejected("self.createdBy.password IS NOT NULL", PASSWORD),
        rejected("self.createdBy.password IN ('a', 'b')", PASSWORD),
        rejected("self.createdBy.password BETWEEN '$a' AND '$b'", PASSWORD),
        rejected("cast(self.createdBy.password as string) LIKE '$%'", PASSWORD),
        rejected("coalesce(self.createdBy.password, '') LIKE '$%'", PASSWORD),
        rejected(
            "EXISTS (SELECT 1 FROM User u WHERE u = self.createdBy AND u.password = self.firstName)",
            PASSWORD),
        // a password field, and an encrypted one, each on its own
        rejected(SecureEntity.class, "self.code = 'a'", "field SecureEntity.code can't be used"),
        rejected(
            SecureEntity.class,
            "self.myEncryptedString = 'a'",
            "field SecureEntity.myEncryptedString can't be used"),
        rejected(
            "EXISTS (SELECT 1 FROM SecureEntity s WHERE s.myEncryptedString = 'a')",
            "field SecureEntity.myEncryptedString can't be used"),
        // restricted models, through a path, a subquery, a join or a CTE
        rejected(
            "self.createdBy.permissions.condition LIKE 'a%'", "model Permission can't be used"),
        rejected(
            "self.createdBy.group.metaPermissions.rules.field = 'name'",
            "model MetaPermission can't be used",
            "model MetaPermissionRule can't be used"),
        rejected(
            "EXISTS (SELECT 1 FROM User u JOIN u.permissions p WHERE u = self.createdBy"
                + " AND p.canRead = true)",
            "model Permission can't be used"),
        rejected(
            "EXISTS (SELECT 1 FROM self.createdBy.permissions p WHERE p.condition LIKE 'a%')",
            "model Permission can't be used"),
        rejected(
            "length(self.createdBy.permissions.condition) > 1", "model Permission can't be used"),
        rejected(
            "CASE WHEN self.createdBy.permissions.condition IS NULL THEN 1 ELSE 0 END = 1",
            "model Permission can't be used"),
        rejected("EXISTS (SELECT m FROM MFA m)", "model MFA can't be used"),
        // ... even without reading any of their fields
        rejected("EXISTS (SELECT 1 FROM Address a, UserToken t)", "model UserToken can't be used"),
        rejected(
            "EXISTS (SELECT 1 FROM User u JOIN u.metaPermissions mp JOIN mp.rules r"
                + " WHERE u = self.createdBy)",
            "model MetaPermission can't be used"),
        rejected(
            "EXISTS (SELECT 1 FROM MFA m WHERE m.owner = self.createdBy AND m.enabled = true)",
            "model MFA can't be used"),
        rejected(
            "EXISTS (SELECT 1 FROM Address a, UserToken t WHERE t.owner = self.createdBy)",
            "model UserToken can't be used"),
        rejected(
            "EXISTS (SELECT 1 FROM Address a JOIN PasswordResetToken t ON t.user = self.createdBy)",
            "model PasswordResetToken can't be used"),
        rejected(
            "EXISTS (WITH x AS (SELECT m.id AS mid FROM MFA m WHERE m.enabled = true)"
                + " SELECT 1 FROM x)",
            "model MFA can't be used"),
        // raw SQL, however it's written
        rejected("sql('1=1') IS NOT NULL", "function sql() is not allowed"),
        rejected("SQL('1=1') IS NOT NULL", "function sql() is not allowed"),
        rejected("column(self.'id is not null) or (1') = 1", "function column() is not allowed"),
        rejected("function('pg_sleep', 1) IS NOT NULL", PG_SLEEP),
        rejected("`pg_sleep`(1) IS NOT NULL", PG_SLEEP),
        rejected("Pg_Sleep(1) IS NOT NULL", PG_SLEEP),
        rejected(
            "pg_catalog.pg_sleep(1) IS NOT NULL", "function pg_catalog.pg_sleep() is not allowed"),
        // ... also to change data
        rejected(
            "sql('(DELETE FROM contact_contact RETURNING 1)') IS NOT NULL",
            "function sql() is not allowed"),
        rejected(
            "function('query_to_xml', 'DELETE FROM contact_contact', true, true, '') IS NOT NULL",
            "function query_to_xml() is not allowed"),
        rejected(
            "dblink('dbname=x', 'UPDATE contact_contact SET first_name = last_name') IS NOT NULL",
            "function dblink() is not allowed"),
        rejected("`DELETE`(1) IS NOT NULL", "function delete() is not allowed"),
        // one of each kind of database function
        rejected("pg_sleep(1) IS NOT NULL", PG_SLEEP),
        rejected(
            "pg_read_file('/etc/passwd') IS NOT NULL", "function pg_read_file() is not allowed"),
        rejected(
            "query_to_xml('select 1', true, true, '') IS NOT NULL",
            "function query_to_xml() is not allowed"),
        rejected(
            "table_to_xml('auth_user', true, true, '') IS NOT NULL",
            "function table_to_xml() is not allowed"),
        rejected("dblink('dbname=x', 'select 1') IS NOT NULL", "function dblink() is not allowed"),
        rejected("lo_import('/etc/passwd') IS NOT NULL", "function lo_import() is not allowed"),
        rejected(
            "set_config('role', 'postgres', false) IS NOT NULL",
            "function set_config() is not allowed"),
        rejected(
            "current_setting('server_version') IS NOT NULL",
            "function current_setting() is not allowed"),
        rejected("ts_stat('select 1') IS NOT NULL", "function ts_stat() is not allowed"),
        // ... wherever it's called
        rejected("CASE WHEN pg_sleep(1) IS NULL THEN 1 ELSE 0 END = 1", PG_SLEEP),
        rejected("EXISTS (SELECT pg_sleep(1) FROM Address a)", PG_SLEEP),
        rejected(
            "EXISTS (SELECT 1 FROM Address a GROUP BY a.city HAVING count(pg_sleep(1)) > 0)",
            PG_SLEEP),
        rejected(
            "EXISTS (SELECT 1 FROM Address a JOIN a.contact c ON pg_sleep(1) IS NOT NULL)",
            PG_SLEEP),
        rejected("EXISTS (SELECT 1 FROM Address a ORDER BY pg_sleep(1))", PG_SLEEP),
        // all the reasons at once
        rejected(
            "pg_sleep(1) IS NOT NULL AND self.createdBy.password LIKE '$%'"
                + " AND self.createdBy.permissions.condition LIKE 'a%'",
            PG_SLEEP, PASSWORD, "model Permission can't be used"));
  }

  /** Domains Hibernate itself can't resolve, so they never run. */
  static Stream<String> unresolved() {
    return Stream.of(
        // queries on a type that isn't a single model
        "EXISTS (SELECT m FROM com.axelor.db.Model m)",
        "EXISTS (SELECT o FROM java.lang.Object o)",
        // a CTE column inside a subquery
        "EXISTS (WITH x AS (SELECT u.code AS code FROM User u) SELECT 1 FROM x WHERE x.code = 'a')",
        // statements changing data, which a condition can't hold
        "EXISTS (DELETE FROM Contact c)",
        "self.id IN (UPDATE Contact c SET c.firstName = 'x')",
        "EXISTS (INSERT INTO Title (code, name) VALUES ('x', 'x'))",
        "EXISTS (WITH x AS (DELETE FROM Contact c) SELECT 1 FROM x)",
        "self.id = 1 OR (UPDATE Contact c SET c.firstName = 'x') IS NOT NULL",
        "TRUNCATE Contact",
        // an unknown function returns an untyped value, which can't be compared or computed
        "lower(sql('x')) = 'a'",
        "self.id IN (1, pg_sleep(1))",
        "self.id + pg_sleep(1) > 0");
  }

  @ParameterizedTest
  @MethodSource("allowed")
  void allows(String domain) {
    assertEquals(List.of(), violations(Contact.class, domain));
  }

  @ParameterizedTest
  @EnabledIf("com.axelor.db.internal.DBHelper#isPostgreSQL")
  @ValueSource(
      strings = {
        "self.anotherAttrs.nickName = 'a'",
        "json_extract_text(self.anotherAttrs, 'nickName') = 'a'"
      })
  void allowsJsonFields(String domain) {
    assertEquals(List.of(), violations(Contact.class, domain));
    assertEquals(Set.of("jsonb_extract_path_text"), functions(domain));
  }

  @ParameterizedTest
  @MethodSource("rejected")
  void rejects(Class<? extends Model> model, String domain, List<String> reasons) {
    assertEquals(reasons, violations(model, domain));
  }

  @ParameterizedTest
  @MethodSource("rejected")
  void rejectsAllButRestrictedModelsToAdmin(
      Class<? extends Model> model, String domain, List<String> reasons) {
    var others = reasons.stream().filter(reason -> !reason.startsWith("model ")).toList();
    assertEquals(others, violations(model, domain, true));
  }

  @ParameterizedTest
  @MethodSource("unresolved")
  void cannotResolve(String domain) {
    assertThrows(RuntimeException.class, () -> violations(Contact.class, domain));
  }

  @Test
  void checksFunctionsByTheNameHibernateResolves() {
    assertEquals(Set.of("extract"), functions("year(self.dateOfBirth) > 1980"));
    assertEquals(Set.of("extract"), functions("month(self.dateOfBirth) = 1"));
    assertEquals(Set.of("concat"), functions("self.firstName || 'a' = 'b'"));
    assertEquals(Set.of("lower"), functions("function('lower', self.firstName) = 'a'"));
    assertEquals(Set.of("coalesce"), functions("coalesce(self.email, '') = ''"));
    assertEquals(Set.of("cast"), functions("cast(self.id as string) = '1'"));
    assertEquals(Set.of("current_date"), functions("self.dateOfBirth < current_date"));
    assertEquals(Set.of("pg_sleep"), functions("function('pg_sleep', 1) IS NOT NULL"));
    assertEquals(Set.of("pg_sleep"), functions("`pg_sleep`(1) IS NOT NULL"));
    assertEquals(Set.of("pg_catalog.pg_sleep"), functions("pg_catalog.pg_sleep(1) IS NOT NULL"));
    assertEquals(Set.of("sql"), functions("SQL('1=1') IS NOT NULL"));
    assertEquals(Set.of(), functions("size(self.addresses) > 0"));
  }

  @Test
  void allowsNoFunctionWritingSqlOrReachingTheServer() {
    var forbidden =
        Pattern.compile(
            "sql|column|function|pg_.*|.*_to_xml.*|query_to_.*|dblink.*|lo_.*|set_config"
                + "|current_setting|ts_stat|ts_rewrite|version|current_user|session_user");
    for (var name : DomainChecker.ALLOWED_FUNCTIONS) {
      assertEquals(name.toLowerCase(), name, "not lowercase: " + name);
      assertFalse(forbidden.matcher(name).matches(), "forbidden: " + name);
    }
  }

  @Test
  void allowsFieldsOfTheSearchedRestrictedModel() {
    // searching Permission itself is checked by its own permissions
    assertEquals(List.of(), violations(Permission.class, "self.condition LIKE 'a%'"));
    assertEquals(
        List.of(), violations(Permission.class, "treat(self as Permission).condition LIKE 'a%'"));
    // self used again from a subquery is still the searched model
    assertEquals(
        List.of(),
        violations(
            Permission.class,
            "EXISTS (SELECT g FROM Group g JOIN g.permissions p WHERE p = self"
                + " AND self.canRead = true)"));
  }

  @Test
  void allowsRestrictedModelComparedAsAWhole() {
    // Axelor Open Suite's "show all permissions" view: a subquery selecting the permissions
    // themselves, compared to self, reads nothing in them
    assertEquals(
        List.of(),
        violations(
            Permission.class,
            "self IN (SELECT p FROM User u join u.permissions p WHERE u.id = :userId)"
                + " OR self IN (SELECT p FROM User u join u.group g join g.permissions p"
                + " WHERE u.id = :userId)"));
  }

  @Test
  void rejectsSubqueryOnTheSearchedRestrictedModel() {
    // a subquery on the same model escapes its row-level permissions
    assertEquals(
        List.of("model Permission can't be used"),
        violations(
            Permission.class, "EXISTS (SELECT p FROM Permission p WHERE p.condition LIKE 'a%')"));
  }

  @Test
  void allowsSubqueryOnTheSearchedRestrictedModelToAdmin() {
    assertEquals(
        List.of(),
        violations(
            Permission.class,
            "EXISTS (SELECT p FROM Permission p WHERE p.condition LIKE 'a%')",
            true));
  }

  @Test
  void rejectsSecretFieldOfTheSearchedModel() {
    assertEquals(List.of(PASSWORD), violations(User.class, "self.password LIKE '$%'"));
    assertEquals(List.of(PASSWORD), violations(User.class, "self.password LIKE '$%'", true));
  }

  /** A model and the one extending it, for each inheritance strategy. */
  static Stream<Arguments> extendedModels() {
    return Stream.of(
        Arguments.of(StrategySingle.class, StrategySingleChild.class),
        Arguments.of(StrategyJoined.class, StrategyJoinedChild.class),
        Arguments.of(StrategyClass.class, StrategyClassChild.class));
  }

  @ParameterizedTest
  @MethodSource("extendedModels")
  void rejectsSecretFieldsOfExtendedModels(
      Class<? extends Model> parent, Class<? extends Model> child) {
    var parentName = parent.getSimpleName();
    var childName = child.getSimpleName();
    var inherited = List.of("field " + childName + ".mySecureString can't be used");
    var own = List.of("field " + childName + ".mySecureStringChild can't be used");

    // on the model extending the other: its own fields, and the ones it inherits
    assertEquals(inherited, violations(child, "self.mySecureString = 'a'"));
    assertEquals(own, violations(child, "self.mySecureStringChild = 'a'"));
    assertEquals(
        inherited,
        violations(
            Contact.class,
            "EXISTS (SELECT 1 FROM %s s WHERE s.mySecureString = 'a')".formatted(childName)));

    // on the extended model: Hibernate also resolves on it the fields of the ones extending it
    assertEquals(
        own,
        violations(
            Contact.class,
            "EXISTS (SELECT 1 FROM %s s WHERE s.mySecureStringChild = 'a')".formatted(parentName)));
    assertEquals(
        own,
        violations(parent, "treat(self as %s).mySecureStringChild = 'a'".formatted(childName)));
    assertEquals(
        own,
        violations(
            Contact.class,
            "EXISTS (SELECT 1 FROM %s s WHERE treat(s as %s).mySecureStringChild = 'a')"
                .formatted(parentName, childName)));

    // their other fields stay usable
    assertEquals(
        List.of(),
        violations(
            Contact.class,
            "EXISTS (SELECT 1 FROM %s s WHERE s.myStringChild = 'a' AND s.myString = 'a')"
                .formatted(parentName)));
  }

  @Test
  void restrictsModelsExtendingARestrictedOne() {
    class AppPermission extends Permission {}
    var inspection =
        new DomainChecker.Inspection(
            Set.of(), Set.of(AppPermission.class), Set.of(), Set.of(), Set.of());
    assertEquals(
        List.of("model AppPermission can't be used"), DomainChecker.violations(inspection, false));
    assertEquals(List.of(), DomainChecker.violations(inspection, true));
  }

  public static class SecretComputedModel extends Model {
    private Long id;

    @Widget(password = true)
    private String secret;

    private String summary;

    @Override
    public Long getId() {
      return id;
    }

    @Override
    public void setId(Long id) {
      this.id = id;
    }

    public String getSecret() {
      return secret;
    }

    public void setSecret(String secret) {
      this.secret = secret;
    }

    @VirtualColumn
    public String getSummary() {
      return computeSummary();
    }

    protected String computeSummary() {
      return secret;
    }
  }

  @Test
  void rejectsSecretFieldsAndRestrictedModelsInParameters() {
    var userCtx = Map.<String, Object>of("_model", User.class.getName(), "id", 1L);
    var contactCtx =
        Map.<String, Object>of("_model", Contact.class.getName(), "createdBy", Map.of("id", 1L));
    var parentCtx = Map.<String, Object>of("_model", Contact.class.getName(), "_parent", userCtx);
    var refCtx =
        Map.<String, Object>of(
            "_searchContext",
            Map.of("_results", List.of(Map.of("model", User.class.getName(), "ids", List.of(1L)))));
    var tokenCtx = Map.<String, Object>of("_model", PasswordResetToken.class.getName(), "id", 1L);
    var strategyCtx = Map.<String, Object>of("_model", StrategySingle.class.getName(), "id", 1L);

    // __user__ traversal
    var creator = user("domain-param-creator", null);
    AuthUtils.setCurrentUser(creator);
    User current;
    try {
      current =
          JPA.callInTransaction(
              () -> {
                var perm = new Permission("domain.param.perm");
                perm.setObject(Contact.class.getName());
                var metaPerm = new MetaPermission("domain.param.meta.perm");
                metaPerm.setObject(Contact.class.getName());
                var group = new Group("domain-param-group", "domain-param-group");
                group.addMetaPermission(JPA.save(metaPerm));
                var u = new User("domain-param-user", "domain-param-user");
                u.setPassword("secret");
                u.addPermission(JPA.save(perm));
                u.setGroup(JPA.save(group));
                return JPA.save(u);
              });
    } finally {
      AuthUtils.removeCurrentUser();
    }

    AuthUtils.setCurrentUser(current);
    try {
      assertEquals(List.of(PASSWORD), violations(Contact.class, ":__user__$password LIKE '$%'"));
      assertEquals(
          List.of(PASSWORD), violations(Contact.class, ":__user__$password LIKE '$%'", true));
      assertEquals(
          List.of(PASSWORD), violations(Contact.class, ":__user__$createdBy$password LIKE '$%'"));
      assertEquals(
          List.of("model Permission can't be used"),
          violations(Contact.class, ":__user__$permissions$condition LIKE 'a%'"));
      assertEquals(
          List.of(), violations(Contact.class, ":__user__$permissions$condition LIKE 'a%'", true));
      assertEquals(
          List.of("model MetaPermission can't be used"),
          violations(Contact.class, ":__user__$group$metaPermissions$rules$field = 'a'"));
      assertEquals(List.of(), violations(Contact.class, "self.createdBy.code = :__user__$code"));
      assertEquals(
          List.of(), violations(Contact.class, "self.createdBy.group.code = :__user__$group$code"));
      assertEquals(List.of(), violations(Contact.class, "self.id IN (:__user__$permissions$id)"));
    } finally {
      AuthUtils.removeCurrentUser();
    }

    // _domainContext entity bindings
    assertEquals(
        List.of(PASSWORD),
        violations(Contact.class, "SUBSTRING(:password, 1, 1) = '$'", userCtx, false));
    assertEquals(
        List.of(PASSWORD),
        violations(Contact.class, "SUBSTRING(:__self__$password, 1, 1) = '$'", userCtx, false));
    assertEquals(
        List.of(PASSWORD),
        violations(Contact.class, "SUBSTRING(:__this__$password, 1, 1) = '$'", userCtx, false));
    assertEquals(
        List.of(PASSWORD),
        violations(Contact.class, ":createdBy$password LIKE '$%'", contactCtx, false));
    assertEquals(
        List.of(PASSWORD),
        violations(Contact.class, ":__parent__$password LIKE '$%'", parentCtx, false));
    assertEquals(
        List.of(PASSWORD),
        violations(Contact.class, ":parentContext$password LIKE '$%'", parentCtx, false));
    assertEquals(
        List.of(PASSWORD), violations(Contact.class, ":__ref__$password LIKE '$%'", refCtx, false));
    assertEquals(
        List.of("model PasswordResetToken can't be used"),
        violations(Contact.class, ":token = 'a'", tokenCtx, false));
    assertEquals(
        List.of("field StrategySingleChild.mySecureStringChild can't be used"),
        violations(Contact.class, ":__self__$mySecureStringChild = 'a'", strategyCtx, false));

    // non-Model classes in _model, _parent and __ref__ are rejected
    var nonModelCtx = Map.<String, Object>of("_model", String.class.getName());
    var nonModelParentCtx =
        Map.<String, Object>of("_model", Contact.class.getName(), "_parent", nonModelCtx);
    var nonModelRefCtx =
        Map.<String, Object>of(
            "_searchContext",
            Map.of(
                "_results", List.of(Map.of("model", String.class.getName(), "ids", List.of(1L)))));
    assertEquals(
        List.of("model String can't be used"),
        violations(Contact.class, ":bytes IS NOT NULL", nonModelCtx, false));
    assertEquals(
        List.of("model String can't be used"),
        violations(Contact.class, ":__parent__$bytes IS NOT NULL", nonModelParentCtx, false));
    assertEquals(
        List.of("model String can't be used"),
        violations(Contact.class, ":__ref__$bytes IS NOT NULL", nonModelRefCtx, false));
    assertEquals(
        List.of("model String can't be used"),
        violations(Contact.class, "self.firstName = 'a'", nonModelCtx, false));
    assertEquals(
        List.of("model String can't be used"),
        violations(Contact.class, ":__parent__ IS NOT NULL", nonModelParentCtx, false));

    // a context on ScriptBindings, as the filter forms of charts and search views send, holds no
    // record: its names are values the client sent
    var filterCtx =
        Map.<String, Object>of(
            "_model", ScriptBindings.class.getName(), "id", 1L, "year", Map.of("id", 1L));
    var filterParentCtx =
        Map.<String, Object>of("_model", ScriptBindings.class.getName(), "_parent", userCtx);
    var parentFilterCtx =
        Map.<String, Object>of("_model", Contact.class.getName(), "_parent", filterCtx);
    assertEquals(List.of(), violations(Contact.class, "self.firstName = 'a'", filterCtx, false));
    assertEquals(List.of(), violations(Contact.class, "self.title = :year", filterCtx, false));
    assertEquals(List.of(), violations(Contact.class, ":year$code = 'a'", filterCtx, false));
    assertEquals(List.of(), violations(User.class, ":password = 'a'", filterCtx, false));
    assertEquals(
        List.of(), violations(Contact.class, ":__parent__$password = 'a'", parentFilterCtx, false));
    // but its special variables and parent are still checked, and it has no record to give
    assertEquals(
        List.of(PASSWORD),
        violations(Contact.class, ":__user__$password LIKE '$%'", filterCtx, false));
    assertEquals(
        List.of(PASSWORD),
        violations(Contact.class, ":__parent__$password LIKE '$%'", filterParentCtx, false));
    assertEquals(
        List.of(PASSWORD),
        violations(Contact.class, ":parentContext$password LIKE '$%'", filterParentCtx, false));
    assertEquals(
        List.of("model ScriptBindings can't be used"),
        violations(Contact.class, ":__this__ IS NOT NULL", filterCtx, false));

    // computed fields depending on a secret field are rejected
    var computedCtx =
        Map.<String, Object>of(
            "_model", SecretComputedModel.class.getName(), "secret", "top-secret");
    assertEquals(
        List.of("field SecretComputedModel.secret can't be used"),
        violations(Contact.class, ":summary = 'top-secret'", computedCtx, false));

    // without a _model, or with one that isn't found, the context holds no record: its names are
    // values the client sent, whatever the model being searched
    var unknownCtx = Map.<String, Object>of("_model", "unknown.Model", "id", 1L);
    assertEquals(
        List.of(),
        violations(User.class, "SUBSTRING(:password, 1, 1) = '$'", Map.of("id", 1L), false));
    assertEquals(
        List.of(),
        violations(
            User.class, "self.name = :password", Map.of("id", 1L, "password", "abc"), false));
    assertEquals(
        List.of(), violations(User.class, "SUBSTRING(:password, 1, 1) = '$'", unknownCtx, false));
    assertEquals(
        List.of(), violations(Contact.class, ":__this__ IS NOT NULL", Map.of("id", 1L), false));
    // but its special variables and parent are still checked
    assertEquals(
        List.of(PASSWORD),
        violations(
            Contact.class, ":__parent__$password LIKE '$%'", Map.of("_parent", userCtx), false));

    // application settings can't be bound, even by an admin
    assertEquals(
        List.of("variable __config__ can't be used"),
        violations(Contact.class, ":__config__$appName = 'a'", Map.of(), false));
    assertEquals(
        List.of("variable __config__ can't be used"),
        violations(Contact.class, ":__config__$appName = 'a'", Map.of(), true));
    // a context value named __config__ is read from the context, as ScriptBindings does
    assertEquals(
        List.of(),
        violations(Contact.class, ":__config__ = 'a'", Map.of("__config__", "a"), false));

    // plain values and id-only references stay allowed
    assertEquals(
        List.of(),
        violations(Contact.class, "self.title.code = :code", Map.of("code", "mr"), false));
    assertEquals(
        List.of(), violations(Contact.class, "self.createdBy = :createdBy", contactCtx, false));
  }

  private static void saveCustomModel(String name, String field, Class<?> target) {
    var model = new MetaJsonModel();
    model.setName(name);
    model.setTitle(name);
    var jsonField = new MetaJsonField();
    jsonField.setName(field);
    jsonField.setType("many-to-one");
    jsonField.setTargetModel(target.getName());
    jsonField.setModel(MetaJsonRecord.class.getName());
    jsonField.setModelField("attrs");
    model.addField(jsonField);
    var link = new MetaJsonField();
    link.setName("domainParamLink");
    link.setType("json-many-to-one");
    link.setTargetJsonModel(model);
    link.setModel(MetaJsonRecord.class.getName());
    link.setModelField("attrs");
    model.addField(link);
    JPA.save(model);
  }

  @Test
  void rejectsCustomFieldsOfCustomRecordsWhateverTheirCustomModel() {
    // two custom models with a field of the same name: the client picks the record's
    JPA.runInTransaction(
        () -> {
          saveCustomModel("domainParamOther", "domainParamUser", Contact.class);
          saveCustomModel("domainParamModel", "domainParamUser", User.class);
        });
    MetaStore.clear();
    try {
      var record = MetaJsonRecord.class.getName();
      var domain = ":$attrs$domainParamUser$password = 'a'";
      // the custom model named in the record's JSON
      assertEquals(
          List.of(PASSWORD),
          violations(
              Contact.class,
              domain,
              Map.of(
                  "_model",
                  record,
                  "attrs",
                  "{\"jsonModel\": \"domainParamModel\", \"domainParamUser\": {\"id\": 1}}"),
              false));
      // the custom model of the stored record
      assertEquals(
          List.of(PASSWORD),
          violations(Contact.class, domain, Map.of("_model", record, "id", 1L), false));
      // the custom model named in the context
      assertEquals(
          List.of(PASSWORD),
          violations(
              Contact.class,
              ":domainParamUser$password = 'a'",
              Map.of("_model", record, "jsonModel", "domainParamModel"),
              false));
      // a deep chain through a shared json-many-to-one stays deduplicated
      assertEquals(
          List.of(PASSWORD),
          violations(
              Contact.class,
              ":" + "domainParamLink$".repeat(25) + "domainParamUser$password = 'a'",
              Map.of("_model", record),
              false));
      // the reference itself stays allowed
      assertEquals(
          List.of(),
          violations(
              Contact.class,
              "self.createdBy = :domainParamUser",
              Map.of("_model", record, "jsonModel", "domainParamModel"),
              false));
    } finally {
      JPA.runInTransaction(
          () -> {
            JPA.all(MetaJsonField.class)
                .filter("self.name IN ('domainParamUser', 'domainParamLink')")
                .remove();
            JPA.all(MetaJsonModel.class)
                .filter("self.name IN ('domainParamOther', 'domainParamModel')")
                .remove();
          });
      MetaStore.clear();
    }
  }

  @Test
  void checkRejectsRestrictedModelsToOtherUsers() {
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () -> checkAs(user("domain-user", "users"), PERMISSION_DOMAIN));
    assertEquals("model Permission can't be used", e.getMessage());
  }

  @Test
  void checkRejectsRestrictedModelsWithoutUser() {
    // no user isn't an admin, even though no permission applies then
    AuthUtils.removeCurrentUser();
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () -> DomainChecker.check(JPA.all(Contact.class).filter(PERMISSION_DOMAIN), Map.of()));
    assertEquals("model Permission can't be used", e.getMessage());
  }

  @Test
  void checkAllowsRestrictedModelsToAdmin() {
    // the admin user, and any user of the admins group
    checkAs(user("admin", null), PERMISSION_DOMAIN);
    checkAs(user("domain-admin", "admins"), PERMISSION_DOMAIN);
  }

  @Test
  void checkRejectsSecretFieldsAndFunctionsToAdmin() {
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                checkAs(
                    user("domain-admin", "admins"),
                    "pg_sleep(1) IS NOT NULL AND self.createdBy.password LIKE '$%' AND "
                        + PERMISSION_DOMAIN));
    assertEquals(PG_SLEEP + "; " + PASSWORD, e.getMessage());
  }

  @Test
  void checkThrowsTheReasons() {
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                DomainChecker.check(
                    JPA.all(Contact.class).filter("my_function(self.firstName) IS NOT NULL"),
                    Map.of()));
    assertEquals("function my_function() is not allowed", e.getMessage());
  }
}
