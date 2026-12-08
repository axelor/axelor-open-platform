/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.common;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class FdAssertions {

  private FdAssertions() {}

  // Linux-only FD check; Windows still fails Files.delete() on open handles.
  static void assertNotOpenInProcFd(Path path) throws IOException {
    Path procFd = Path.of("/proc/self/fd");
    if (!Files.isDirectory(procFd)) {
      return;
    }
    String targetPath = path.toRealPath().toString();
    try (var fds = Files.list(procFd)) {
      boolean stillOpen =
          fds.anyMatch(
              fd -> {
                try {
                  String link = Files.readSymbolicLink(fd).toString();
                  return link.equals(targetPath) || link.equals(targetPath + " (deleted)");
                } catch (IOException e) {
                  return false;
                }
              });
      assertFalse(stillOpen, "File descriptor leaked for " + targetPath);
    }
  }
}
