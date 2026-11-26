/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.auth;

import com.axelor.auth.db.Permission;
import com.axelor.auth.db.User;
import com.axelor.common.StringUtils;
import com.axelor.db.JpaSecurity;
import com.axelor.db.Model;
import com.axelor.rpc.filter.Filter;
import com.axelor.rpc.filter.JPQLFilter;
import com.axelor.script.GroovyScriptHelper;
import com.axelor.script.ScriptBindings;
import jakarta.inject.Provider;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.shiro.authz.UnauthorizedException;

@Singleton
class AuthSecurity implements JpaSecurity, Provider<JpaSecurity> {

  private static final class Condition {

    private Filter filter;

    public Condition(User user, String condition, String params) {

      final List<Object> args = new ArrayList<>();

      if (StringUtils.notBlank(params)) {
        for (String param : params.split(",")) {
          param = param.trim();
          if ("__user__".equals(param)) {
            args.add(user);
          } else {
            final Object value = eval(user, "__user__", param);
            args.add(value);
          }
        }
      }

      this.filter = new JPQLFilter(condition, args.toArray());
    }

    private Object eval(Object bean, String prefix, String expr) {
      if (bean == null) {
        return null;
      }

      return new GroovyScriptHelper(new ScriptBindings(Collections.singletonMap(prefix, bean)))
          .eval(expr);
    }

    public Filter getFilter() {
      return filter;
    }

    @Override
    public String toString() {
      return filter.getQuery();
    }
  }

  private AuthResolver authResolver = new AuthResolver();

  private User getUser() {
    final User user = AuthUtils.getUser();
    if (user == null || AuthUtils.isAdmin(user)) {
      return null;
    }
    return user;
  }

  private static boolean isUnconditional(Permission permission) {
    return StringUtils.isBlank(permission.getCondition());
  }

  @Override
  public boolean hasRole(String name) {
    final User user = getUser();
    if (user == null) {
      return true;
    }
    return AuthUtils.hasRole(user, name);
  }

  @Override
  public Set<AccessType> getAccessTypes(Class<? extends Model> model) {
    return getAccessTypes(model, null);
  }

  @Override
  public Set<AccessType> getAccessTypes(Class<? extends Model> model, Long id) {
    final Set<AccessType> types = new HashSet<>();
    for (AccessType type : AccessType.values()) {
      if (id == null ? isPermitted(type, model) : isPermitted(type, model, id)) {
        types.add(type);
      }
    }
    return types;
  }

  @Override
  public Filter getFilter(AccessType type, Class<? extends Model> model, Long... ids) {
    final User user = getUser();
    if (user == null) {
      return null;
    }

    final Set<Permission> permissions = authResolver.resolve(user, model.getName(), type);
    if (permissions.isEmpty()) {
      return null;
    }

    final Filter idFilter =
        ids != null && ids.length > 0 && ids[0] != null
            ? Filter.in("id", Arrays.asList(ids))
            : null;

    // permissions are combined with OR: one without condition grants every record
    if (permissions.stream().anyMatch(AuthSecurity::isUnconditional)) {
      return idFilter;
    }

    final List<Filter> conditions = new ArrayList<>();
    for (Permission permission : permissions) {
      conditions.add(
          new Condition(user, permission.getCondition(), permission.getConditionParams())
              .getFilter());
    }

    final Filter filter = Filter.or(conditions);
    return idFilter == null ? filter : Filter.and(filter, idFilter);
  }

  @Override
  public boolean isPermitted(AccessType type, Class<? extends Model> model, Long... ids) {
    final User user = getUser();
    if (user == null) {
      return true;
    }

    final Set<Permission> permissions = authResolver.resolve(user, model.getName(), type);
    if (permissions.isEmpty()) {
      return false;
    }

    // check whether non-conditional permissions are granted
    for (Permission permission : permissions) {
      if (isUnconditional(permission) && authResolver.hasAccess(permission, type)) {
        return true;
      }
    }

    if (ids == null || ids.length == 0) {
      return true;
    }

    final Filter filter = this.getFilter(type, model, ids);
    if (filter == null) {
      return true;
    }

    return filter.build(model).count() == ids.length;
  }

  @Override
  public void check(AccessType type, Class<? extends Model> model, Long... ids) {
    if (isPermitted(type, model, ids)) {
      return;
    }
    final AuthSecurityException cause = new AuthSecurityException(type, model, ids);
    throw new UnauthorizedException(cause.getMessage(), cause);
  }

  @Override
  public JpaSecurity get() {
    return new AuthSecurity();
  }
}
