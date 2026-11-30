/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.rpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.axelor.db.JPA;
import com.axelor.rpc.filter.Filter;
import com.axelor.rpc.filter.JPQLFilter;
import com.axelor.test.db.Contact;
import com.axelor.test.db.SecureEntity;
import com.axelor.test.db.Title;
import com.google.inject.persist.Transactional;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** A client domain is ANDed with the permission filter and must not get past it. */
class CriteriaDomainTest extends RpcTest {

  private static final String ESCAPING_DOMAIN = "1=1)) OR ((1=1";

  private Filter permission;

  @Inject private Resource<Contact> resource;

  @BeforeEach
  @Transactional
  void createContacts() {
    for (var i = 0; i < 3; i++) {
      var contact = new Contact();
      contact.setFirstName("Domain" + i);
      contact.setLastName("Test" + i);
      JPA.save(contact);
    }
    // stands in for the row-level filter JpaSecurity gives: one row
    permission = new JPQLFilter("self.id = ?", JPA.all(Contact.class).fetchOne().getId());
  }

  private static Request request(Map<String, Object> data) {
    var request = new Request();
    request.setModel(Contact.class.getName());
    request.setData(data);
    return request;
  }

  /** Domains trying to change data: HQL statements, which a condition can't hold, or raw SQL. */
  static Stream<String> dataChanges() {
    return Stream.of(
        // HQL statements in a condition
        "EXISTS (DELETE FROM Contact c)",
        "self.id IN (UPDATE Contact c SET c.firstName = 'x')",
        "EXISTS (INSERT INTO Title (code, name) VALUES ('x', 'x'))",
        "EXISTS (WITH x AS (DELETE FROM Contact c) SELECT 1 FROM x)",
        "self.id = 1 OR (UPDATE Contact c SET c.firstName = 'x') IS NOT NULL",
        "self.id = 1; DELETE FROM Contact c",
        "TRUNCATE Contact",
        "`DELETE`(1) IS NOT NULL",
        // raw SQL
        "sql('(DELETE FROM contact_contact RETURNING 1)') IS NOT NULL",
        "function('query_to_xml', 'DELETE FROM contact_contact', true, true, '') IS NOT NULL",
        "dblink('dbname=x', 'UPDATE contact_contact SET first_name = last_name') IS NOT NULL",
        "column(self.'id IS NOT NULL; DELETE FROM contact_contact') IS NOT NULL");
  }

  @ParameterizedTest
  @MethodSource("dataChanges")
  void rejectsDataChanges(String domain) {
    var contacts = contacts();
    var titles = titles();

    var request = request(Map.of("_domain", domain));
    assertThrows(IllegalArgumentException.class, () -> resource.search(request));

    assertEquals(contacts, contacts());
    assertEquals(titles, titles());
  }

  private static List<String> contacts() {
    return JPA.all(Contact.class).order("id").fetch().stream()
        .map(c -> c.getId() + ":" + c.getFirstName())
        .toList();
  }

  private static List<String> titles() {
    return JPA.all(Title.class).order("id").fetch().stream()
        .map(t -> t.getId() + ":" + t.getName())
        .toList();
  }

  @Test
  void rejectsSecretFieldInActionRequest() {
    // controllers rebuild the query of a grid from the criteria an action sends
    var request = new ActionRequest();
    request.setModel(Contact.class.getName());
    request.setData(Map.of("_domain", "SUBSTRING(self.createdBy.password, 1, 1) = '$'"));
    var e = assertThrows(IllegalArgumentException.class, request::getCriteria);
    assertEquals("field User.password can't be used", e.getCause().getMessage());
    // the rejected criteria isn't kept
    assertThrows(IllegalArgumentException.class, request::getCriteria);
  }

  @Test
  void rejectsSecretFieldWhenParsedDirectly() {
    var data = Map.<String, Object>of("_domain", "SUBSTRING(self.createdBy.password, 1, 1) = '$'");
    var request = request(data);

    var fromRequest = assertThrows(IllegalArgumentException.class, () -> Criteria.parse(request));
    assertEquals("field User.password can't be used", fromRequest.getCause().getMessage());

    var raw =
        Map.<String, Object>of(
            "operator", "and", "criteria", List.of(), "_domain", data.get("_domain"));
    var fromRaw =
        assertThrows(
            IllegalArgumentException.class, () -> Criteria.parse(raw, Contact.class, false));
    assertEquals("field User.password can't be used", fromRaw.getCause().getMessage());
  }

  @Test
  void rejectsSecretFieldWhenModelIsMissingOrNotEntity() {
    var data = Map.<String, Object>of("_domain", "SUBSTRING(self.createdBy.password, 1, 1) = '$'");

    var withoutModel = new ActionRequest();
    withoutModel.setData(data);
    var e1 =
        assertThrows(
            IllegalArgumentException.class,
            () -> withoutModel.getCriteria().createQuery(Contact.class));
    assertEquals("field User.password can't be used", e1.getCause().getMessage());

    var nonEntityModel = new ActionRequest();
    nonEntityModel.setModel(String.class.getName());
    nonEntityModel.setData(data);
    var e2 =
        assertThrows(
            IllegalArgumentException.class,
            () -> nonEntityModel.getCriteria().createQuery(Contact.class));
    assertEquals("field User.password can't be used", e2.getCause().getMessage());
  }

  @Test
  void rejectsSecretFieldWhenQueryModelDiffersFromParsedModel() {
    // code is a plain field of Title, the model the request is parsed on, and a secret one of
    // SecureEntity, the model queried
    var request = new Request();
    request.setModel(Title.class.getName());
    request.setData(Map.of("_domain", "self.code = 'x'"));
    var criteria = request.getCriteria();
    criteria.createQuery(Title.class);
    var e =
        assertThrows(
            IllegalArgumentException.class, () -> criteria.createQuery(SecureEntity.class));
    assertEquals("field SecureEntity.code can't be used", e.getCause().getMessage());
  }

  @Test
  void rejectsDomainEscapingPermissionFilter() {
    var request = request(Map.of("_domain", ESCAPING_DOMAIN));
    assertThrows(IllegalArgumentException.class, request::getCriteria);
  }

  @Test
  void rejectsDomainsEntryEscapingPermissionFilter() {
    var request =
        request(
            Map.of("criteria", List.of(), "_domains", List.of(Map.of("domain", ESCAPING_DOMAIN))));
    assertThrows(IllegalArgumentException.class, request::getCriteria);
  }

  @Test
  void rejectsDomainsEntriesEscapingPermissionFilterViaSplitComment() {
    var request =
        request(
            Map.of(
                "criteria",
                List.of(),
                "_domains",
                List.of(
                    Map.of("domain", "1=1 /*"),
                    Map.of("domain", "' */ )) OR ((1=1 AND /* '"),
                    Map.of("domain", "*/ 1=1"))));
    assertThrows(IllegalArgumentException.class, request::getCriteria);
  }

  @Test
  void rejectsDomainsEntriesEscapingPermissionFilterViaEscapedQuote() {
    var request =
        request(
            Map.of(
                "criteria",
                List.of(),
                "_domains",
                List.of(
                    Map.of("domain", "self.firstName != \"abc\\\""),
                    Map.of("domain", "'\")) OR ((1=1 /*' = 'a' /* */"))));
    assertThrows(IllegalArgumentException.class, request::getCriteria);
  }

  @Test
  void rejectsDomainsEntriesEscapingPermissionFilterViaJavaDoubleQuotedString() {
    var request =
        request(
            Map.of(
                "criteria",
                List.of(),
                "_domains",
                List.of(
                    Map.of("domain", "self.firstName != j\"\""),
                    Map.of("domain", "\")) OR ((1=1 /* '\" = 'a' /* */"))));
    assertThrows(IllegalArgumentException.class, request::getCriteria);
  }

  @Test
  @Transactional
  void keepsPermissionFilterWithValidDomain() {
    var request = request(Map.of("_domain", "(self.firstName IS NOT NULL OR self.lastName = ')')"));
    assertEquals(1, request.getCriteria().createQuery(Contact.class, permission).count());
  }
}
