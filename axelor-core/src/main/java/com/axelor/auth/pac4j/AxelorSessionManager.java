/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.auth.pac4j;

import com.axelor.app.AvailableAppSettings;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Optional;
import org.apache.shiro.session.Session;
import org.apache.shiro.session.mgt.SessionContext;
import org.apache.shiro.session.mgt.SessionKey;
import org.apache.shiro.session.mgt.eis.SessionDAO;
import org.apache.shiro.web.servlet.Cookie;
import org.apache.shiro.web.servlet.Cookie.SameSiteOptions;
import org.apache.shiro.web.servlet.SimpleCookie;
import org.apache.shiro.web.session.mgt.DefaultWebSessionManager;
import org.apache.shiro.web.util.WebUtils;

/**
 * Session Manager
 *
 * <p>Uses SameSite attribute for secure requests.
 */
@Singleton
public class AxelorSessionManager extends DefaultWebSessionManager {

  private final Cookie httpSessionIdCookie;
  private final ThreadLocal<HttpServletRequest> currentRequest = new ThreadLocal<>();

  @Inject
  public AxelorSessionManager(
      SessionDAO sessionDAO,
      @Named(AvailableAppSettings.SESSION_TIMEOUT) long sessionTimeoutMinutes) {
    var sessionIdCookie = super.getSessionIdCookie();
    httpSessionIdCookie = new SimpleCookie(sessionIdCookie);
    httpSessionIdCookie.setSecure(false);
    sessionIdCookie.setSameSite(SameSiteOptions.NONE);

    setSessionDAO(sessionDAO);

    // Seconds to milliseconds
    long sessionTimeout = sessionTimeoutMinutes * 60_000L;
    setGlobalSessionTimeout(sessionTimeout);

    // Cache is configured with expiry policy, so no session validation scheduler is needed.
    setSessionValidationSchedulerEnabled(false);
  }

  @Override
  protected void onStart(Session session, SessionContext context) {
    currentRequest.set(WebUtils.getHttpRequest(context));
    try {
      super.onStart(session, context);
    } finally {
      currentRequest.remove();
    }
  }

  @Override
  protected void onStop(Session session, SessionKey key) {
    currentRequest.set(WebUtils.getHttpRequest(key));
    try {
      super.onStop(session, key);
    } finally {
      currentRequest.remove();
    }
  }

  @Override
  public Cookie getSessionIdCookie() {
    final var request = currentRequest.get();

    if (request == null) {
      return super.getSessionIdCookie();
    }

    var cookie = request.isSecure() ? super.getSessionIdCookie() : httpSessionIdCookie;

    if (request.getContextPath().isEmpty()) {
      cookie = new SimpleCookie(cookie);
      cookie.setPath("/");
    }

    return cookie;
  }

  /**
   * Extracts the tenant identifier carried by the session ID cookie of the given request, without
   * loading the session from the session store.
   *
   * @param request the HTTP request
   * @param response the HTTP response
   * @return the embedded tenant identifier, or empty if absent or not carrying a tenant
   */
  public Optional<String> getSessionTenant(
      HttpServletRequest request, HttpServletResponse response) {
    if (!isSessionIdCookieEnabled()) {
      return Optional.empty();
    }
    final String sessionId = super.getSessionIdCookie().readValue(request, response);
    return TenantSessionIdGenerator.extractTenant(sessionId);
  }
}
