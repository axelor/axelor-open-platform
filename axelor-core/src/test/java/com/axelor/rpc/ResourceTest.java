/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.rpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.axelor.TestingHelpers;
import com.axelor.auth.AuthUtils;
import com.axelor.auth.db.Permission;
import com.axelor.auth.db.User;
import com.axelor.auth.db.repo.UserRepository;
import com.axelor.db.JPA;
import com.axelor.test.db.Address;
import com.axelor.test.db.Circle;
import com.axelor.test.db.Contact;
import com.axelor.test.db.Title;
import com.axelor.test.db.repo.ContactRepository;
import com.google.inject.persist.Transactional;
import jakarta.inject.Inject;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.shiro.authz.UnauthorizedException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class ResourceTest extends RpcTest {

  @Inject Resource<Contact> resource;

  @Inject Resource<User> userResource;

  @Inject ContactRepository contacts;

  @Inject UserRepository users;

  @BeforeEach
  @Transactional
  public void ensureAuth() {
    ensureAuth("admin", "admin");
  }

  @AfterAll
  static void tearDown() {
    TestingHelpers.logout();
  }

  @Test
  public void testFields() throws Exception {

    Response res = resource.fields();

    assertNotNull(res);
    assertNotNull(res.getData());
    assertTrue(res.getData() instanceof Map);
  }

  @Test
  public void testSearch() throws Exception {

    Request req = fromJson("find3.json", Request.class);
    Response res = resource.search(req);

    assertNotNull(res);
    assertNotNull(res.getData());
    assertTrue(res.getData() instanceof List);
  }

  @Test
  @SuppressWarnings("all")
  @Transactional
  public void testAdd() throws Exception {

    Request req = fromJson("add2.json", Request.class);
    Response res = resource.save(req);

    assertNotNull(res);
    assertNotNull(res.getData());
    assertNotNull(res.getItem(0));
    assertTrue(res.getItem(0) instanceof Map);
    assertNotNull(((Map) res.getItem(0)).get("id"));

    Contact p = JPA.em().find(Contact.class, ((Map) res.getItem(0)).get("id"));

    assertEquals(Title.class, p.getTitle().getClass());
    assertEquals(Address.class, p.getAddresses().getFirst().getClass());
    assertEquals(Circle.class, p.getCircles().iterator().next().getClass());
    assertEquals(LocalDate.class, p.getDateOfBirth().getClass());

    assertEquals("mr", p.getTitle().getCode());
    assertEquals("France", p.getAddresses().getFirst().getCountry().getName());
    assertEquals("family", p.getCircles().iterator().next().getCode());
    assertEquals("1977-05-01", p.getDateOfBirth().toString());
  }

  @Test
  @SuppressWarnings("all")
  @Transactional
  public void testUpdate() throws Exception {

    Contact c = contacts.all().fetchOne();
    Map<String, Object> data = new HashMap<>();

    data.put("id", c.getId());
    data.put("version", c.getVersion());
    data.put("firstName", "jack");
    data.put("lastName", "sparrow");

    String json = toJson(Map.of("data", data));

    Request req = fromJson(json, Request.class);
    Response res = resource.save(req);

    assertNotNull(res);
    assertNotNull(res.getData());
    assertNotNull(res.getItem(0));
    assertTrue(res.getItem(0) instanceof Map);
    assertNotNull(((Map) res.getItem(0)).get("id"));

    Contact contact = JPA.em().find(Contact.class, ((Map) res.getItem(0)).get("id"));

    assertEquals("jack", contact.getFirstName());
    assertEquals("sparrow", contact.getLastName());
  }

  @Test
  public void testCopy() {

    Contact c = contacts.all().filter("firstName = ?", "James").fetchOne();
    c.setCid(1L);
    Contact n = contacts.copy(c, true);

    assertNotSame(c, n);
    assertNull(n.getCid());
    assertNotSame(c.getAddresses(), n.getAddresses());
    assertEquals(c.getAddresses().size(), n.getAddresses().size());

    assertSame(c, c.getAddresses().getFirst().getContact());
    assertSame(n, n.getAddresses().getFirst().getContact());
  }

  @Test
  public void testCopyRequiresReadPermission() {
    // may create any contact, but only read the ones named "copy-readable"
    User user =
        JPA.callInTransaction(
            () -> {
              Permission read = new Permission("test.copy.read.readable");
              read.setObject(Contact.class.getName());
              read.setCanRead(true);
              read.setCondition("self.lastName = 'copy-readable'");

              Permission create = new Permission("test.copy.create.all");
              create.setObject(Contact.class.getName());
              create.setCanCreate(true);

              User u = new User("copy-user", "Copy user");
              u.setPassword("copy-user");
              u.addPermission(read);
              u.addPermission(create);
              return users.save(u);
            });
    Long readable =
        JPA.callInTransaction(() -> JPA.save(new Contact("Copy", "copy-readable")).getId());
    Long hidden = JPA.callInTransaction(() -> JPA.save(new Contact("Copy", "copy-hidden")).getId());

    AuthUtils.setCurrentUser(user);
    try {
      assertEquals(Response.STATUS_SUCCESS, resource.copy(readable).getStatus());
      assertThrows(UnauthorizedException.class, () -> resource.copy(hidden));
    } finally {
      AuthUtils.removeCurrentUser();
    }
  }

  private static Request massUpdateRequest(Long id, String key, Object value) {
    return massUpdateRequest("self.id = " + id, key, value);
  }

  private static Request massUpdateRequest(String domain, String key, Object value) {
    Map<String, Object> values = new HashMap<>();
    values.put(key, value);
    Request req = new Request();
    req.setData(new HashMap<>(Map.of("_domain", domain)));
    req.setRecords(List.of(values));
    return req;
  }

  @Test
  public void testUpdateMass() {
    Long id = contacts.all().fetchOne().getId();

    Response res = resource.updateMass(massUpdateRequest(id, "proEmail", "mass@update.test"));

    assertEquals(Response.STATUS_SUCCESS, res.getStatus());
    assertEquals(
        "mass@update.test",
        JPA.em()
            .createQuery("SELECT self.proEmail FROM Contact self WHERE self.id = :id", String.class)
            .setParameter("id", id)
            .getSingleResult());
  }

  @ParameterizedTest
  @ValueSource(strings = {"self.proEmail", "`proEmail`", "proEmail /**/", " proEmail", "unknown"})
  public void testUpdateMassRejectsUnknownFields(String key) {
    Long id = contacts.all().fetchOne().getId();

    assertThrows(
        IllegalArgumentException.class,
        () -> resource.updateMass(massUpdateRequest(id, key, "mass@update.test")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"id", "version", "notes", "addresses", "circles"})
  public void testUpdateMassRejectsNonUpdatableFields(String key) {
    Long id = contacts.all().fetchOne().getId();

    assertThrows(
        IllegalArgumentException.class,
        () -> resource.updateMass(massUpdateRequest(id, key, null)));
  }

  @Test
  public void testUpdateMassRejectsUserPassword() {
    Long id = users.findByCode("admin").getId();

    assertThrows(
        UnauthorizedException.class,
        () -> userResource.updateMass(massUpdateRequest(id, "password", "secret")));
    assertThrows(
        IllegalArgumentException.class,
        () -> userResource.updateMass(massUpdateRequest(id, "self.password", "secret")));
  }

  /** A user who can read every contact, but write only the ones named "mass-own". */
  private User massUpdateUser() {
    return JPA.callInTransaction(
        () -> {
          User user = users.findByCode("mass-user");
          if (user != null) {
            return user;
          }

          Permission read = new Permission("test.mass.read.all");
          read.setObject(Contact.class.getName());
          read.setCanRead(true);

          Permission write = new Permission("test.mass.write.own");
          write.setObject(Contact.class.getName());
          write.setCanWrite(true);
          write.setCondition("self.lastName = 'mass-own'");

          user = new User("mass-user", "Mass user");
          user.setPassword("mass-user");
          user.addPermission(read);
          user.addPermission(write);
          return users.save(user);
        });
  }

  private static Long newContact(String lastName) {
    return JPA.callInTransaction(() -> JPA.save(new Contact("Mass", lastName)).getId());
  }

  private static Object contactField(Long id, String field) {
    return JPA.em()
        .createQuery("SELECT self.%s FROM Contact self WHERE self.id = :id".formatted(field))
        .setParameter("id", id)
        .getSingleResult();
  }

  private Response massUpdateAs(User user, List<Long> ids, String key, Object value) {
    String domain =
        "self.id IN (%s)".formatted(String.join(", ", ids.stream().map(String::valueOf).toList()));
    Request req = massUpdateRequest(domain, key, value);

    AuthUtils.setCurrentUser(user);
    try {
      return resource.updateMass(req);
    } finally {
      AuthUtils.removeCurrentUser();
    }
  }

  @Test
  public void testUpdateMassChecksWritePermissionBefore() {
    User user = massUpdateUser();
    Long own = newContact("mass-own");
    Long other = newContact("mass-other");

    assertThrows(
        UnauthorizedException.class,
        () -> massUpdateAs(user, List.of(own, other), "phone", "before"));
    assertNull(contactField(own, "phone"));
    assertNull(contactField(other, "phone"));
  }

  @Test
  public void testUpdateMassChecksWritePermissionAfter() {
    User user = massUpdateUser();
    Long own = newContact("mass-own");

    assertThrows(
        UnauthorizedException.class,
        () -> massUpdateAs(user, List.of(own), "lastName", "mass-moved"));
    assertEquals("mass-own", contactField(own, "lastName"));
  }

  @Test
  public void testUpdateMassOnWritableRecords() {
    User user = massUpdateUser();
    Long own = newContact("mass-own");

    Response res = massUpdateAs(user, List.of(own), "phone", "writable");

    assertEquals(Response.STATUS_SUCCESS, res.getStatus());
    assertEquals("writable", contactField(own, "phone"));
  }

  @Test
  public void testUpdateMassOnRecordMatchingTwice() {
    User user = massUpdateUser();
    Long own =
        JPA.callInTransaction(
            () -> {
              Contact contact = new Contact("Mass", "mass-own");
              contact.addCircle(JPA.save(new Circle("mass-a", "Mass A")));
              contact.addCircle(JPA.save(new Circle("mass-b", "Mass B")));
              return JPA.save(contact).getId();
            });

    // the record matches through both circles, and the sort keeps both rows
    Request req =
        massUpdateRequest(
            "self.id = %d AND self.circles[].code IN ('mass-a', 'mass-b')".formatted(own),
            "phone",
            "twice");
    req.setSortBy(List.of("circles.code"));

    AuthUtils.setCurrentUser(user);
    try {
      assertEquals(Response.STATUS_SUCCESS, resource.updateMass(req).getStatus());
    } finally {
      AuthUtils.removeCurrentUser();
    }
    assertEquals("twice", contactField(own, "phone"));
  }

  @Test
  public void testSearchWithUnconditionalAndConditionalReadPermissions() {
    // can read every contact, and also the ones named "search-own" through a condition
    User user =
        JPA.callInTransaction(
            () -> {
              Permission all = new Permission("test.search.read.all");
              all.setObject(Contact.class.getName());
              all.setCanRead(true);

              Permission own = new Permission("test.search.read.own");
              own.setObject(Contact.class.getName());
              own.setCanRead(true);
              own.setCondition("self.lastName = 'search-own'");

              User u = new User("search-user", "Search user");
              u.setPassword("search-user");
              u.addPermission(all);
              u.addPermission(own);
              return users.save(u);
            });
    Long own = JPA.callInTransaction(() -> JPA.save(new Contact("Search", "search-own")).getId());
    Long other =
        JPA.callInTransaction(() -> JPA.save(new Contact("Search", "search-other")).getId());

    Request req = new Request();
    req.setData(new HashMap<>(Map.of("_domain", "self.id IN (%d, %d)".formatted(own, other))));
    req.setFields(List.of("lastName"));

    AuthUtils.setCurrentUser(user);
    try {
      Response res = resource.search(req);
      assertEquals(2, ((List<?>) res.getData()).size());
    } finally {
      AuthUtils.removeCurrentUser();
    }
  }
}
