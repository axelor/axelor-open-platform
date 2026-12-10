/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.db.tenants;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.axelor.auth.pac4j.AxelorSessionManager;
import com.axelor.auth.pac4j.TenantSessionIdGenerator;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.shiro.session.mgt.eis.MemorySessionDAO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TenantFilterTest {

  private final Map<String, TenantConfig> configs = new HashMap<>();
  private final MemorySessionDAO sessionDAO = new MemorySessionDAO();
  private final AxelorSessionManager sessionManager = new AxelorSessionManager(sessionDAO, 60);

  @AfterEach
  void clearThreadLocals() {
    TenantResolver.CURRENT_HOST.remove();
    TenantResolver.CURRENT_TENANT.remove();
  }

  private TenantFilter newFilter(String hostTenant) {
    TenantConfigProvider provider =
        new TenantConfigProvider() {
          @Override
          public TenantConfig find(String tenantId) {
            return configs.get(tenantId);
          }

          @Override
          public List<TenantConfig> findAll(String host) {
            return List.copyOf(configs.values());
          }

          @Override
          public List<TenantConfig> findAll() {
            return List.copyOf(configs.values());
          }
        };

    TenantFilter filter =
        new TenantFilter(sessionManager, provider) {
          @Override
          protected String resolveHostTenant() {
            return hostTenant;
          }
        };
    filter.setEnabled(true);
    return filter;
  }

  private static TenantConfig tenantConfig(String id, boolean active, String hosts) {
    return new TenantConfig() {
      @Override
      public Boolean getActive() {
        return active;
      }

      @Override
      public Boolean getVisible() {
        return true;
      }

      @Override
      public String getTenantId() {
        return id;
      }

      @Override
      public String getTenantName() {
        return id;
      }

      @Override
      public String getTenantHosts() {
        return hosts;
      }

      @Override
      public String getTenantRoles() {
        return null;
      }

      @Override
      public String getJndiDataSource() {
        return null;
      }

      @Override
      public String getJdbcDriver() {
        return null;
      }

      @Override
      public String getJdbcUrl() {
        return null;
      }

      @Override
      public String getJdbcUser() {
        return null;
      }

      @Override
      public String getJdbcPassword() {
        return null;
      }
    };
  }

  private static String sessionIdFor(String tenant) {
    return new TenantSessionIdGenerator(() -> tenant).generateId(null).toString();
  }

  private static HttpServletRequest mockRequest(
      String servletPath, String host, Map<String, String> headers, Cookie... cookies) {
    return mockRequest("", servletPath, host, headers, cookies);
  }

  private static HttpServletRequest mockRequest(
      String contextPath,
      String servletPath,
      String host,
      Map<String, String> headers,
      Cookie... cookies) {
    Map<String, String> allHeaders = new HashMap<>(headers);
    if (host != null) {
      allHeaders.put("Host", host);
    }
    return (HttpServletRequest)
        Proxy.newProxyInstance(
            TenantFilterTest.class.getClassLoader(),
            new Class<?>[] {HttpServletRequest.class},
            (proxy, method, args) ->
                switch (method.getName()) {
                  case "getServletPath" -> servletPath;
                  case "getHeader" -> {
                    String name = (String) args[0];
                    yield allHeaders.entrySet().stream()
                        .filter(e -> e.getKey().equalsIgnoreCase(name))
                        .map(Map.Entry::getValue)
                        .findFirst()
                        .orElse(null);
                  }
                  case "getCookies" -> cookies.length == 0 ? null : cookies;
                  case "getContextPath" -> contextPath;
                  case "isSecure" -> false;
                  default -> null;
                });
  }

  private record ResponseCapture(
      HttpServletResponse response,
      AtomicReference<Integer> status,
      AtomicReference<String> redirect,
      List<Cookie> cookies,
      StringWriter body) {}

  private static ResponseCapture mockResponse() {
    AtomicReference<Integer> status = new AtomicReference<>(200);
    AtomicReference<String> redirect = new AtomicReference<>();
    List<Cookie> cookies = new ArrayList<>();
    StringWriter body = new StringWriter();
    PrintWriter writer = new PrintWriter(body);

    HttpServletResponse response =
        (HttpServletResponse)
            Proxy.newProxyInstance(
                TenantFilterTest.class.getClassLoader(),
                new Class<?>[] {HttpServletResponse.class},
                (proxy, method, args) ->
                    switch (method.getName()) {
                      case "setStatus" -> {
                        status.set((Integer) args[0]);
                        yield null;
                      }
                      case "sendError" -> {
                        status.set((Integer) args[0]);
                        yield null;
                      }
                      case "sendRedirect" -> {
                        redirect.set((String) args[0]);
                        yield null;
                      }
                      case "addCookie" -> {
                        cookies.add((Cookie) args[0]);
                        yield null;
                      }
                      case "getWriter" -> writer;
                      default -> null;
                    });
    return new ResponseCapture(response, status, redirect, cookies, body);
  }

  @Test
  void hostTenantWinsAndAllowsSameTenantHeader() {
    configs.put("tena", tenantConfig("tena", true, "tena.example.com"));
    configs.put("tenb", tenantConfig("tenb", true, null));

    TenantFilter filter = newFilter("tena");
    TenantResolver.CURRENT_HOST.set("tena.example.com");

    var reqNoHeader = mockRequest("/ws/rest/User", "tena.example.com", Map.of());
    assertEquals("tena", filter.currentTenant(reqNoHeader, mockResponse().response()));

    var reqSameHeader =
        mockRequest("/ws/rest/User", "tena.example.com", Map.of("X-Tenant-ID", "tena"));
    assertEquals("tena", filter.currentTenant(reqSameHeader, mockResponse().response()));

    // Session cookie from another tenant is ignored on host-bound tenant (no error)
    var reqOtherCookie =
        mockRequest(
            "/ws/rest/User",
            "tena.example.com",
            Map.of(),
            new Cookie("JSESSIONID", sessionIdFor("tenb")));
    assertEquals("tena", filter.currentTenant(reqOtherCookie, mockResponse().response()));
  }

  @Test
  void hostTenantRejectsHeaderNamingAnotherTenant() {
    configs.put("tena", tenantConfig("tena", true, "tena.example.com"));
    configs.put("default", tenantConfig("default", true, null));

    TenantFilter filter = newFilter("tena");
    TenantResolver.CURRENT_HOST.set("tena.example.com");

    var req = mockRequest("/ws/rest/User", "tena.example.com", Map.of("X-Tenant-ID", "default"));
    assertThrows(
        BadTenantException.class, () -> filter.currentTenant(req, mockResponse().response()));
  }

  @Test
  void headerResolvesHostsLessTenantAndRejectsHostBoundOrMissingOrInactive() {
    configs.put("tena", tenantConfig("tena", true, "tena.example.com"));
    configs.put("tenb", tenantConfig("tenb", true, null));
    configs.put("inactive", tenantConfig("inactive", false, null));

    TenantFilter filter = newFilter(null);
    TenantResolver.CURRENT_HOST.set("selector.example.com");

    var reqValid = mockRequest("/callback", "selector.example.com", Map.of("X-Tenant-ID", "tenb"));
    assertEquals("tenb", filter.currentTenant(reqValid, mockResponse().response()));

    var reqHostBound =
        mockRequest("/callback", "selector.example.com", Map.of("X-Tenant-ID", "tena"));
    assertThrows(
        BadTenantException.class,
        () -> filter.currentTenant(reqHostBound, mockResponse().response()));

    var reqInactive =
        mockRequest("/callback", "selector.example.com", Map.of("X-Tenant-ID", "inactive"));
    assertThrows(
        TenantNotFoundException.class,
        () -> filter.currentTenant(reqInactive, mockResponse().response()));

    var reqMissing =
        mockRequest("/callback", "selector.example.com", Map.of("X-Tenant-ID", "unknown"));
    assertThrows(
        TenantNotFoundException.class,
        () -> filter.currentTenant(reqMissing, mockResponse().response()));
  }

  @Test
  void sessionIdHintResolvesSelectorTenantAndIsIgnoredOnCallback() {
    configs.put("tenb", tenantConfig("tenb", true, null));

    TenantFilter filter = newFilter(null);
    TenantResolver.CURRENT_HOST.set("selector.example.com");

    var req =
        mockRequest(
            "/ws/rest/User",
            "selector.example.com",
            Map.of(),
            new Cookie("JSESSIONID", sessionIdFor("tenb")));
    assertEquals("tenb", filter.currentTenant(req, mockResponse().response()));

    // Ignored at /callback and /callback/**, so the request fails for missing tenant
    var callbackReq =
        mockRequest(
            "/callback",
            "selector.example.com",
            Map.of(),
            new Cookie("JSESSIONID", sessionIdFor("tenb")));
    assertThrows(
        BadTenantException.class,
        () -> filter.currentTenant(callbackReq, mockResponse().response()));

    var subCallbackReq =
        mockRequest(
            "/callback/AxelorFormClient",
            "selector.example.com",
            Map.of(),
            new Cookie("JSESSIONID", sessionIdFor("tenb")));
    assertThrows(
        BadTenantException.class,
        () -> filter.currentTenant(subCallbackReq, mockResponse().response()));

    // Non-callback paths sharing the prefix still resolve the session hint
    var prefixReq =
        mockRequest(
            "/callbackfoo",
            "selector.example.com",
            Map.of(),
            new Cookie("JSESSIONID", sessionIdFor("tenb")));
    assertEquals("tenb", filter.currentTenant(prefixReq, mockResponse().response()));
  }

  @Test
  void staleOrHostBoundOrLegacySessionIdHintFallsBackToDefaultWithoutRedirectLoop() {
    configs.put("tena", tenantConfig("tena", true, "tena.example.com"));
    configs.put("inactive", tenantConfig("inactive", false, null));

    TenantFilter filter = newFilter(null);
    TenantResolver.CURRENT_HOST.set("selector.example.com");

    // Deleted tenant in cookie falls back to default (null) without throwing BadTenantException
    var deletedReq =
        mockRequest(
            "/",
            "selector.example.com",
            Map.of(),
            new Cookie("JSESSIONID", sessionIdFor("deleted")));
    assertNull(filter.currentTenant(deletedReq, mockResponse().response()));

    // Inactive tenant in cookie falls back to default
    var inactiveReq =
        mockRequest(
            "/",
            "selector.example.com",
            Map.of(),
            new Cookie("JSESSIONID", sessionIdFor("inactive")));
    assertNull(filter.currentTenant(inactiveReq, mockResponse().response()));

    // Host-bound tenant in cookie on another host falls back to default
    var hostBoundReq =
        mockRequest(
            "/", "selector.example.com", Map.of(), new Cookie("JSESSIONID", sessionIdFor("tena")));
    assertNull(filter.currentTenant(hostBoundReq, mockResponse().response()));

    // Legacy pre-upgrade UUID cookie falls back to default
    var legacyReq =
        mockRequest(
            "/",
            "selector.example.com",
            Map.of(),
            new Cookie("JSESSIONID", UUID.randomUUID().toString()));
    assertNull(filter.currentTenant(legacyReq, mockResponse().response()));
  }

  @Test
  void fallbackRejectsLoginAndAuthorizationHeaderWithoutResolvedTenant() {
    TenantFilter filter = newFilter(null);
    TenantResolver.CURRENT_HOST.set("selector.example.com");

    var plainReq = mockRequest("/", "selector.example.com", Map.of());
    assertNull(filter.currentTenant(plainReq, mockResponse().response()));

    var loginReq = mockRequest("/callback", "selector.example.com", Map.of());
    assertThrows(
        BadTenantException.class, () -> filter.currentTenant(loginReq, mockResponse().response()));

    var authReq =
        mockRequest(
            "/ws/rest/User",
            "selector.example.com",
            Map.of("Authorization", "Basic YWRtaW46YWRtaW4="),
            new Cookie("JSESSIONID", sessionIdFor("deleted")));
    assertThrows(
        BadTenantException.class, () -> filter.currentTenant(authReq, mockResponse().response()));
  }

  @Test
  void doFilterDoesNotStopSessionOnBadTenantAndSetsNoLastTenantCookie() throws Exception {
    configs.put("tena", tenantConfig("tena", true, "tena.example.com"));
    configs.put("tenb", tenantConfig("tenb", true, null));

    // Create an active session in the DAO to confirm BadTenantException never stops it
    var session = new org.apache.shiro.session.mgt.SimpleSession();
    var createdId = sessionDAO.create(session);

    TenantFilter filter = newFilter("tena");
    var chainCalled = new AtomicBoolean(false);
    FilterChain chain = (r, s) -> chainCalled.set(true);

    // Bad header on a non-XHR request redirects and leaves the session alone
    var badReq =
        mockRequest(
            "/",
            "tena.example.com",
            Map.of("X-Tenant-ID", "tenb"),
            new Cookie("JSESSIONID", createdId.toString()));
    var badRes = mockResponse();
    filter.doFilter(badReq, badRes.response(), chain);

    assertFalse(chainCalled.get());
    assertEquals("/", badRes.redirect().get());
    assertTrue(badRes.cookies().isEmpty());
    assertEquals(1, sessionDAO.getActiveSessions().size());

    // WebSocket bad tenant returns 403
    var wsReq =
        mockRequest(
            "/ws/socket",
            "tena.example.com",
            Map.of("X-Tenant-ID", "tenb", "Upgrade", "websocket"));
    var wsRes = mockResponse();
    filter.doFilter(wsReq, wsRes.response(), chain);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, wsRes.status().get());

    // Valid /callback proceeds without setting LAST-TENANT-ID
    var loginReq = mockRequest("/callback", "tena.example.com", Map.of());
    var loginRes = mockResponse();
    filter.doFilter(loginReq, loginRes.response(), chain);
    assertTrue(chainCalled.get());
    assertTrue(loginRes.cookies().isEmpty());
  }

  @Test
  void sharedHostAllowsMatchingHeaderAndSessionHintAndRejectsUnrelatedHost() {
    // Two tenants sharing the same host (e.g. via axelor-tenant-provider):
    // getTenantInfo(false).getHostTenant() returns null, so step 1 is skipped.
    configs.put("tena", tenantConfig("tena", true, "shared.example.com"));
    configs.put("tenb", tenantConfig("tenb", true, "shared.example.com"));

    TenantFilter filter = newFilter(null);
    TenantResolver.CURRENT_HOST.set("shared.example.com");

    // Login header for tena on its declared shared host succeeds
    var loginReq = mockRequest("/callback", "shared.example.com", Map.of("X-Tenant-ID", "tena"));
    assertEquals("tena", filter.currentTenant(loginReq, mockResponse().response()));

    // Session ID hint for tena on its declared shared host resolves to tena
    var sessionReq =
        mockRequest(
            "/ws/rest/User",
            "shared.example.com",
            Map.of(),
            new Cookie("JSESSIONID", sessionIdFor("tena")));
    assertEquals("tena", filter.currentTenant(sessionReq, mockResponse().response()));

    // Header for tena on an unrelated host is rejected
    TenantResolver.CURRENT_HOST.set("other.example.com");
    var wrongHostHeaderReq =
        mockRequest("/callback", "other.example.com", Map.of("X-Tenant-ID", "tena"));
    assertThrows(
        BadTenantException.class,
        () -> filter.currentTenant(wrongHostHeaderReq, mockResponse().response()));

    // Session ID hint for tena on an unrelated host is ignored (falls back to default)
    var wrongHostCookieReq =
        mockRequest(
            "/", "other.example.com", Map.of(), new Cookie("JSESSIONID", sessionIdFor("tena")));
    assertNull(filter.currentTenant(wrongHostCookieReq, mockResponse().response()));
  }

  @Test
  void missingHostHeaderDoesNotThrowNpeForHostBoundTenant() {
    configs.put("tena", tenantConfig("tena", true, "tena.example.com"));

    TenantFilter filter = newFilter(null);
    TenantResolver.CURRENT_HOST.set(null);

    // Header naming a host-bound tenant without Host throws BadTenantException (not NPE)
    var headerReq = mockRequest("/callback", null, Map.of("X-Tenant-ID", "tena"));
    assertThrows(
        BadTenantException.class, () -> filter.currentTenant(headerReq, mockResponse().response()));

    // Session cookie naming a host-bound tenant without Host is ignored and falls back to default
    var cookieReq =
        mockRequest("/", null, Map.of(), new Cookie("JSESSIONID", sessionIdFor("tena")));
    assertNull(filter.currentTenant(cookieReq, mockResponse().response()));
  }

  @Test
  void callbackSubPathOnUnboundHostRedirectsToContextRootWithoutLoop() throws Exception {
    TenantFilter filter = newFilter(null);
    var chainCalled = new AtomicBoolean(false);
    FilterChain chain = (r, s) -> chainCalled.set(true);

    // Root context: /callback/<client> redirects to "/" instead of "." (which would resolve to
    // "/callback/" and loop)
    var rootCallbackReq =
        mockRequest("", "/callback/AzureAd2Client", "selector.example.com", Map.of());
    var rootCallbackRes = mockResponse();
    filter.doFilter(rootCallbackReq, rootCallbackRes.response(), chain);
    assertFalse(chainCalled.get());
    assertEquals("/", rootCallbackRes.redirect().get());

    // Following the redirect to "/" succeeds without looping
    var rootReq = mockRequest("", "/", "selector.example.com", Map.of());
    var rootRes = mockResponse();
    filter.doFilter(rootReq, rootRes.response(), chain);
    assertTrue(chainCalled.get());
    assertNull(rootRes.redirect().get());

    // Non-root context path: /app/callback/<client> redirects to "/app/"
    chainCalled.set(false);
    var appCallbackReq =
        mockRequest("/app", "/callback/AzureAd2Client", "selector.example.com", Map.of());
    var appCallbackRes = mockResponse();
    filter.doFilter(appCallbackReq, appCallbackRes.response(), chain);
    assertFalse(chainCalled.get());
    assertEquals("/app/", appCallbackRes.redirect().get());
  }
}
