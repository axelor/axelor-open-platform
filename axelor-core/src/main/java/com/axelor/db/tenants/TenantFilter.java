/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.db.tenants;

import com.axelor.auth.pac4j.AuthPac4jInfo;
import com.axelor.auth.pac4j.AxelorSessionManager;
import com.axelor.common.StringUtils;
import com.axelor.inject.Beans;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.pac4j.core.context.HttpConstants;

@Singleton
public class TenantFilter implements Filter {

  private static final String TENANT_HEADER_NAME = "X-Tenant-ID";

  private static final String PATH_CALLBACK = "/callback";

  private boolean enabled;

  private final AxelorSessionManager sessionManager;

  private final TenantConfigProvider tenantConfigProvider;

  @Inject
  public TenantFilter(
      AxelorSessionManager sessionManager, TenantConfigProvider tenantConfigProvider) {
    this.sessionManager = sessionManager;
    this.tenantConfigProvider = tenantConfigProvider;
  }

  @Override
  public void init(FilterConfig filterConfig) throws ServletException {
    enabled = TenantModule.isEnabled();
  }

  @Override
  public void destroy() {}

  void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  @Override
  public final void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    if (enabled) {
      doFilterInternal(request, response, chain);
    } else {
      chain.doFilter(request, response);
    }
  }

  private void doFilterInternal(ServletRequest request, ServletResponse response, FilterChain chain)
      throws IOException, ServletException {

    final HttpServletRequest req = (HttpServletRequest) request;
    final HttpServletResponse res = (HttpServletResponse) response;

    TenantResolver.CURRENT_HOST.set(req.getHeader("Host"));

    try {
      TenantResolver.CURRENT_TENANT.set(currentTenant(req, res));
      chain.doFilter(request, response);
    } catch (BadTenantException e) {

      // Only HTTP requests are intercepted in front-end.
      if (AuthPac4jInfo.isWebSocket(req)) {
        res.sendError(HttpServletResponse.SC_FORBIDDEN);
      } else if (AuthPac4jInfo.isXHR(req)) {
        // Ajax request
        res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        res.setContentType(HttpConstants.APPLICATION_JSON);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        final ObjectMapper mapper = Beans.get(ObjectMapper.class);
        res.getWriter()
            .write(mapper.writeValueAsString(Map.of("status", 1, "error", e.getMessage())));
      } else {
        // Full page load
        res.sendRedirect(req.getContextPath() + "/");
      }
    } finally {
      TenantResolver.CURRENT_HOST.remove();
      TenantResolver.CURRENT_TENANT.remove();
    }
  }

  /**
   * Resolves the host-bound tenant for the current request, if any.
   *
   * @return the host tenant identifier, or {@code null} if the host is not bound to a single tenant
   */
  protected String resolveHostTenant() {
    return TenantResolver.getTenantInfo(false).getHostTenant();
  }

  String currentTenant(HttpServletRequest req, HttpServletResponse res) {
    final String path = req.getServletPath();
    final boolean isLogin =
        PATH_CALLBACK.equals(path) || (path != null && path.startsWith(PATH_CALLBACK + "/"));
    final Optional<String> headerTenant =
        Optional.ofNullable(req.getHeader(TENANT_HEADER_NAME)).filter(StringUtils::notBlank);

    // 1. Host: when a host maps to a single tenant, server configuration wins and a header naming
    // another tenant is rejected.
    final String hostTenant = resolveHostTenant();
    if (hostTenant != null) {
      if (headerTenant.isPresent() && !hostTenant.equals(headerTenant.get())) {
        throw new BadTenantException();
      }
      // Defensive checks for custom TenantConfigProvider implementations.
      final TenantConfig config = tenantConfigProvider.find(hostTenant);
      if (config == null || Boolean.FALSE.equals(config.getActive())) {
        throw new TenantNotFoundException(hostTenant);
      }
      if (!isReachableFromHost(config)) {
        throw new BadTenantException();
      }
      return hostTenant;
    }

    // 2. X-Tenant-ID header: allowed for active tenants without hosts or matching the current host
    // (e.g. multiple tenants sharing one host via a custom TenantConfigProvider).
    if (headerTenant.isPresent()) {
      final String tenant = headerTenant.get();
      final TenantConfig config = tenantConfigProvider.find(tenant);
      if (config == null || Boolean.FALSE.equals(config.getActive())) {
        throw new TenantNotFoundException(tenant);
      }
      if (!isReachableFromHost(config)) {
        throw new BadTenantException();
      }
      return tenant;
    }

    // 3. Session ID tenant hint: ignored on /callback, and ignored (never rejected) if missing,
    // inactive, or not reachable from the current host, so a stale cookie cannot trap non-XHR
    // requests in a redirect loop.
    if (!isLogin) {
      final Optional<String> sessionTenant = sessionManager.getSessionTenant(req, res);
      if (sessionTenant.isPresent()) {
        final String tenant = sessionTenant.get();
        final TenantConfig config = tenantConfigProvider.find(tenant);
        if (config != null
            && !Boolean.FALSE.equals(config.getActive())
            && isReachableFromHost(config)) {
          return tenant;
        }
      }
    }

    // 4. Fallback to default, except for login or Authorization-header requests which require a
    // resolved tenant.
    if (isLogin || req.getHeader(HttpConstants.AUTHORIZATION_HEADER) != null) {
      throw new BadTenantException();
    }

    return null;
  }

  private static boolean isReachableFromHost(TenantConfig config) {
    final String hosts = config.getTenantHosts();
    if (StringUtils.isBlank(hosts)) {
      return true;
    }
    final String host = TenantResolver.CURRENT_HOST.get();
    return host != null && List.of(hosts.split("\\s*,\\s*")).contains(host);
  }
}
