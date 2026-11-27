/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.web.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.axelor.auth.MFAService;
import com.axelor.auth.db.MFAMethod;
import com.axelor.auth.identity.IdentityInfo;
import com.axelor.auth.identity.IdentityVerificationService;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IdentityResourceTest {

  private IdentityInfo identityInfo;
  private boolean emailProcessed;
  private List<MFAMethod> processedMethods;
  private String processedUsername;
  private IdentityResource resource;

  @BeforeEach
  void setUp() {
    emailProcessed = false;
    processedMethods = null;
    processedUsername = null;

    IdentityVerificationService verificationService =
        new IdentityVerificationService(null, null, null) {
          @Override
          public IdentityInfo getIdentityInfo() {
            return identityInfo;
          }
        };

    MFAService mfaService =
        new MFAService(null, null) {
          @Override
          public void processEmailMethod(
              Map<String, Object> data, List<MFAMethod> mfaMethods, String username) {
            emailProcessed = true;
            processedMethods = mfaMethods;
            processedUsername = username;
            data.put("emailRetryAfter", "2026-11-27T16:40:00Z");
          }
        };

    resource =
        new IdentityResource(verificationService, mfaService) {
          @Override
          String getCurrentUserCode() {
            return "demo";
          }
        };
  }

  @Test
  void shouldSkipEmailProcessingWhenMfaNotRequired() {
    identityInfo = new IdentityInfo(true, false, List.of(MFAMethod.EMAIL));

    var response = resource.getIdentityInfo();

    assertEquals(Response.Status.OK.getStatusCode(), response.getStatus());
    assertFalse(emailProcessed);

    var entity = (Map<?, ?>) response.getEntity();
    assertEquals(true, entity.get("requiresPassword"));
    assertEquals(false, entity.get("requiresMfa"));
    assertEquals(List.of(MFAMethod.EMAIL), entity.get("mfaMethods"));
    assertFalse(entity.containsKey("emailRetryAfter"));
  }

  @Test
  void shouldProcessEmailWhenMfaRequired() {
    identityInfo = new IdentityInfo(false, true, List.of(MFAMethod.EMAIL));

    var response = resource.getIdentityInfo();

    assertEquals(Response.Status.OK.getStatusCode(), response.getStatus());
    assertTrue(emailProcessed);
    assertEquals(List.of(MFAMethod.EMAIL), processedMethods);
    assertEquals("demo", processedUsername);

    var entity = (Map<?, ?>) response.getEntity();
    assertEquals(false, entity.get("requiresPassword"));
    assertEquals(true, entity.get("requiresMfa"));
    assertEquals(List.of(MFAMethod.EMAIL), entity.get("mfaMethods"));
    assertEquals("2026-11-27T16:40:00Z", entity.get("emailRetryAfter"));
  }
}
