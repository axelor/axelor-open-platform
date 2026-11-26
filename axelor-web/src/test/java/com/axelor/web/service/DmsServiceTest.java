/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.web.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.axelor.auth.AuthUtils;
import com.axelor.auth.db.Permission;
import com.axelor.auth.db.Role;
import com.axelor.auth.db.User;
import com.axelor.auth.db.repo.UserRepository;
import com.axelor.db.JPA;
import com.axelor.dms.db.DMSFile;
import com.axelor.dms.db.repo.DMSFileRepository;
import com.axelor.inject.Beans;
import com.axelor.rpc.Request;
import com.axelor.test.GuiceExtension;
import com.axelor.test.GuiceModules;
import com.axelor.web.TestModule;
import com.google.inject.Injector;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Response.Status;
import jakarta.ws.rs.core.StreamingOutput;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.apache.shiro.SecurityUtils;
import org.apache.shiro.util.ThreadContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A ZIP download of DMS folders holds the files the user may read, under the same rules as the file
 * listing, whether the read access comes from a role or from a share.
 */
@ExtendWith(GuiceExtension.class)
@GuiceModules(TestModule.class)
class DmsServiceTest {

  private static final String READER = "dms-zip-reader";
  private static final String CONDITIONAL_READER = "dms-zip-conditional-reader";
  private static final String SHAREE = "dms-zip-sharee";

  private static Long folderA;
  private static Long folderB;

  /**
   * Creates the documents and the users the tests download them as.
   *
   * <p>The documents, where {@code a}, {@code hidden}, {@code b} and {@code c} are HTML documents,
   * named {@code <name>.html} in the ZIP:
   *
   * <pre>
   * Folder A/
   *   a
   *   hidden
   *   Sub/          shared with dms-zip-sharee (READ)
   *     b
   * Folder B/
   *   c
   * </pre>
   *
   * <p>The admin creates the documents, shares {@code Sub} through {@link
   * DmsService#savePermissions} as the DMS share dialog does, then adds {@code b} to it. No other
   * document is shared. The users, none of them admin:
   *
   * <ul>
   *   <li>{@code dms-zip-reader}: a role reads every {@code DMSFile}. Reads everything.
   *   <li>{@code dms-zip-conditional-reader}: a role reads {@code DMSFile} under the condition
   *       {@code self.fileName <> 'hidden'}. Reads everything but {@code hidden}.
   *   <li>{@code dms-zip-sharee}: no role, only the share of {@code Sub}. Sharing a folder also
   *       shares its contents and lets the user read the folders above it. Reads only {@code Sub},
   *       {@code b} and {@code Folder A}.
   * </ul>
   */
  @BeforeAll
  static void fixtures() {
    try {
      final Long subId =
          JPA.callInTransaction(
              () -> {
                AuthUtils.setCurrentUser(admin());

                var a = folder("Folder A", null);
                page("a", a);
                page("hidden", a);
                var sub = folder("Sub", a);
                var b = folder("Folder B", null);
                page("c", b);

                user(READER, permission("perm.dms.zip.read", null));
                user(
                    CONDITIONAL_READER,
                    permission("perm.dms.zip.read.visible", "self.fileName <> 'hidden'"));
                var sharee = user(SHAREE);

                var share = new Request();
                share.setRecords(
                    List.of(Map.of("user", Map.of("id", sharee.getId()), "value", "READ")));
                service().savePermissions(sub.getId(), share);

                folderA = a.getId();
                folderB = b.getId();
                return sub.getId();
              });

      // Added later, as by another request: a new document takes the shares of its folder as it's
      // saved, while the documents already in the folder get them after the commit, from a
      // background task that nothing waits for.
      JPA.clear();
      JPA.runInTransaction(() -> page("b", JPA.find(DMSFile.class, subId)));
    } finally {
      AuthUtils.removeCurrentUser();
    }
  }

  @AfterEach
  void signOut() {
    AuthUtils.removeCurrentUser();
    ThreadContext.unbindSubject();
  }

  /** The service, outside of a request. */
  private static DmsService service() {
    var service = new DmsService();
    Beans.get(Injector.class).injectMembers(service);
    return service;
  }

  private static User admin() {
    var users = Beans.get(UserRepository.class);
    var admin = users.findByCode("admin");
    if (admin == null) {
      admin = new User("admin", "Administrator");
      admin.setPassword("admin");
      admin = users.save(admin);
    }
    return admin;
  }

  private static DMSFile folder(String name, DMSFile parent) {
    var folder = new DMSFile();
    folder.setFileName(name);
    folder.setIsDirectory(true);
    folder.setParent(parent);
    return Beans.get(DMSFileRepository.class).save(folder);
  }

  private static DMSFile page(String name, DMSFile parent) {
    var page = new DMSFile();
    page.setFileName(name);
    page.setContentType("html");
    page.setContent("<p>" + name + "</p>");
    page.setParent(parent);
    return Beans.get(DMSFileRepository.class).save(page);
  }

  private static Permission permission(String name, String condition) {
    var permission = new Permission();
    permission.setName(name);
    permission.setObject(DMSFile.class.getName());
    permission.setCanRead(true);
    permission.setCondition(condition);
    return permission;
  }

  private static User user(String code, Permission... permissions) {
    var user = new User(code, code);
    user.setPassword(code);
    if (permissions.length > 0) {
      var role = new Role(code);
      for (var permission : permissions) {
        role.addPermission(JPA.save(permission));
      }
      user.addRole(JPA.save(role));
    }
    return Beans.get(UserRepository.class).save(user);
  }

  /**
   * Downloads the given documents as the given user, the way the DMS toolbar does: a batch, then
   * its download.
   */
  private static List<String> download(String code, Long... ids) {
    return JPA.callInTransaction(
        () -> {
          AuthUtils.setCurrentUser(Beans.get(UserRepository.class).findByCode(code));
          // the batch is kept in the session
          SecurityUtils.getSubject().getSession(true);

          var service = service();

          var request = new Request();
          request.setRecords(new ArrayList<>(List.of((Object[]) ids)));
          var batch = service.onDownload(request);
          assertEquals(Status.OK.getStatusCode(), batch.getStatus());
          var batchId = (String) ((Map<?, ?>) batch.getEntity()).get("batchId");

          var response = service.doDownload(batchId);
          assertEquals(Status.OK.getStatusCode(), response.getStatus());
          return entries(response);
        });
  }

  /**
   * Lists the given documents and what they hold as the given user, through the file listing
   * service ({@code GET ws/dms/files}): from the root, one folder at a time. The entries are named
   * as in the ZIP.
   */
  private static List<String> list(String code, Long... ids) {
    return JPA.callInTransaction(
        () -> {
          AuthUtils.setCurrentUser(Beans.get(UserRepository.class).findByCode(code));
          var selected = List.of(ids);
          var entries = new ArrayList<String>();
          for (var document : listFiles(null)) {
            if (selected.contains(id(document))) {
              list(document, "", entries);
            }
          }
          entries.sort(null);
          return entries;
        });
  }

  private static void list(Map<?, ?> document, String base, List<String> entries) {
    var path = base + document.get("fileName");
    if (Boolean.TRUE.equals(document.get("isDirectory"))) {
      entries.add(path + "/");
      for (var child : listFiles(id(document))) {
        list(child, path + "/", entries);
      }
    } else {
      // all the documents are HTML pages
      entries.add(path + ".html");
    }
  }

  private static List<Map<?, ?>> listFiles(Long parent) {
    var data = (List<?>) service().listFiles(parent, null).getData();
    return data.stream().<Map<?, ?>>map(Map.class::cast).toList();
  }

  private static Long id(Map<?, ?> document) {
    return ((Number) document.get("id")).longValue();
  }

  /**
   * Asserts that the ZIP of the given documents, downloaded as the given user, holds the given
   * entries, and that the file listing shows the user the same documents.
   */
  private static void assertDownloads(String code, List<String> expected, Long... ids) {
    assertEquals(expected, download(code, ids), "ZIP download");
    assertEquals(expected, list(code, ids), "file listing");
  }

  private static List<String> entries(Response response) {
    var bytes = new ByteArrayOutputStream();
    var entries = new ArrayList<String>();
    try {
      ((StreamingOutput) response.getEntity()).write(bytes);
      try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
        for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
          entries.add(entry.getName());
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    entries.sort(null);
    return entries;
  }

  @Test
  void roleReadDownloadsTheFilesOfEachFolder() {
    assertDownloads(
        READER,
        List.of(
            "Folder A/",
            "Folder A/Sub/",
            "Folder A/Sub/b.html",
            "Folder A/a.html",
            "Folder A/hidden.html",
            "Folder B/",
            "Folder B/c.html"),
        folderA,
        folderB);
  }

  @Test
  void roleConditionStillLeavesOutFilesTheUserMayNotRead() {
    assertDownloads(
        CONDITIONAL_READER,
        List.of(
            "Folder A/",
            "Folder A/Sub/",
            "Folder A/Sub/b.html",
            "Folder A/a.html",
            "Folder B/",
            "Folder B/c.html"),
        folderA,
        folderB);
  }

  @Test
  void shareDownloadsOnlyTheSharedFiles() {
    assertDownloads(SHAREE, List.of("Folder A/", "Folder A/Sub/", "Folder A/Sub/b.html"), folderA);
  }
}
