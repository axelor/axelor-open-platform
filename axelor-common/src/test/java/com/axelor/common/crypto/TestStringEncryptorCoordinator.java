/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.common.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

public class TestStringEncryptorCoordinator {

  private static final String SECRET_KEY = "MySuperSecretKey";

  abstract static class Base {

    abstract StringEncryptorCoordinator coordinator();

    abstract StringEncryptorPbkdf2Sha256 v1Encryptor();

    @SuppressWarnings("deprecation")
    abstract StringEncryptor legacyEncryptor();

    @Test
    void testEncryptsWithV1() {
      final String encrypted = coordinator().encrypt("Hello World!!!");

      assertTrue(new StringEncryptorPbkdf2Sha256(SECRET_KEY).isEncrypted(encrypted));
    }

    @Test
    @SuppressWarnings("deprecation")
    void testDecryptsLegacy() {
      final String value = "Hello World!!!";
      final String legacyEncrypted = legacyEncryptor().encrypt(value);

      final StringEncryptorCoordinator coordinator = coordinator();

      assertTrue(coordinator.isEncrypted(legacyEncrypted));
      assertEquals(value, coordinator.decrypt(legacyEncrypted));
    }

    @Test
    void testDecryptsV1() {
      final String value = "Hello World!!!";
      final String v1Encrypted = v1Encryptor().encrypt(value);

      final StringEncryptorCoordinator coordinator = coordinator();

      assertTrue(coordinator.isEncrypted(v1Encrypted));
      assertEquals(value, coordinator.decrypt(v1Encrypted));
    }

    @Test
    void testIsEncryptedBothFormats() {
      final StringEncryptorCoordinator coordinator = coordinator();
      final String value = "Hello World!!!";

      assertTrue(coordinator.isEncrypted(legacyEncryptor().encrypt(value)));
      assertTrue(coordinator.isEncrypted(v1Encryptor().encrypt(value)));
      assertFalse(coordinator.isEncrypted(value));
      assertFalse(coordinator.isEncrypted((String) null));
    }

    @Test
    @SuppressWarnings("deprecation")
    void testPrefixIsolation() {
      final String value = "Hello World!!!";
      final String legacyEncrypted = legacyEncryptor().encrypt(value);
      final String v1Encrypted = v1Encryptor().encrypt(value);

      // each encryptor must only recognise its own format
      assertFalse(new StringEncryptorPbkdf2Sha256(SECRET_KEY).isEncrypted(legacyEncrypted));
      assertFalse(new StringEncryptor(new BytesEncryptor(SECRET_KEY)).isEncrypted(v1Encrypted));
    }

    @Test
    @SuppressWarnings("deprecation")
    void testEncryptsAlreadyEncryptedValuesAgain() {
      final StringEncryptorCoordinator coordinator = coordinator();
      final String value = "Hello World!!!";

      for (String encrypted :
          new String[] {
            legacyEncryptor().encrypt(value),
            v1Encryptor().encrypt(value),
            StringEncryptorPbkdf2Sha512.gcm(SECRET_KEY).encrypt(value)
          }) {
        final String encryptedAgain = coordinator.encrypt(encrypted);

        assertNotEquals(encrypted, encryptedAgain);
        assertTrue(v1Encryptor().isEncrypted(encryptedAgain));
        assertEquals(encrypted, coordinator.decrypt(encryptedAgain));
      }
    }

    @Test
    void testEncryptsForgedIterationCountAgain() {
      final StringEncryptorCoordinator coordinator = coordinator();
      final byte[] raw = Base64.getDecoder().decode(v1Encryptor().encrypt("Hello World!!!"));
      ByteBuffer.wrap(raw).putInt(BytesEncryptorPbkdf2Sha256.PREFIX_BYTES.length, 60_000_000);
      final String forged = Base64.getEncoder().encodeToString(raw);

      // encrypted like any other value, so its header is never read: it reads back as given
      // without the 60,000,000 iterations
      assertEquals(forged, coordinator.decrypt(coordinator.encrypt(forged)));
    }
  }

  private static byte[] saltOf(String encrypted) {
    return TestBytesEncryptorPbkdf2.saltOf(Base64.getDecoder().decode(encrypted));
  }

  @Test
  void testSaltPolicy() {
    final String value = "Hello World!!!";

    // by default, each value draws its own salt
    final StringEncryptorCoordinator perValue = StringEncryptorCoordinator.gcm(SECRET_KEY);
    assertFalse(Arrays.equals(saltOf(perValue.encrypt(value)), saltOf(perValue.encrypt(value))));

    // with a shared salt, the values of the coordinator share it
    final StringEncryptorCoordinator shared =
        new StringEncryptorCoordinator(OperationMode.GCM, SECRET_KEY, SaltPolicy.SHARED);
    final String first = shared.encrypt(value);
    final String second = shared.encrypt(value);
    assertArrayEquals(saltOf(first), saltOf(second));
    assertEquals(value, shared.decrypt(first));
    assertEquals(value, shared.decrypt(second));
  }

  @Nested
  @SuppressWarnings("deprecation")
  class GCM extends Base {
    @Override
    StringEncryptorCoordinator coordinator() {
      return StringEncryptorCoordinator.gcm(SECRET_KEY);
    }

    @Override
    StringEncryptorPbkdf2Sha256 v1Encryptor() {
      return StringEncryptorPbkdf2Sha256.gcm(SECRET_KEY);
    }

    @Override
    StringEncryptor legacyEncryptor() {
      return StringEncryptor.gcm(SECRET_KEY);
    }
  }

  @Nested
  @SuppressWarnings("deprecation")
  class CBC extends Base {
    @Override
    StringEncryptorCoordinator coordinator() {
      return StringEncryptorCoordinator.cbc(SECRET_KEY);
    }

    @Override
    StringEncryptorPbkdf2Sha256 v1Encryptor() {
      return StringEncryptorPbkdf2Sha256.cbc(SECRET_KEY);
    }

    @Override
    StringEncryptor legacyEncryptor() {
      return StringEncryptor.cbc(SECRET_KEY);
    }
  }
}
