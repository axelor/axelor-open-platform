/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.common.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

public class TestBytesEncryptorPbkdf2 {

  private static final String SECRET_KEY = "MySuperSecretKey";

  private static final byte[] VALUE = "Hello World!!!".getBytes(StandardCharsets.UTF_8);

  abstract static class Base {

    abstract AbstractBytesEncryptorPbkdf2 encryptor();

    abstract byte[] prefixBytes();

    private byte[] generateRandomBytes(int size) {
      byte[] value = new byte[size];
      new SecureRandom().nextBytes(value);
      return value;
    }

    @Test
    void testRoundtrip() {
      final AbstractBytesEncryptorPbkdf2 encryptor = encryptor();
      final byte[] value = generateRandomBytes(18);

      final byte[] encrypted = encryptor.encrypt(value);
      final byte[] decrypted = encryptor.decrypt(encrypted);

      assertNotNull(encrypted);
      assertFalse(Arrays.equals(encrypted, value));
      assertArrayEquals(value, decrypted);

      // must carry the expected prefix
      final byte[] prefix = new byte[prefixBytes().length];
      System.arraycopy(encrypted, 0, prefix, 0, prefix.length);
      assertArrayEquals(prefixBytes(), prefix);
    }

    @Test
    void testFreshSaltPerCall() {
      // Same plaintext encrypted twice must produce different ciphertext (per-call salt)
      final AbstractBytesEncryptorPbkdf2 encryptor = encryptor();
      final byte[] value = generateRandomBytes(18);

      final byte[] first = encryptor.encrypt(value);
      final byte[] second = encryptor.encrypt(value);

      assertFalse(Arrays.equals(first, second));
    }

    @Test
    void testIsEncrypted() {
      final AbstractBytesEncryptorPbkdf2 encryptor = encryptor();
      final byte[] value = generateRandomBytes(18);
      final byte[] encrypted = encryptor.encrypt(value);

      assertTrue(encryptor.isEncrypted(encrypted));
      assertFalse(encryptor.isEncrypted(value));
      assertFalse(encryptor.isEncrypted(null));
    }

    @Test
    void testNullPassthrough() {
      final AbstractBytesEncryptorPbkdf2 encryptor = encryptor();

      assertNull(encryptor.encrypt(null));
      assertNull(encryptor.decrypt(null));
    }

    @Test
    void testAlreadyEncryptedEncryptedAgain() {
      final AbstractBytesEncryptorPbkdf2 encryptor = encryptor();
      final byte[] encrypted = encryptor.encrypt(generateRandomBytes(18));

      // a value that looks encrypted is encrypted like any other value
      final byte[] encryptedTwice = encryptor.encrypt(encrypted);
      assertFalse(Arrays.equals(encrypted, encryptedTwice));
      assertArrayEquals(encrypted, encryptor.decrypt(encryptedTwice));
    }

    @Test
    void testForgedIterationCountEncryptedAgain() {
      final AbstractBytesEncryptorPbkdf2 encryptor = encryptor();
      final byte[] forged = encryptor.encrypt(generateRandomBytes(18));
      ByteBuffer.wrap(forged).putInt(prefixBytes().length, 60_000_000);

      // encrypted like any other value, so its header is never read: it reads back as given
      // without the 60,000,000 iterations
      assertArrayEquals(forged, encryptor.decrypt(encryptor.encrypt(forged)));
    }
  }

  /** A GCM SHA-256 encryptor that counts its key derivations. */
  static class CountingEncryptor extends BytesEncryptorPbkdf2Sha256 {

    final AtomicInteger derivations = new AtomicInteger();

    CountingEncryptor() {
      this(DEFAULT_ITERATIONS, SaltPolicy.PER_VALUE);
    }

    CountingEncryptor(SaltPolicy saltPolicy) {
      this(DEFAULT_ITERATIONS, saltPolicy);
    }

    CountingEncryptor(int iterations, SaltPolicy saltPolicy) {
      super(OperationMode.GCM, SECRET_KEY, iterations, saltPolicy);
    }

    @Override
    SecretKey newSecretKey(byte[] salt, int iterationCount) {
      derivations.incrementAndGet();
      return super.newSecretKey(salt, iterationCount);
    }
  }

  /** Returns the salt stored in the header of an {@code $AESv1$} or {@code $AESv2$} value. */
  static byte[] saltOf(byte[] encrypted) {
    // prefix(7) + iterations(4) + salt_size(1) + iv_size(1)
    final int saltSize = Byte.toUnsignedInt(encrypted[11]);
    return Arrays.copyOfRange(encrypted, 13, 13 + saltSize);
  }

  @Test
  void testKeyDerivedOnceWhenReadAgain() {
    final byte[] encrypted = BytesEncryptorPbkdf2Sha256.gcm(SECRET_KEY).encrypt(VALUE);

    // another instance never saw the value: the first read derives its key, the next reuse it
    final CountingEncryptor reader = new CountingEncryptor();
    for (int i = 0; i < 3; i++) {
      assertArrayEquals(VALUE, reader.decrypt(encrypted));
    }

    assertEquals(1, reader.derivations.get());
  }

  @Test
  void testKeyNotDerivedAgainWhenReadAfterWrite() {
    final CountingEncryptor encryptor = new CountingEncryptor();

    assertArrayEquals(VALUE, encryptor.decrypt(encryptor.encrypt(VALUE)));

    // derived by the write, then reused by the read
    assertEquals(1, encryptor.derivations.get());
  }

  @Test
  void testKeyDerivedOncePerSalt() {
    final CountingEncryptor encryptor = new CountingEncryptor();

    // each write draws its own salt, so its own key
    final byte[] first = encryptor.encrypt(VALUE);
    final byte[] second = encryptor.encrypt(VALUE);
    assertArrayEquals(VALUE, encryptor.decrypt(first));
    assertArrayEquals(VALUE, encryptor.decrypt(second));

    assertEquals(2, encryptor.derivations.get());
  }

  @Test
  void testKeyDerivedOnceForParallelReads() throws Exception {
    final byte[] encrypted = BytesEncryptorPbkdf2Sha256.gcm(SECRET_KEY).encrypt(VALUE);
    final CountingEncryptor reader = new CountingEncryptor();

    final int threads = 8;
    final ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      final CountDownLatch start = new CountDownLatch(1);
      final List<Future<byte[]>> results = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  return reader.decrypt(encrypted);
                }));
      }
      start.countDown();
      for (Future<byte[]> result : results) {
        assertArrayEquals(VALUE, result.get());
      }
    } finally {
      pool.shutdownNow();
    }

    // the threads that missed the key waited for the one deriving it
    assertEquals(1, reader.derivations.get());
  }

  @Test
  void testSharedSaltDerivesKeyOnce() {
    final CountingEncryptor encryptor = new CountingEncryptor(SaltPolicy.SHARED);

    final List<byte[]> values = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      values.add(encryptor.encrypt(VALUE));
    }

    // one salt, so one key, for all the values
    for (byte[] encrypted : values) {
      assertArrayEquals(saltOf(values.getFirst()), saltOf(encrypted));
      assertArrayEquals(VALUE, encryptor.decrypt(encrypted));
    }
    assertEquals(1, encryptor.derivations.get());

    // but each value has its own IV
    assertEquals(values.size(), values.stream().map(ByteBuffer::wrap).distinct().count());
  }

  @Test
  void testSharedSaltRenewedAfterMaxUses() {
    final CountingEncryptor encryptor = new CountingEncryptor(SaltPolicy.shared(3));

    final List<ByteBuffer> salts = new ArrayList<>();
    for (int i = 0; i < 7; i++) {
      salts.add(ByteBuffer.wrap(saltOf(encryptor.encrypt(VALUE))));
    }

    // three values per salt: a, a, a, b, b, b, c
    assertEquals(List.of(salts.get(0), salts.get(0), salts.get(0)), salts.subList(0, 3));
    assertEquals(List.of(salts.get(3), salts.get(3), salts.get(3)), salts.subList(3, 6));
    assertEquals(3, salts.stream().distinct().count());
    assertEquals(3, encryptor.derivations.get());
  }

  @Test
  void testSharedSaltNeverTakenMoreThanMaxUses() throws Exception {
    final int maxUses = 10;
    final int threads = 8;
    final int perThread = 50;
    final CountingEncryptor encryptor = new CountingEncryptor(1_000, SaltPolicy.shared(maxUses));

    final ExecutorService pool = Executors.newFixedThreadPool(threads);
    final List<byte[]> values = new ArrayList<>();
    try {
      final CountDownLatch start = new CountDownLatch(1);
      final List<Future<List<byte[]>>> results = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  final List<byte[]> encrypted = new ArrayList<>();
                  for (int j = 0; j < perThread; j++) {
                    encrypted.add(encryptor.encrypt(VALUE));
                  }
                  return encrypted;
                }));
      }
      start.countDown();
      for (Future<List<byte[]>> result : results) {
        values.addAll(result.get());
      }
    } finally {
      pool.shutdownNow();
    }

    // each salt is taken exactly maxUses times, even when threads race to renew it
    final Map<ByteBuffer, Long> uses =
        values.stream()
            .collect(Collectors.groupingBy(v -> ByteBuffer.wrap(saltOf(v)), Collectors.counting()));
    assertEquals(threads * perThread / maxUses, uses.size());
    uses.values().forEach(count -> assertEquals(maxUses, count.longValue()));
    assertEquals(uses.size(), encryptor.derivations.get());

    for (byte[] encrypted : values) {
      assertArrayEquals(VALUE, encryptor.decrypt(encrypted));
    }
  }

  @Test
  void testEachEncryptorDrawsItsOwnSharedSalt() {
    final byte[] first = new CountingEncryptor(SaltPolicy.SHARED).encrypt(VALUE);
    final byte[] second = new CountingEncryptor(SaltPolicy.SHARED).encrypt(VALUE);

    assertFalse(Arrays.equals(saltOf(first), saltOf(second)));
  }

  @Nested
  class GcmSha256 extends Base {
    @Override
    BytesEncryptorPbkdf2Sha256 encryptor() {
      return BytesEncryptorPbkdf2Sha256.gcm(SECRET_KEY);
    }

    @Override
    byte[] prefixBytes() {
      return BytesEncryptorPbkdf2Sha256.PREFIX_BYTES;
    }
  }

  @Nested
  class CbcSha256 extends Base {
    @Override
    BytesEncryptorPbkdf2Sha256 encryptor() {
      return BytesEncryptorPbkdf2Sha256.cbc(SECRET_KEY);
    }

    @Override
    byte[] prefixBytes() {
      return BytesEncryptorPbkdf2Sha256.PREFIX_BYTES;
    }
  }

  @Nested
  class GcmSha512 extends Base {
    @Override
    BytesEncryptorPbkdf2Sha512 encryptor() {
      return BytesEncryptorPbkdf2Sha512.gcm(SECRET_KEY);
    }

    @Override
    byte[] prefixBytes() {
      return BytesEncryptorPbkdf2Sha512.PREFIX_BYTES;
    }
  }

  @Nested
  class CbcSha512 extends Base {
    @Override
    BytesEncryptorPbkdf2Sha512 encryptor() {
      return BytesEncryptorPbkdf2Sha512.cbc(SECRET_KEY);
    }

    @Override
    byte[] prefixBytes() {
      return BytesEncryptorPbkdf2Sha512.PREFIX_BYTES;
    }
  }
}
