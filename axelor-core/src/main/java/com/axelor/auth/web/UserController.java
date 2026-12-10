/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.auth.web;

import com.axelor.auth.AuthService;
import com.axelor.auth.AuthSessionService;
import com.axelor.auth.AuthUtils;
import com.axelor.auth.MFAService;
import com.axelor.auth.db.User;
import com.axelor.auth.db.repo.UserRepository;
import com.axelor.auth.identity.IdentityVerificationService;
import com.axelor.auth.pac4j.local.ChangePasswordException;
import com.axelor.common.StringUtils;
import com.axelor.db.JPA;
import com.axelor.i18n.I18n;
import com.axelor.inject.Beans;
import com.axelor.meta.schema.actions.ActionView;
import com.axelor.rpc.ActionRequest;
import com.axelor.rpc.ActionResponse;
import java.util.Objects;
import org.apache.shiro.session.Session;
import org.apache.shiro.subject.Subject;

public class UserController {

  public void onSave(ActionRequest request, ActionResponse response) {
    var user = request.getContext().asType(User.class);
    if (user == null || user.getId() == null) {
      return;
    }

    var mfaService = Beans.get(MFAService.class);
    var mfa = mfaService.getRelatedMfa(user, false);

    if (mfa != null
        && Boolean.TRUE.equals(mfa.getIsEmailValidated())
        && !Objects.equals(user.getEmail(), mfa.getEmail())) {
      mfaService.removeEmail(mfa);

      response.setAlert(
          I18n.get(
              "You have changed your email address. Please reconfigure it for multi-factor"
                  + " authentication."));
    }
  }

  public void showPasswordRequirements(ActionRequest request, ActionResponse response) {
    response.setValue(
        "_passwordRequirements", AuthService.getInstance().getPasswordPolicyDescriptions());
  }

  public void showChangePassword(ActionRequest request, ActionResponse response) {
    var identityVerificationService = Beans.get(IdentityVerificationService.class);

    if (identityVerificationService.requiresIdentityCheck()) {
      response.setRequestIdentityCheck(request.getAction());
      return;
    }

    User user = request.getContext().asType(User.class);

    response.setView(
        ActionView.define(I18n.get("Change Password"))
            .model(User.class.getName())
            .add("form", "user-change-password-form")
            .param("popup", "true")
            .param("popup-save", "false")
            .param("show-toolbar", "false")
            .param("forceEdit", "true")
            .context("_showRecord", user.getId())
            .map());
  }

  public void changePassword(ActionRequest request, ActionResponse response) {
    var identityVerificationService = Beans.get(IdentityVerificationService.class);

    if (identityVerificationService.requiresIdentityCheck()) {
      response.setRequestIdentityCheck(request.getAction());
      return;
    }

    User currentUser = AuthUtils.getUser();
    Long targetUserId = request.getContext().asType(User.class).getId();
    User targetUser = Beans.get(UserRepository.class).find(targetUserId);

    if (currentUser == null
        || targetUser == null
        || (!Objects.equals(currentUser.getId(), targetUser.getId())
            && !AuthUtils.isAdmin(currentUser))) {
      response.setError(I18n.get("You are not authorized to change this user password."));
      return;
    }

    String newPassword = (String) request.getContext().get("newPassword");
    String chkPassword = (String) request.getContext().get("chkPassword");

    if (StringUtils.isBlank(newPassword)) {
      response.setError(I18n.get("New password is required."));
      return;
    }

    if (!newPassword.equals(chkPassword)) {
      response.setError(I18n.get("Confirm password doesn't match with new password."));
      return;
    }

    try {
      JPA.runInTransaction(() -> AuthService.getInstance().changePassword(targetUser, newPassword));
    } catch (ChangePasswordException e) {
      response.setError(e.getMessage());
      return;
    }

    identityVerificationService.clearIdentityCheck();
    response.setNotify(I18n.get("Password changed successfully."));
    response.setCanClose(true);
  }

  /**
   * Loads the active sessions for the requested user and sets them on the response.
   *
   * <p>Only the user themselves or an admin can load sessions.
   */
  public void loadSessions(ActionRequest request, ActionResponse response) {
    Long userId = (Long) request.getContext().get("id");

    if (userId == null || userId <= 0) {
      return;
    }

    User user = JPA.find(User.class, userId);
    if (canManageSessions(user.getCode())) {
      response.setValue(
          "_xActiveSessions", Beans.get(AuthSessionService.class).getSessionsData(user));
    }
  }

  /**
   * Revokes a specific session identified by its opaque handle among the target user's active
   * sessions.
   *
   * <p>The caller must either own the session or be an admin. The current session cannot be
   * revoked.
   */
  public void terminateSession(ActionRequest request, ActionResponse response) {
    Object rawUserId = request.getContext().get("id");
    Long userId = rawUserId instanceof Number n ? n.longValue() : null;
    String sessionHandle = request.getContext().get("_sessionId") instanceof String s ? s : null;

    if (userId == null || userId <= 0 || StringUtils.isBlank(sessionHandle)) {
      return;
    }

    User user = JPA.find(User.class, userId);
    if (user == null || !canManageSessions(user.getCode())) {
      response.setError(I18n.get("You are not authorized to revoke this session."));
      return;
    }

    AuthSessionService sessionService = Beans.get(AuthSessionService.class);
    Session targetSession = sessionService.findActiveSession(user, sessionHandle).orElse(null);

    if (targetSession == null) {
      response.setError(
          I18n.get("Unable to revoke this session. Please try again or contact an administrator."));
      return;
    }

    if (isCurrentSession(targetSession)) {
      response.setError(I18n.get("You are not authorized to revoke this session."));
      return;
    }

    try {
      sessionService.terminateSession(targetSession);
      response.setNotify(I18n.get("Session has been revoked"));
      response.setReload(true);
    } catch (Exception e) {
      response.setError(
          I18n.get("Unable to revoke this session. Please try again or contact an administrator."));
    }
  }

  /**
   * Checks whether the current user is allowed to manage sessions for a given target user.
   *
   * <p>A user can manage sessions if they are an admin or if the target user code matches their
   * own.
   *
   * @param targetCode the unique code of the target user whose sessions are being managed.
   * @return true if the current user is authorized to manage the sessions for the target user;
   *     false otherwise.
   */
  private boolean canManageSessions(String targetCode) {
    User currentUser = AuthUtils.getUser();
    if (StringUtils.isBlank(targetCode) || currentUser == null) {
      return false;
    }
    return AuthUtils.isAdmin(currentUser) || currentUser.getCode().equals(targetCode);
  }

  /**
   * Checks if the target session is the current user's active session.
   *
   * @param targetSession the session to compare with the current session
   * @return true if the target session matches the current session; false otherwise
   */
  private boolean isCurrentSession(Session targetSession) {
    Subject currentSubject = AuthUtils.getSubject();
    if (currentSubject == null) {
      return false;
    }
    Session currentSession = currentSubject.getSession(false);
    if (currentSession == null || targetSession == null) {
      return false;
    }
    return currentSession.getId().equals(targetSession.getId());
  }
}
