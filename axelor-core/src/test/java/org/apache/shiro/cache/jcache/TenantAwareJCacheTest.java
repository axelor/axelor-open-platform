/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.apache.shiro.cache.jcache;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.cache.Cache;
import org.junit.jupiter.api.Test;

class TenantAwareJCacheTest {

  private record StubCache(
      Cache<String, String> cache,
      Map<String, String> data,
      AtomicBoolean cleared,
      AtomicBoolean closed) {}

  @SuppressWarnings("unchecked")
  private static StubCache newStubCache() {
    Map<String, String> data = new HashMap<>();
    AtomicBoolean cleared = new AtomicBoolean(false);
    AtomicBoolean closed = new AtomicBoolean(false);

    Cache<String, String> proxy =
        (Cache<String, String>)
            Proxy.newProxyInstance(
                TenantAwareJCacheTest.class.getClassLoader(),
                new Class<?>[] {Cache.class},
                (p, method, args) ->
                    switch (method.getName()) {
                      case "put" -> {
                        data.put((String) args[0], (String) args[1]);
                        yield null;
                      }
                      case "get" -> data.get(args[0]);
                      case "clear" -> {
                        cleared.set(true);
                        data.clear();
                        yield null;
                      }
                      case "close" -> {
                        closed.set(true);
                        yield null;
                      }
                      case "isClosed" -> closed.get();
                      default -> null;
                    });
    return new StubCache(proxy, data, cleared, closed);
  }

  @Test
  void shouldIsolateEntriesPerTenantAndCloseWithoutClearingBackingStore() {
    AtomicReference<String> currentTenant = new AtomicReference<>("tena");
    Map<String, StubCache> created = new HashMap<>();
    var tenantCache =
        new TenantAwareJCache<String, String>(
            tenant -> created.computeIfAbsent(tenant, k -> newStubCache()).cache(),
            60,
            currentTenant::get);

    tenantCache.put("sid-1", "session-a");
    assertEquals("session-a", tenantCache.get("sid-1"));

    // Tenant B cannot see Tenant A's session
    currentTenant.set("tenb");
    assertNull(tenantCache.get("sid-1"));
    tenantCache.put("sid-2", "session-b");
    assertEquals("session-b", tenantCache.get("sid-2"));

    // Eviction/close releases local handles without clearing distributed backing stores
    tenantCache.close();

    assertEquals(2, created.size());
    for (StubCache inner : created.values()) {
      await().atMost(Duration.ofSeconds(2)).untilTrue(inner.closed());
      assertFalse(inner.cleared().get(), "inner cache must not be cleared on eviction/close");
    }
    assertEquals("session-a", created.get("tena").data().get("sid-1"));
    assertEquals("session-b", created.get("tenb").data().get("sid-2"));
  }
}
