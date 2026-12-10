/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.auth;

import com.axelor.auth.UserSession.Device;
import com.axelor.auth.db.User;
import com.axelor.common.StringUtils;
import com.axelor.inject.Beans;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.apache.shiro.SecurityUtils;
import org.apache.shiro.session.Session;
import org.apache.shiro.session.mgt.eis.SessionDAO;
import org.apache.shiro.subject.PrincipalCollection;
import org.apache.shiro.subject.Subject;
import org.apache.shiro.subject.support.DefaultSubjectContext;

/** Manages session attributes. */
public class AuthSessionService {

  public static final String REMOTE_IP = "com.axelor.internal.remoteIp";
  public static final String USER_AGENT = "com.axelor.internal.userAgent";

  @Inject private UserAgentParser userAgentParser;

  public Collection<Session> getActiveSessions() {
    return Beans.get(SessionDAO.class).getActiveSessions();
  }

  /**
   * Returns all active sessions belonging to the given user.
   *
   * @param user the user whose sessions to retrieve
   * @return collection of active sessions for the user
   */
  public Collection<Session> getActiveSessions(User user) {
    return getActiveSessions().stream()
        .filter(
            session -> {
              Object principals =
                  session.getAttribute(DefaultSubjectContext.PRINCIPALS_SESSION_KEY);
              if (principals instanceof PrincipalCollection principalCollection) {
                return user.getCode().equals(principalCollection.getPrimaryPrincipal().toString());
              }
              return false;
            })
        .collect(Collectors.toList());
  }

  /**
   * Revokes the session identified by the given session ID.
   *
   * @param sessionId the ID of the session to revoke
   */
  public void terminateSession(String sessionId) {
    terminateSession(
        new Subject.Builder(SecurityUtils.getSecurityManager())
            .sessionId(sessionId)
            .buildSubject());
  }

  /**
   * Revokes the given Shiro session.
   *
   * @param session the session to revoke
   */
  public void terminateSession(Session session) {
    terminateSession(session.getId().toString());
  }

  /**
   * Logs out the given subject, effectively revoking its session and firing logout events.
   *
   * @param subject the subject to log out
   */
  public void terminateSession(Subject subject) {
    subject.logout();
  }

  /**
   * Revokes all active sessions for the given user.
   *
   * @param user the user whose sessions to revoke
   * @param includeCurrentSession whether to also revoke the caller's current session
   */
  public void terminateSessions(User user, boolean includeCurrentSession) {
    Subject subject = AuthUtils.getSubject();
    Session current = subject != null ? subject.getSession(false) : null;

    for (Session session : getActiveSessions(user)) {
      if (!includeCurrentSession && current != null && session.getId().equals(current.getId())) {
        continue;
      }
      terminateSession(session);
    }
  }

  /**
   * Returns the list of active sessions for the given user, formatted for front-end consumption.
   *
   * <p>Each {@link UserSession} includes device info, timestamps as epoch milliseconds, and a flag
   * indicating whether it is the caller's current session.
   *
   * @param user the user whose sessions to retrieve
   * @return list of {@link UserSession} objects
   */
  public List<UserSession> getSessionsData(User user) {
    Subject subject = AuthUtils.getSubject();
    Session current = subject != null ? subject.getSession(false) : null;
    return getActiveSessions(user).stream()
        .map(session -> toUserSession(session, current))
        .toList();
  }

  /**
   * Finds an active session for the given user matching the opaque session handle returned by
   * {@link #getSessionsData(User)}.
   *
   * @param user the user whose sessions to search
   * @param sessionHandle the opaque handle of the session
   * @return the matching session, or empty if none matches
   */
  public Optional<Session> findActiveSession(User user, String sessionHandle) {
    if (user == null || StringUtils.isBlank(sessionHandle)) {
      return Optional.empty();
    }
    return getActiveSessions(user).stream()
        .filter(session -> sessionHandle.equals(getSessionHandle(session)))
        .findFirst();
  }

  /**
   * Returns a deterministic opaque handle for the given session, safe to expose to clients without
   * revealing the real session ID.
   *
   * @param session the session
   * @return hex-encoded SHA-256 hash of the session ID
   */
  public String getSessionHandle(Session session) {
    return hashSessionId(session.getId().toString());
  }

  static String hashSessionId(String sessionId) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(sessionId.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 not available", e);
    }
  }

  private UserSession toUserSession(Session session, Session current) {
    String remoteIp = (String) session.getAttribute(REMOTE_IP);
    String rawUa = (String) session.getAttribute(USER_AGENT);

    UserAgentParser.UserAgentInfo ua = userAgentParser.parse(rawUa);
    Device device = ua != null ? Device.of(remoteIp, ua) : Device.ofIpOnly(remoteIp);

    return new UserSession(
        getSessionHandle(session),
        session.getStartTimestamp().toInstant().toEpochMilli(),
        session.getLastAccessTime().toInstant().toEpochMilli(),
        current != null && session.getId().equals(current.getId()),
        device);
  }
}
