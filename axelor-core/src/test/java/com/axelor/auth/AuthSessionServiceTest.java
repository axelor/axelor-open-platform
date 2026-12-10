/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.axelor.JpaTest;
import com.axelor.JpaTestModule;
import com.axelor.auth.db.User;
import com.axelor.auth.db.repo.UserRepository;
import com.axelor.auth.web.UserController;
import com.axelor.db.JPA;
import com.axelor.rpc.ActionRequest;
import com.axelor.rpc.ActionResponse;
import com.axelor.test.GuiceModules;
import jakarta.inject.Inject;
import java.io.Serializable;
import java.util.List;
import java.util.Map;
import org.apache.shiro.mgt.DefaultSecurityManager;
import org.apache.shiro.session.mgt.DefaultSessionManager;
import org.apache.shiro.session.mgt.SimpleSession;
import org.apache.shiro.session.mgt.eis.MemorySessionDAO;
import org.apache.shiro.session.mgt.eis.SessionDAO;
import org.apache.shiro.subject.SimplePrincipalCollection;
import org.apache.shiro.subject.Subject;
import org.apache.shiro.subject.support.DefaultSubjectContext;
import org.apache.shiro.util.ThreadContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@GuiceModules(AuthSessionServiceTest.SessionTestModule.class)
class AuthSessionServiceTest extends JpaTest {

  public static class SessionTestModule extends JpaTestModule {

    @Override
    protected void configure() {
      super.configure();
      bind(SessionDAO.class).toInstance(new MemorySessionDAO());
    }
  }

  @Inject private AuthSessionService sessionService;
  @Inject private SessionDAO sessionDAO;
  @Inject private UserRepository users;

  private DefaultSecurityManager securityManager;

  @BeforeEach
  void setupShiro() {
    for (var s : List.copyOf(sessionDAO.getActiveSessions())) {
      sessionDAO.delete(s);
    }
    var sessionManager = new DefaultSessionManager();
    sessionManager.setSessionDAO(sessionDAO);
    sessionManager.setSessionValidationSchedulerEnabled(false);
    securityManager = new DefaultSecurityManager();
    securityManager.setSessionManager(sessionManager);
    ThreadContext.bind(securityManager);
  }

  @AfterEach
  void tearDownShiro() {
    ThreadContext.remove();
    AuthUtils.removeCurrentUser();
  }

  private Serializable createSessionFor(User user) {
    SimpleSession session = new SimpleSession();
    SimplePrincipalCollection principals = new SimplePrincipalCollection();
    principals.add(user.getCode(), "test");
    principals.add(user.getId(), "test");
    session.setAttribute(DefaultSubjectContext.PRINCIPALS_SESSION_KEY, principals);
    return sessionDAO.create(session);
  }

  private void bindSubject(User user, Serializable sessionId) {
    Subject subject =
        new Subject.Builder(securityManager)
            .sessionId(sessionId)
            .authenticated(true)
            .buildSubject();
    ThreadContext.bind(subject);
    AuthUtils.setCurrentUser(user);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> firstResponseEntry(ActionResponse response) {
    return ((List<Map<String, Object>>) response.getData()).get(0);
  }

  private static ActionRequest actionRequest(Long userId, String sessionHandle) {
    var req = new ActionRequest();
    req.setModel(User.class.getName());
    req.setData(Map.of("context", Map.of("id", userId, "_sessionId", sessionHandle)));
    return req;
  }

  @Test
  void shouldExposeOpaqueHandleInsteadOfRawSessionId() {
    User alice = JPA.callInTransaction(() -> users.save(new User("alice-sessions", "Alice")));
    User bob = JPA.callInTransaction(() -> users.save(new User("bob-sessions", "Bob")));

    Serializable aliceSid = createSessionFor(alice);
    Serializable bobSid = createSessionFor(bob);

    List<UserSession> aliceSessions = sessionService.getSessionsData(alice);
    assertEquals(1, aliceSessions.size());

    String handle = aliceSessions.get(0).id();
    assertNotEquals(aliceSid.toString(), handle, "must not expose raw session ID");
    assertEquals(AuthSessionService.hashSessionId(aliceSid.toString()), handle);

    var found = sessionService.findActiveSession(alice, handle);
    assertTrue(found.isPresent());
    assertEquals(aliceSid, found.get().getId());

    assertTrue(sessionService.findActiveSession(alice, aliceSid.toString()).isEmpty());

    String bobHandle = sessionService.getSessionsData(bob).get(0).id();
    assertNotEquals(bobSid.toString(), bobHandle);
    assertTrue(sessionService.findActiveSession(alice, bobHandle).isEmpty());
  }

  @Test
  void terminateSessionShouldRequireOpaqueHandleAndAuthorizeCaller() {
    User alice = JPA.callInTransaction(() -> users.save(new User("alice-revoke", "Alice Revoke")));
    User bob = JPA.callInTransaction(() -> users.save(new User("bob-revoke", "Bob Revoke")));

    Serializable aliceCurrentSid = createSessionFor(alice);
    Serializable aliceOtherSid = createSessionFor(alice);
    Serializable bobSid = createSessionFor(bob);

    String aliceCurrentHandle = AuthSessionService.hashSessionId(aliceCurrentSid.toString());
    String aliceOtherHandle = AuthSessionService.hashSessionId(aliceOtherSid.toString());
    String bobHandle = AuthSessionService.hashSessionId(bobSid.toString());

    bindSubject(alice, aliceCurrentSid);
    var controller = new UserController();

    // 1. Passing raw session ID is rejected
    var rawRes = new ActionResponse();
    controller.terminateSession(actionRequest(alice.getId(), aliceOtherSid.toString()), rawRes);
    assertNotNull(firstResponseEntry(rawRes).get("error"));
    assertEquals(2, sessionService.getActiveSessions(alice).size());

    // 2. Revoking current session is rejected
    var selfRes = new ActionResponse();
    controller.terminateSession(actionRequest(alice.getId(), aliceCurrentHandle), selfRes);
    assertNotNull(firstResponseEntry(selfRes).get("error"));
    assertEquals(2, sessionService.getActiveSessions(alice).size());

    // 3. Non-admin Alice cannot revoke Bob's session (even with valid Bob handle)
    var crossUserRes = new ActionResponse();
    controller.terminateSession(actionRequest(bob.getId(), bobHandle), crossUserRes);
    assertNotNull(firstResponseEntry(crossUserRes).get("error"));
    assertEquals(1, sessionService.getActiveSessions(bob).size());

    // 4. Alice cannot revoke Bob's session by passing her own user ID with Bob's handle
    var mismatchedRes = new ActionResponse();
    controller.terminateSession(actionRequest(alice.getId(), bobHandle), mismatchedRes);
    assertNotNull(firstResponseEntry(mismatchedRes).get("error"));
    assertEquals(1, sessionService.getActiveSessions(bob).size());

    // 5. Alice revoking her other session with its opaque handle succeeds
    var okRes = new ActionResponse();
    controller.terminateSession(actionRequest(alice.getId(), aliceOtherHandle), okRes);
    assertNull(firstResponseEntry(okRes).get("error"));
    assertNotNull(firstResponseEntry(okRes).get("notify"));
    assertEquals(1, sessionService.getActiveSessions(alice).size());
    assertEquals(
        aliceCurrentSid, sessionService.getActiveSessions(alice).iterator().next().getId());

    // 6. Admin can revoke Bob's session using Bob's opaque handle
    User admin =
        JPA.callInTransaction(
            () -> {
              User existing = users.findByCode("admin");
              return existing != null ? existing : users.save(new User("admin", "Admin"));
            });
    Serializable adminSid = createSessionFor(admin);
    bindSubject(admin, adminSid);

    var adminRes = new ActionResponse();
    controller.terminateSession(actionRequest(bob.getId(), bobHandle), adminRes);
    assertNull(firstResponseEntry(adminRes).get("error"));
    assertNotNull(firstResponseEntry(adminRes).get("notify"));
    assertTrue(sessionService.getActiveSessions(bob).isEmpty());
  }
}
