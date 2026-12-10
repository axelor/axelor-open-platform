/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.auth.pac4j;

import com.axelor.common.StringUtils;
import com.axelor.db.tenants.TenantResolver;
import java.io.Serializable;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.apache.shiro.session.Session;
import org.apache.shiro.session.mgt.eis.SessionIdGenerator;

/**
 * Generates Shiro session IDs that embed the current tenant identifier. Only installed when
 * multi-tenancy is enabled.
 *
 * <p>Format: {@code <uuid>.<base64url(tenantId)>}. The random UUID comes first and the tenant is
 * URL-safe Base64 encoded without padding, so the format is unambiguous and cookie-safe regardless
 * of the characters in the tenant identifier.
 */
public class TenantSessionIdGenerator implements SessionIdGenerator {

  private static final char SEPARATOR = '.';

  private final Supplier<String> tenantSupplier;

  public TenantSessionIdGenerator() {
    this(TenantResolver::currentTenantIdentifier);
  }

  public TenantSessionIdGenerator(Supplier<String> tenantSupplier) {
    this.tenantSupplier = tenantSupplier;
  }

  @Override
  public Serializable generateId(Session session) {
    final String uuid = UUID.randomUUID().toString();
    final String tenant = tenantSupplier.get();
    if (StringUtils.isBlank(tenant)) {
      return uuid;
    }
    final String encodedTenant =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(tenant.getBytes(StandardCharsets.UTF_8));
    return uuid + SEPARATOR + encodedTenant;
  }

  /**
   * Extracts the tenant identifier embedded in a session ID, if present and well-formed.
   *
   * <p>Returns empty for legacy session IDs (without separator), malformed Base64, or invalid UTF-8
   * sequences.
   */
  public static Optional<String> extractTenant(String sessionId) {
    if (StringUtils.isBlank(sessionId)) {
      return Optional.empty();
    }

    final int dot = sessionId.indexOf(SEPARATOR);
    if (dot <= 0 || dot == sessionId.length() - 1 || sessionId.indexOf(SEPARATOR, dot + 1) != -1) {
      return Optional.empty();
    }

    final String encoded = sessionId.substring(dot + 1);
    final byte[] bytes;
    try {
      bytes = Base64.getUrlDecoder().decode(encoded);
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }

    try {
      final String tenant =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
      return StringUtils.notBlank(tenant) ? Optional.of(tenant) : Optional.empty();
    } catch (CharacterCodingException e) {
      return Optional.empty();
    }
  }
}
