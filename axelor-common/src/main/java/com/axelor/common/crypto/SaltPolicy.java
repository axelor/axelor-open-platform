/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.common.crypto;

/**
 * How a PBKDF2 encryptor draws the salt, and so the key, of the values it encrypts.
 *
 * <p>Each encrypted value stores its salt in its header, so values are decrypted the same way
 * whatever policy encrypted them.
 */
public final class SaltPolicy {

  /** Number of encryptions after which a {@link #SHARED} salt is renewed. */
  static final long SHARED_SALT_MAX_USES = 1L << 24;

  /** A new random salt for each value, so a new key derivation for each encryption. */
  public static final SaltPolicy PER_VALUE = new SaltPolicy(1);

  /**
   * One random salt per encryptor, renewed after 16,777,216 (2^24) encryptions. The key is derived
   * once per salt and reused, while each value still gets its own random IV. The renewal keeps each
   * AES-GCM key far below the 2^32 encryptions allowed with random IVs (NIST SP 800-38D).
   */
  public static final SaltPolicy SHARED = new SaltPolicy(SHARED_SALT_MAX_USES);

  private final long maxUses;

  private SaltPolicy(long maxUses) {
    this.maxUses = maxUses;
  }

  /** Returns a shared salt policy renewing the salt after the given number of encryptions. */
  static SaltPolicy shared(long maxUses) {
    if (maxUses < 1) {
      throw new IllegalArgumentException("A salt must be usable at least once: " + maxUses);
    }
    return new SaltPolicy(maxUses);
  }

  /** Returns how many encryptions may use the same salt. */
  long maxUses() {
    return maxUses;
  }
}
