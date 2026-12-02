/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.db.converters;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.axelor.app.AppSettings;
import com.axelor.app.AvailableAppSettings;
import com.axelor.common.crypto.Encryptor;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AbstractEncryptedConverterTest {

  private String previousPassword;
  private String previousAlgorithm;

  @BeforeEach
  void setUp() {
    var props = AppSettings.get().getInternalProperties();
    previousPassword = props.get(AvailableAppSettings.ENCRYPTION_PASSWORD);
    previousAlgorithm = props.get(AvailableAppSettings.ENCRYPTION_ALGORITHM);
    props.put(AvailableAppSettings.ENCRYPTION_PASSWORD, "test-secret");
    props.put(AvailableAppSettings.ENCRYPTION_ALGORITHM, "GCM");
  }

  @AfterEach
  void tearDown() {
    var props = AppSettings.get().getInternalProperties();
    if (previousPassword == null) {
      props.remove(AvailableAppSettings.ENCRYPTION_PASSWORD);
    } else {
      props.put(AvailableAppSettings.ENCRYPTION_PASSWORD, previousPassword);
    }
    if (previousAlgorithm == null) {
      props.remove(AvailableAppSettings.ENCRYPTION_ALGORITHM);
    } else {
      props.put(AvailableAppSettings.ENCRYPTION_ALGORITHM, previousAlgorithm);
    }
  }

  @Test
  void encryptorShouldBeCreatedOnceUnderConcurrency() throws Exception {
    AtomicInteger creations = new AtomicInteger();
    CyclicBarrier barrier = new CyclicBarrier(2);

    AbstractEncryptedConverter<String, String> converter =
        new AbstractEncryptedConverter<>() {
          @Override
          protected Encryptor<String, String> getEncryptor(String algorithm, String password) {
            creations.incrementAndGet();
            try {
              barrier.await(100, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
              // Expected when properly synchronized: the second thread waits outside getEncryptor.
            }
            return new Encryptor<>() {
              @Override
              public boolean isEncrypted(String message) {
                return false;
              }

              @Override
              public String encrypt(String message) {
                return message;
              }

              @Override
              public String decrypt(String encryptedMessage) {
                return encryptedMessage;
              }
            };
          }
        };

    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      CountDownLatch start = new CountDownLatch(1);
      Future<String> f1 =
          pool.submit(
              () -> {
                start.await();
                return converter.convertToDatabaseColumn("value");
              });
      Future<String> f2 =
          pool.submit(
              () -> {
                start.await();
                return converter.convertToDatabaseColumn("value");
              });
      start.countDown();
      f1.get();
      f2.get();
    }

    assertEquals(1, creations.get(), "Concurrent cold-start calls should initialize one encryptor");
  }

  @Test
  void realConverterShouldShareOneSaltOnColdStart() throws Exception {
    EncryptedStringConverter converter = new EncryptedStringConverter();
    int threads = 8;

    List<String> encrypted = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<String>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return converter.convertToDatabaseColumn("secret");
                }));
      }
      start.countDown();
      for (Future<String> future : futures) {
        encrypted.add(future.get());
      }
    }

    long distinctSalts = encrypted.stream().map(v -> ByteBuffer.wrap(saltOf(v))).distinct().count();
    assertEquals(1, distinctSalts, "All cold-start writes should share one converter salt");
  }

  private static byte[] saltOf(String base64Encrypted) {
    byte[] raw = Base64.getDecoder().decode(base64Encrypted);
    // prefix(7) + iterations(4) + salt_size(1) + iv_size(1)
    int saltSize = Byte.toUnsignedInt(raw[11]);
    return Arrays.copyOfRange(raw, 13, 13 + saltSize);
  }
}
