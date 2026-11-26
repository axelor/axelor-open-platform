/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.axelor.JpaTest;
import com.axelor.TestingHelpers;
import com.axelor.auth.db.Group;
import com.axelor.auth.db.Permission;
import com.axelor.auth.db.Role;
import com.axelor.auth.db.User;
import com.axelor.auth.db.repo.UserRepository;
import com.axelor.db.JPA;
import com.axelor.db.JpaSecurity.AccessType;
import com.axelor.rpc.filter.Filter;
import com.google.inject.persist.Transactional;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.util.List;
import org.apache.shiro.authc.IncorrectCredentialsException;
import org.apache.shiro.authc.SimpleAuthenticationInfo;
import org.apache.shiro.authc.UsernamePasswordToken;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class AuthTest extends JpaTest {

  private static final String USER_MODEL = User.class.getName();
  private static final String AUTH_PACKAGE = "com.axelor.auth.db.*";
  private static final String OWN = "self.code = ?";

  @Inject private AuthService authService;

  @Inject private AuthSecurity authSecurity;

  @Inject private UserRepository users;

  @BeforeEach
  @Transactional
  public void setUp() {
    if (users.all().count() == 0) {
      createDemoData();
    }
  }

  @AfterAll
  public static void tearDown() {
    TestingHelpers.logout();
  }

  private void createDemoData() {

    User admin = new User("admin", "Administrator");
    User demo = new User("demo", "Demo");
    User guest = new User("guest", "Guest");

    admin.setPassword("admin");
    demo.setPassword("demo");
    guest.setPassword("guest");

    Group adminGroup = new Group("admins", "Administrators");
    Group userGroup = new Group("users", "Users");

    admin.setGroup(adminGroup);
    demo.setGroup(userGroup);
    guest.setGroup(userGroup);

    authService.encrypt(admin);
    authService.encrypt(demo);
    authService.encrypt(guest);

    users.save(admin);
    users.save(demo);
    users.save(guest);

    Role superUserRole = new Role("super.user");
    Role normalUserRole = new Role("normal.user");
    Role guestUserRole = new Role("guest.user");

    Permission grantAll = new Permission("grant.all");
    grantAll.setObject("com.axelor.auth.db.*");
    grantAll.setCanCreate(true);
    grantAll.setCanRead(true);
    grantAll.setCanWrite(true);
    grantAll.setCanRemove(true);
    grantAll.setCanExport(true);

    Permission grantRead = new Permission("grant.read");
    grantRead.setObject("com.axelor.auth.db.User");
    grantRead.setCanCreate(false);
    grantRead.setCanRead(true);
    grantRead.setCanWrite(false);
    grantRead.setCanRemove(false);
    grantRead.setCanExport(false);

    Permission grantReadSelf = new Permission("grant.read.self");
    grantReadSelf.setObject("com.axelor.auth.db.User");
    grantReadSelf.setCanCreate(false);
    grantReadSelf.setCanRead(true);
    grantReadSelf.setCanWrite(false);
    grantReadSelf.setCanRemove(false);
    grantReadSelf.setCanExport(false);
    grantReadSelf.setCondition("self.code = ?");
    grantReadSelf.setConditionParams("__user__.code");

    Permission grantWriteSelf = new Permission("grant.write.self");
    grantWriteSelf.setObject("com.axelor.auth.db.User");
    grantWriteSelf.setCanCreate(false);
    grantWriteSelf.setCanRead(true);
    grantWriteSelf.setCanWrite(true);
    grantWriteSelf.setCanRemove(false);
    grantWriteSelf.setCanExport(false);
    grantWriteSelf.setCondition("self.code = ?");
    grantWriteSelf.setConditionParams("__user__.code");

    superUserRole.addPermission(grantAll);
    normalUserRole.addPermission(grantWriteSelf);
    normalUserRole.addPermission(grantReadSelf);
    guestUserRole.addPermission(grantReadSelf);

    adminGroup.addRole(superUserRole);
    userGroup.addRole(normalUserRole);

    guest.addRole(guestUserRole);

    users.save(admin);
    users.save(demo);
    users.save(guest);
  }

  @Test
  public void testSuperUser() {
    login("admin", "admin");
    superUserTest();
  }

  @Transactional
  public void superUserTest() {
    var user = AuthUtils.getUser();
    assertNotNull(user);
    assertEquals("admin", user.getCode());

    // ensure has super user role
    assertTrue(authSecurity.hasRole("super.user"));

    // check that super use has full permissions
    assertTrue(authSecurity.isPermitted(AccessType.READ, User.class));
    assertTrue(authSecurity.isPermitted(AccessType.WRITE, Group.class));
    assertTrue(authSecurity.isPermitted(AccessType.CREATE, Role.class));
    assertTrue(authSecurity.isPermitted(AccessType.REMOVE, Permission.class));
  }

  @Test
  public void testNormalUser() {
    login("demo", "demo");
    normalUserTest();
  }

  @Transactional
  public void normalUserTest() {
    // ensure has super user role
    assertTrue(authSecurity.hasRole("normal.user"));

    // but not super user role
    assertFalse(authSecurity.hasRole("super.user"));

    // check if has read access to User model
    assertTrue(authSecurity.isPermitted(AccessType.READ, User.class));

    // check if no other models are accessible
    assertFalse(authSecurity.isPermitted(AccessType.READ, Group.class));
    assertFalse(authSecurity.isPermitted(AccessType.READ, Role.class));
    assertFalse(authSecurity.isPermitted(AccessType.READ, Permission.class));

    // check if can update own user instance
    assertTrue(
        authSecurity.isPermitted(AccessType.WRITE, User.class, users.findByCode("demo").getId()));
    // but not others
    assertFalse(
        authSecurity.isPermitted(AccessType.WRITE, User.class, users.findByCode("admin").getId()));
  }

  @Test
  public void testGuestUser() {
    login("guest", "guest");
    guestUserTest();
  }

  @Transactional
  public void guestUserTest() {
    // ensure has super user role
    assertTrue(authSecurity.hasRole("guest.user"));

    // but not super user role
    assertFalse(authSecurity.hasRole("super.user"));

    // check if has read access to User model
    assertTrue(authSecurity.isPermitted(AccessType.READ, User.class));
    // and can only read self record
    assertTrue(
        authSecurity.isPermitted(AccessType.READ, User.class, users.findByCode("guest").getId()));
    // and not others
    assertFalse(
        authSecurity.isPermitted(AccessType.READ, User.class, users.findByCode("demo").getId()));

    // check if no other models are accessible
    assertFalse(authSecurity.isPermitted(AccessType.READ, Group.class));
    assertFalse(authSecurity.isPermitted(AccessType.READ, Role.class));
    assertFalse(authSecurity.isPermitted(AccessType.READ, Permission.class));

    // check if can update own user instance
    assertTrue(
        authSecurity.isPermitted(AccessType.WRITE, User.class, users.findByCode("guest").getId()));
    // but not others
    assertFalse(
        authSecurity.isPermitted(AccessType.WRITE, User.class, users.findByCode("demo").getId()));
  }

  @Test
  public void testEncrypt() {
    login("demo", "demo");
    encryptTest();
  }

  @Transactional
  public void encryptTest() {

    EntityManager em = getEntityManager();
    User user = users.all().filter("self.code = ?", "demo").fetchOne();

    assertNotNull(user);

    User current = AuthUtils.getUser();

    assertTrue(em.contains(current));

    em.clear();

    assertFalse(em.contains(current));

    User user2 = new User();
    user2.setCode("demo2");
    user2.setName("Demo2");
    user2.setPassword("demo2");

    authService.encrypt(user2);

    users.save(user2);

    assertNotNull(user2.getCreatedBy());

    assertTrue(authService.match("demo2", user2.getPassword()));
  }

  @Test
  public void testMatchRejectsEmptyValues() {
    String hash = authService.encrypt("secret");

    assertTrue(authService.match("secret", hash));
    assertFalse(authService.match("wrong", hash));

    assertFalse(authService.match("", ""));
    assertFalse(authService.match(null, null));
    assertFalse(authService.match("", null));
    assertFalse(authService.match(null, ""));
    assertFalse(authService.match("secret", ""));
    assertFalse(authService.match("secret", null));
    assertFalse(authService.match("", hash));
    assertFalse(authService.match(null, hash));
  }

  @Test
  public void testAuthMatcherRejectsEmptyCredentials() {
    var matcher = new AuthRealm.AuthMatcher();
    String hash = authService.encrypt("secret");

    assertTrue(
        matcher.doCredentialsMatch(
            new UsernamePasswordToken("demo", "secret"),
            new SimpleAuthenticationInfo("demo", hash, "test")));

    assertCredentialsRejected(matcher, "", "");
    assertCredentialsRejected(matcher, null, null);
    assertCredentialsRejected(matcher, "", null);
    assertCredentialsRejected(matcher, null, "");
    assertCredentialsRejected(matcher, "secret", "");
    assertCredentialsRejected(matcher, "secret", null);
    assertCredentialsRejected(matcher, "", hash);
    assertCredentialsRejected(matcher, null, hash);
    assertCredentialsRejected(matcher, "wrong", hash);
  }

  private void assertCredentialsRejected(
      AuthRealm.AuthMatcher matcher, String password, String saved) {
    var token = new UsernamePasswordToken("demo", password);
    var info = new SimpleAuthenticationInfo("demo", saved, "test");
    assertThrows(
        IncorrectCredentialsException.class, () -> matcher.doCredentialsMatch(token, info));
  }

  @Test
  public void testLoginRejectsEmptyPassword() {
    JPA.runInTransaction(
        () -> {
          User noPassUser = new User("nopass", "NoPass");
          noPassUser.setPassword(null);
          users.save(noPassUser);
        });

    assertThrows(IncorrectCredentialsException.class, () -> login("nopass", ""));
    assertThrows(IncorrectCredentialsException.class, () -> login("nopass", null));
    assertThrows(IncorrectCredentialsException.class, () -> login("nopass", "secret"));
  }

  private static Permission readUsers(String name, String object, String condition) {
    Permission permission = new Permission(name);
    permission.setObject(object);
    permission.setCanRead(true);
    permission.setCondition(condition);
    if (OWN.equals(condition)) {
      permission.setConditionParams("__user__.code");
    }
    return permission;
  }

  /** Creates a user with the given permissions, on the user and on a role of the user's group. */
  private User userWith(String code, List<Permission> onUser, List<Permission> onGroupRole) {
    return JPA.callInTransaction(
        () -> {
          User user = new User(code, code);
          user.setPassword(code);
          onUser.forEach(permission -> user.addPermission(JPA.save(permission)));
          if (!onGroupRole.isEmpty()) {
            Role role = new Role(code + ".role");
            onGroupRole.forEach(permission -> role.addPermission(JPA.save(permission)));
            Group group = new Group(code, code);
            group.addRole(JPA.save(role));
            user.setGroup(JPA.save(group));
          }
          return users.save(user);
        });
  }

  private Filter readFilterAs(User user, Long... ids) {
    AuthUtils.setCurrentUser(user);
    try {
      return authSecurity.getFilter(AccessType.READ, User.class, ids);
    } finally {
      AuthUtils.removeCurrentUser();
    }
  }

  @Test
  public void testFilterWithUnconditionalPermission() {
    Long admin = users.findByCode("admin").getId();

    List<User> usersWithUnconditional =
        List.of(
            // conditional on the user, unconditional on a role of the group
            userWith(
                "filter-levels",
                List.of(readUsers("filter.levels.own", USER_MODEL, OWN)),
                List.of(readUsers("filter.levels.all", USER_MODEL, null))),
            // conditional on the model, unconditional on its package
            userWith(
                "filter-wildcard",
                List.of(
                    readUsers("filter.wildcard.own", USER_MODEL, OWN),
                    readUsers("filter.wildcard.all", AUTH_PACKAGE, null)),
                List.of()),
            // unconditional on the model, conditional on its package
            userWith(
                "filter-wildcard-own",
                List.of(
                    readUsers("filter.wildcard-own.all", USER_MODEL, null),
                    readUsers("filter.wildcard-own.own", AUTH_PACKAGE, OWN)),
                List.of()),
            // a blank condition is no condition
            userWith(
                "filter-blank",
                List.of(
                    readUsers("filter.blank.own", USER_MODEL, OWN),
                    readUsers("filter.blank.all", USER_MODEL, " ")),
                List.of()));

    for (User user : usersWithUnconditional) {
      // permissions are combined with OR: the one without condition grants every record
      assertNull(readFilterAs(user), user.getCode());
      assertEquals(1, readFilterAs(user, admin).build(User.class).count(), user.getCode());
    }
  }

  @Test
  public void testFilterWithConditionalPermissionsOnly() {
    Long admin = users.findByCode("admin").getId();
    User user =
        userWith("filter-own", List.of(readUsers("filter.own", USER_MODEL, OWN)), List.of());

    Filter filter = readFilterAs(user);
    assertNotNull(filter);
    assertEquals(1, filter.build(User.class).count());
    assertEquals(user.getId(), filter.build(User.class).fetchOne().getId());
    assertEquals(0, readFilterAs(user, admin).build(User.class).count());
  }
}
