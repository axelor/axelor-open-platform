/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.db.encryption;

import com.axelor.JpaTest;
import com.axelor.JpaTestModule;
import com.axelor.app.AppSettings;
import com.axelor.app.AvailableAppSettings;
import com.axelor.common.crypto.BytesEncryptorPbkdf2Sha256;
import com.axelor.common.crypto.Encryptor;
import com.axelor.common.crypto.OperationMode;
import com.axelor.common.crypto.StringEncryptorPbkdf2Sha256;
import com.axelor.test.GuiceModules;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.TestMethodOrder;

@GuiceModules(BaseEncryptionTest.AuditTestModule.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
abstract class BaseEncryptionTest extends JpaTest {

  protected static final String ENCRYPTION_ALGORITHM = "GCM";
  protected static final String ENCRYPTION_PASSWORD = "123456789";

  public static class AuditTestModule extends JpaTestModule {
    @Override
    protected void configure() {
      AppSettings.get()
          .getInternalProperties()
          .put(AvailableAppSettings.ENCRYPTION_ALGORITHM, ENCRYPTION_ALGORITHM);

      AppSettings.get()
          .getInternalProperties()
          .put(AvailableAppSettings.ENCRYPTION_PASSWORD, ENCRYPTION_PASSWORD);
      super.configure();
    }
  }

  @AfterAll
  public static void cleanup() {
    AppSettings.get().getInternalProperties().remove(AvailableAppSettings.ENCRYPTION_ALGORITHM);
    AppSettings.get().getInternalProperties().remove(AvailableAppSettings.ENCRYPTION_PASSWORD);
    AppSettings.get().getInternalProperties().remove(AvailableAppSettings.ENCRYPTION_OLD_ALGORITHM);
    AppSettings.get().getInternalProperties().remove(AvailableAppSettings.ENCRYPTION_OLD_PASSWORD);
  }

  // shared by all the tests, so that their key cache spares deriving a key per value
  private static final Encryptor<String, String> STRING_ENCRYPTOR =
      OperationMode.CBC.name().equalsIgnoreCase(ENCRYPTION_ALGORITHM)
          ? StringEncryptorPbkdf2Sha256.cbc(ENCRYPTION_PASSWORD)
          : StringEncryptorPbkdf2Sha256.gcm(ENCRYPTION_PASSWORD);

  private static final Encryptor<byte[], byte[]> BYTES_ENCRYPTOR =
      OperationMode.CBC.name().equalsIgnoreCase(ENCRYPTION_ALGORITHM)
          ? BytesEncryptorPbkdf2Sha256.cbc(ENCRYPTION_PASSWORD)
          : BytesEncryptorPbkdf2Sha256.gcm(ENCRYPTION_PASSWORD);

  protected Encryptor<String, String> getStringEncryptor() {
    return STRING_ENCRYPTOR;
  }

  protected Encryptor<byte[], byte[]> getBytesEncryptor() {
    return BYTES_ENCRYPTOR;
  }
}
