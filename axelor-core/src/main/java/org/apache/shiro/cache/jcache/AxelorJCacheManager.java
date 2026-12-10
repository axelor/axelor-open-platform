/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.apache.shiro.cache.jcache;

import com.axelor.app.AvailableAppSettings;
import com.axelor.db.tenants.TenantModule;
import com.axelor.db.tenants.TenantResolver;
import com.axelor.event.Observes;
import com.axelor.events.ShutdownEvent;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import javax.cache.CacheException;
import javax.cache.CacheManager;
import javax.cache.configuration.Configuration;
import org.apache.shiro.cache.Cache;

/** Shiro JCache Manager where we can pass configuration to created caches. */
public class AxelorJCacheManager extends JCacheManager {

  private final Configuration<?, ?> config;
  private final long sessionTimeoutMinutes;
  private final BooleanSupplier multiTenancyEnabled;
  private final Supplier<String> tenantSupplier;

  private static final String PREFIX = "shiro:";

  @Inject
  public AxelorJCacheManager(
      @Named("shiro") Configuration<Object, Object> config,
      @Named("shiro") CacheManager cacheManager,
      @Named(AvailableAppSettings.SESSION_TIMEOUT) long sessionTimeoutMinutes) {
    this(
        config,
        cacheManager,
        sessionTimeoutMinutes,
        TenantModule::isEnabled,
        TenantResolver::currentTenantIdentifier);
  }

  AxelorJCacheManager(
      Configuration<Object, Object> config,
      CacheManager cacheManager,
      long sessionTimeoutMinutes,
      BooleanSupplier multiTenancyEnabled,
      Supplier<String> tenantSupplier) {
    this.config = config;
    this.sessionTimeoutMinutes = sessionTimeoutMinutes;
    this.multiTenancyEnabled = multiTenancyEnabled;
    this.tenantSupplier = tenantSupplier;
    setCacheManager(cacheManager);
  }

  @Override
  public <K, V> Cache<K, V> getCache(String name) throws CacheException {
    javax.cache.Cache<K, V> cache =
        multiTenancyEnabled.getAsBoolean()
            ? new TenantAwareJCache<>(
                tenant -> getJCache("%s%s:%s".formatted(PREFIX, tenant, name)),
                sessionTimeoutMinutes,
                tenantSupplier)
            : getJCache(PREFIX + name);

    // Access to package private JCacheManager#JCache
    return new JCacheManager.JCache<>(cache);
  }

  private <K, V> javax.cache.Cache<K, V> getJCache(String name) {
    var manager = getCacheManager();
    javax.cache.Cache<K, V> cache = manager.getCache(name);

    if (cache == null) {
      synchronized (this) {
        cache = manager.getCache(name);
        if (cache == null) {
          @SuppressWarnings("unchecked")
          var typedConfig = (Configuration<K, V>) config;
          cache = manager.createCache(name, typedConfig);
        }
      }
    }

    return cache;
  }

  public <K, V> Configuration<K, V> getConfig() {
    @SuppressWarnings("unchecked")
    var typedConfig = (Configuration<K, V>) config;
    return typedConfig;
  }

  protected void onAppShutdownEvent(@Observes ShutdownEvent event) {
    getCacheManager().close();
  }
}
