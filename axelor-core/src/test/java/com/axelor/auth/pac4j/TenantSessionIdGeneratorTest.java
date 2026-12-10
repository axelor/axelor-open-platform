/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.auth.pac4j;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TenantSessionIdGeneratorTest {

  @Test
  void shouldGeneratePlainUuidWhenTenantIsBlank() {
    var generator = new TenantSessionIdGenerator(() -> "   ");
    String id = generator.generateId(null).toString();

    UUID.fromString(id);
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant(id));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "default",
        "tena",
        "org.acme:prod/1",
        "tenant with spaces",
        "société-éà-日本語",
        "a=b&c;d"
      })
  void shouldEmbedAndExtractTenantSafely(String tenant) {
    var generator = new TenantSessionIdGenerator(() -> tenant);
    String id = generator.generateId(null).toString();

    assertTrue(id.matches("^[0-9a-f-]+\\.[A-Za-z0-9_-]+$"), "ID should be cookie-safe: " + id);
    assertEquals(Optional.of(tenant), TenantSessionIdGenerator.extractTenant(id));
  }

  @Test
  void shouldReturnEmptyForNullOrLegacyOrMalformedIds() {
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant(null));
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant(""));
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant("   "));
    assertEquals(
        Optional.empty(), TenantSessionIdGenerator.extractTenant(UUID.randomUUID().toString()));
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant(".dGVuYQ"));
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant("uuid."));
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant("uuid.a.b"));
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant("uuid.!!!invalid!!!"));

    // Invalid UTF-8 bytes encoded as valid Base64URL
    String badUtf8 =
        "uuid." + Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[] {(byte) 0xFF});
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant(badUtf8));

    // Whitespace-only tenant encoded as Base64URL
    String blankTenant =
        "uuid." + Base64.getUrlEncoder().withoutPadding().encodeToString("   ".getBytes());
    assertEquals(Optional.empty(), TenantSessionIdGenerator.extractTenant(blankTenant));
  }
}
