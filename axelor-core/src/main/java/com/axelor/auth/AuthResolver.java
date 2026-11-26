/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.auth;

import com.axelor.auth.db.Permission;
import com.axelor.auth.db.Role;
import com.axelor.auth.db.User;
import com.axelor.db.JpaSecurity.AccessType;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;

/** This class is responsible to resolve permissions. */
final class AuthResolver {

  /**
   * Check whether the given {@link Permission} confirms the requested access type.
   *
   * @param permission the permission instance to check
   * @param accessType the required access type, if null, returns true always
   * @return true if can confirm or given accessType is null otherwise false
   */
  boolean hasAccess(Permission permission, AccessType accessType) {
    if (accessType == null) {
      return true;
    }
    switch (accessType) {
      case READ:
        return Boolean.TRUE.equals(permission.getCanRead());
      case WRITE:
        return Boolean.TRUE.equals(permission.getCanWrite());
      case CREATE:
        return Boolean.TRUE.equals(permission.getCanCreate());
      case REMOVE:
        return Boolean.TRUE.equals(permission.getCanRemove());
      case IMPORT:
        return Boolean.TRUE.equals(permission.getCanImport());
      case EXPORT:
        return Boolean.TRUE.equals(permission.getCanExport());
      default:
        return false;
    }
  }

  /**
   * Filter the given set of permissions for the given object with the required access type. <br>
   *
   * <p>It keeps the permissions granting the access type on the object, by its exact name or by the
   * wild card of its package (e.g. {@code com.axelor.sale.db.*} for {@code
   * com.axelor.sale.db.Order}). Neither has priority over the other.
   *
   * @param permissions set of permissions to filter
   * @param object object name for which to check the permission
   * @param type the requested access type
   * @return filtered set of {@link Permission}
   */
  private Set<Permission> filterPermissions(
      final Set<Permission> permissions, final String object, final AccessType type) {
    final Set<Permission> all = new LinkedHashSet<>();
    if (permissions == null || permissions.isEmpty()) {
      return all;
    }

    // add object permissions
    for (final Permission permission : permissions) {
      if (Objects.equals(object, permission.getObject()) && hasAccess(permission, type)) {
        all.add(permission);
      }
    }

    // add wild card permissions
    final String pkg = object.substring(0, object.lastIndexOf('.')) + ".*";
    for (final Permission permission : permissions) {
      if (Objects.equals(pkg, permission.getObject()) && hasAccess(permission, type)) {
        all.add(permission);
      }
    }

    return all;
  }

  /**
   * Get the set of {@link Permission} for the given type on the object.
   *
   * <p>The permissions assigned to the user, to the user's roles, to the user's group and to the
   * group's roles are all collected, with no priority between them: they are combined with OR, so
   * any of them granting the access type grants it.
   *
   * @param user the user to authorize
   * @param object the object name (class or package name)
   * @param type access type to check
   * @return {@link Set} of {@link Permission}
   */
  public Set<Permission> resolve(final User user, final String object, final AccessType type) {

    // user permissions
    Set<Permission> all = filterPermissions(user.getPermissions(), object, type);

    // user's role permissions
    if (user.getRoles() != null) {
      for (final Role role : user.getRoles()) {
        all.addAll(filterPermissions(role.getPermissions(), object, type));
      }
    }

    // group permissions
    if (user.getGroup() != null) {
      all.addAll(filterPermissions(user.getGroup().getPermissions(), object, type));
    }

    // group's role permissions
    if (user.getGroup() != null && user.getGroup().getRoles() != null) {
      for (final Role role : user.getGroup().getRoles()) {
        all.addAll(filterPermissions(role.getPermissions(), object, type));
      }
    }

    return all;
  }
}
