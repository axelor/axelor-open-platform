/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.apache.shiro.cache.jcache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.axelor.auth.pac4j.TenantSessionIdGenerator;
import com.github.benmanes.caffeine.jcache.configuration.CaffeineConfiguration;
import com.github.benmanes.caffeine.jcache.spi.CaffeineCachingProvider;
import java.io.Serializable;
import java.net.URI;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.cache.CacheManager;
import javax.cache.Caching;
import javax.cache.configuration.MutableConfiguration;
import org.apache.shiro.session.UnknownSessionException;
import org.apache.shiro.session.mgt.SimpleSession;
import org.apache.shiro.session.mgt.eis.EnterpriseCacheSessionDAO;
import org.junit.jupiter.api.Test;

class AxelorJCacheManagerTest {

  @Test
  void activeSessionCacheShouldIsolateSessionsPerTenant() {
    var provider = Caching.getCachingProvider(CaffeineCachingProvider.class.getName());
    URI uri = URI.create("urn:test:axelor-jcache-" + UUID.randomUUID());
    try (CacheManager jcacheManager = provider.getCacheManager(uri, getClass().getClassLoader())) {
      var jcacheConfig = new MutableConfiguration<Object, Object>();
      jcacheConfig.setTypes(Object.class, Object.class);
      var config = new CaffeineConfiguration<Object, Object>(jcacheConfig);
      config.setExpireAfterAccess(OptionalLong.of(60 * 60_000_000_000L));

      AtomicReference<String> currentTenant = new AtomicReference<>("tena");
      var shiroCacheManager =
          new AxelorJCacheManager(config, jcacheManager, 60, () -> true, currentTenant::get);

      var sessionDAO = new EnterpriseCacheSessionDAO();
      sessionDAO.setCacheManager(shiroCacheManager);
      sessionDAO.setSessionIdGenerator(new TenantSessionIdGenerator(currentTenant::get));

      // Create session under tenant A
      Serializable idA = sessionDAO.create(new SimpleSession());
      assertEquals(idA, sessionDAO.readSession(idA).getId());
      assertEquals(1, sessionDAO.getActiveSessions().size());

      // Switch to tenant B: tenant A's session must not be readable or listed
      currentTenant.set("tenb");
      assertThrows(UnknownSessionException.class, () -> sessionDAO.readSession(idA));
      assertTrue(sessionDAO.getActiveSessions().isEmpty());

      // Create session under tenant B and verify tenant A only sees its own session
      Serializable idB = sessionDAO.create(new SimpleSession());
      assertEquals(idB, sessionDAO.readSession(idB).getId());
      assertEquals(1, sessionDAO.getActiveSessions().size());

      currentTenant.set("tena");
      assertEquals(idA, sessionDAO.readSession(idA).getId());
      assertThrows(UnknownSessionException.class, () -> sessionDAO.readSession(idB));
      assertEquals(1, sessionDAO.getActiveSessions().size());
    }
  }
}
