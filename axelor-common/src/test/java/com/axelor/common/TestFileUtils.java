/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class TestFileUtils {

  @Test
  public void testGetFile() {

    File file = FileUtils.getFile("file.text");
    assertEquals("file.text", file.getPath());

    file = FileUtils.getFile("my", "dir", "file.text");
    assertEquals("my/dir/file.text".replace("/", File.separator), file.getPath());
  }

  @Test
  public void testDirUtils() {

    File source = new File("src");
    File target = new File("bin/src-copy");

    try {
      FileUtils.copyDirectory(source, target);
    } catch (IOException e) {
      fail();
    }

    assertTrue(target.exists() && target.isDirectory());
    assertNotNull(target.listFiles());
    assertTrue(target.listFiles().length > 0);

    try {
      FileUtils.deleteDirectory(target);
    } catch (IOException e) {
      fail();
    }

    assertFalse(target.exists());
  }

  @Test
  public void testSafeFileName() {
    assertNull(FileUtils.safeFileName(null));
    assertEquals(FileUtils.safeFileName(""), "");

    // trim
    assertEquals("toto.txt", FileUtils.safeFileName(" toto.txt "));

    // accent
    assertEquals("Cesar.txt", FileUtils.safeFileName("César.txt"));

    // illegal
    assertEquals("", FileUtils.safeFileName("?[]/\\=<>:;,'\"&$#*()|~`!{',}%+’«»”“"));

    // space
    assertEquals("a-fil-e.txt", FileUtils.safeFileName("a fil e.txt"));

    // illegal start and end chars
    assertEquals("a-file.txt", FileUtils.safeFileName("-a file.txt"));
    assertEquals("a-file.txt", FileUtils.safeFileName(".a file.txt."));
    assertEquals("hello.txt", FileUtils.safeFileName("hello .txt"));
    assertEquals("hello.txt", FileUtils.safeFileName("hello-_..txt"));
    assertEquals("hello.txt", FileUtils.safeFileName("-hello-_..txt "));

    // legal
    assertEquals("toto.txt", FileUtils.safeFileName("toto.txt"));
    assertEquals("漢字.txt", FileUtils.safeFileName("漢字.txt"));
    assertEquals("hello.txt", FileUtils.safeFileName(" hello.txt"));
  }

  @Test
  public void testStripExtension() {
    assertNull(FileUtils.stripExtension(null));
    assertEquals("", FileUtils.stripExtension(""));
    assertEquals("hello", FileUtils.stripExtension("hello.txt"));
    assertEquals("hello", FileUtils.stripExtension("hello"));
    assertEquals("hel.lo", FileUtils.stripExtension("hel.lo.txt"));
    assertEquals("../filename", FileUtils.stripExtension("../filename.ext"));
  }

  @Test
  public void testGetExtension() {
    assertNull(FileUtils.getExtension(null));
    assertEquals("", FileUtils.getExtension(""));
    assertEquals("txt", FileUtils.getExtension("hello.txt"));
    assertEquals("", FileUtils.getExtension("hello"));
    assertEquals("txt", FileUtils.getExtension("hel.lo.txt"));
    assertEquals("ext", FileUtils.getExtension("../filename.ext"));
  }

  @Test
  public void testGetFileName() {
    assertNull(FileUtils.getFileName((String) null));
    assertEquals("", FileUtils.getFileName(""));
    assertEquals("hello.txt", FileUtils.getFileName("hello.txt"));
    assertEquals("hello", FileUtils.getFileName("hello"));
    assertEquals("hel.lo.txt", FileUtils.getFileName("hel.lo.txt"));
    assertEquals("filename.ext", FileUtils.getFileName("../filename.ext"));
    assertEquals("filename.ext", FileUtils.getFileName("/qsc/filename.ext"));

    assertNull(FileUtils.getFileName((Path) null));
    assertEquals("", FileUtils.getFileName(Path.of("")));
    assertEquals("hello.txt", FileUtils.getFileName(Path.of("hello.txt")));
    assertEquals("hello", FileUtils.getFileName(Path.of("hello")));
    assertEquals("hel.lo.txt", FileUtils.getFileName(Path.of("hel.lo.txt")));
    assertEquals("filename.ext", FileUtils.getFileName(Path.of("../filename.ext")));
    assertEquals("filename.ext", FileUtils.getFileName(Path.of("/qsc/filename.ext")));
  }

  @Test
  public void testIsChildPath() {
    Path parent = Path.of("/tmp/test");

    assertTrue(FileUtils.isChildPath(parent, parent.resolve("some")));
    assertTrue(FileUtils.isChildPath(parent, Path.of("some")));

    assertFalse(FileUtils.isChildPath(parent, parent));
    assertFalse(FileUtils.isChildPath(parent, Path.of("/test")));
    assertFalse(FileUtils.isChildPath(parent, Path.of("../../some")));

    Path cwd = Path.of(".");
    assertTrue(FileUtils.isChildPath(cwd, Path.of("some")));
    assertFalse(FileUtils.isChildPath(cwd, Path.of("../some")));
  }

  @Test
  void testResolveAsChild() {
    Path parent = Path.of("/tmp/test");
    Path child = parent.resolve("some");

    assertEquals(child, FileUtils.resolveAsChild(parent, "some"));
    assertEquals(child, FileUtils.resolveAsChild(parent, "some/"));
    assertEquals(child, FileUtils.resolveAsChild(parent, "./some"));
    assertEquals(child, FileUtils.resolveAsChild(parent, "./some/"));
    assertEquals(child, FileUtils.resolveAsChild(parent, "some/../some"));

    assertThrows(IllegalArgumentException.class, () -> FileUtils.resolveAsChild(parent, ""));
    assertThrows(IllegalArgumentException.class, () -> FileUtils.resolveAsChild(parent, "."));
    assertThrows(IllegalArgumentException.class, () -> FileUtils.resolveAsChild(parent, "/some"));
    assertThrows(IllegalArgumentException.class, () -> FileUtils.resolveAsChild(parent, "../some"));

    Path cwd = Path.of(".");
    assertEquals(Path.of("some"), FileUtils.resolveAsChild(cwd, "some"));
    assertThrows(IllegalArgumentException.class, () -> FileUtils.resolveAsChild(cwd, "../some"));
  }

  @Test
  void testResolveSiblingAsChild() {
    Path parent = Path.of("/tmp/test");
    Path file = parent.resolve("some");
    Path sibling = parent.resolve("sibling");

    assertEquals(sibling, FileUtils.resolveSiblingAsChild(file, "sibling"));
    assertEquals(sibling, FileUtils.resolveSiblingAsChild(file, "sibling/"));
    assertEquals(sibling, FileUtils.resolveSiblingAsChild(file, "./sibling"));
    assertEquals(sibling, FileUtils.resolveSiblingAsChild(file, "./sibling/"));
    assertEquals(sibling, FileUtils.resolveSiblingAsChild(file, "some/../sibling"));
    assertEquals(sibling, FileUtils.resolveSiblingAsChild(file, Path.of("sibling")));
    assertEquals(
        parent.resolve("dir/sub"), FileUtils.resolveSiblingAsChild(file, Path.of("dir", "sub")));

    assertThrows(IllegalArgumentException.class, () -> FileUtils.resolveSiblingAsChild(file, ""));
    assertThrows(IllegalArgumentException.class, () -> FileUtils.resolveSiblingAsChild(file, "."));
    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveSiblingAsChild(file, "/sibling"));
    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveSiblingAsChild(file, "../sibling"));
    Path root = Path.of("/");
    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveSiblingAsChild(root, "sibling"));

    Path relative = Path.of("some");
    assertEquals(
        Path.of("sibling").toAbsolutePath(), FileUtils.resolveSiblingAsChild(relative, "sibling"));
  }

  @Test
  void testResolveAsSingleChild() {
    Path parent = Path.of("/tmp/test");
    Path child = parent.resolve("some");

    assertEquals(child, FileUtils.resolveAsSingleChild(parent, "some"));
    assertEquals(child, FileUtils.resolveAsSingleChild(parent, "some/"));

    assertThrows(IllegalArgumentException.class, () -> FileUtils.resolveAsSingleChild(parent, ""));
    assertThrows(IllegalArgumentException.class, () -> FileUtils.resolveAsSingleChild(parent, "."));
    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveAsSingleChild(parent, "./some"));
    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveAsSingleChild(parent, "some/sub"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FileUtils.resolveAsSingleChild(parent, "some/../some"));
    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveAsSingleChild(parent, "/some"));
    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveAsSingleChild(parent, "../some"));
    Path root = Path.of("/");
    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveAsSingleChild(root, "/some"));
  }

  @Test
  void testResolveSiblingAsSingleChild() {
    Path parent = Path.of("/tmp/test");
    Path file = parent.resolve("some");
    Path sibling = parent.resolve("sibling");

    assertEquals(sibling, FileUtils.resolveSiblingAsSingleChild(file, "sibling"));
    assertEquals(sibling, FileUtils.resolveSiblingAsSingleChild(file, "sibling/"));

    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveSiblingAsSingleChild(file, ""));
    assertThrows(
        IllegalArgumentException.class, () -> FileUtils.resolveSiblingAsSingleChild(file, "."));
    assertThrows(
        IllegalArgumentException.class,
        () -> FileUtils.resolveSiblingAsSingleChild(file, "./sibling"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FileUtils.resolveSiblingAsSingleChild(file, "dir/sub"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FileUtils.resolveSiblingAsSingleChild(file, "some/../sibling"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FileUtils.resolveSiblingAsSingleChild(file, "/sibling"));
    assertThrows(
        IllegalArgumentException.class,
        () -> FileUtils.resolveSiblingAsSingleChild(file, "../sibling"));
  }

  @Test
  void testCopyFile(@TempDir Path tempDir) throws IOException {
    File source = new File(ResourceUtils.getResource("test.pdf").getFile());
    Path copiedSource = tempDir.resolve("source.pdf");
    Files.copy(source.toPath(), copiedSource);
    File destination = tempDir.resolve("destination.pdf").toFile();

    FileUtils.copyFile(copiedSource.toFile(), destination);

    assertNotOpenInProcFd(copiedSource);
    Files.delete(copiedSource);

    try (InputStream expected = Files.newInputStream(source.toPath());
        InputStream actual = Files.newInputStream(destination.toPath())) {
      assertTrue(IOUtils.contentEquals(expected, actual));
    }
  }

  @Test
  void testCopyPath(@TempDir Path tempDir) throws IOException {
    Path source = tempDir.resolve("source.txt");
    Path destination = tempDir.resolve("sub/destination.txt");
    Files.writeString(source, "short", StandardCharsets.UTF_8);

    FileUtils.copyPath(source, destination);

    assertNotOpenInProcFd(source);
    Files.delete(source);
    assertEquals("short", Files.readString(destination, StandardCharsets.UTF_8));
  }

  @Test
  void testWriteTruncatesExistingFile(@TempDir Path tempDir) throws IOException {
    Path target = tempDir.resolve("overwrite.txt");
    Files.writeString(target, "original longer content", StandardCharsets.UTF_8);

    try (InputStream in = new ByteArrayInputStream("short".getBytes(StandardCharsets.UTF_8))) {
      FileUtils.write(target, in, false);
    }

    assertEquals("short", Files.readString(target, StandardCharsets.UTF_8));
  }

  @Test
  void testWriteAppendCreatesAndAppends(@TempDir Path tempDir) throws IOException {
    Path target = tempDir.resolve("nested/append.txt");

    try (InputStream first = new ByteArrayInputStream("hello ".getBytes(StandardCharsets.UTF_8));
        InputStream second = new ByteArrayInputStream("world".getBytes(StandardCharsets.UTF_8))) {
      FileUtils.write(target, first, true);
      assertEquals("hello ", Files.readString(target, StandardCharsets.UTF_8));

      FileUtils.write(target, second, true);
      assertEquals("hello world", Files.readString(target, StandardCharsets.UTF_8));
    }
  }

  @Test
  void testWriteDoesNotCloseCallerStream(@TempDir Path tempDir) throws IOException {
    Path target = tempDir.resolve("contract.txt");
    AtomicBoolean closed = new AtomicBoolean(false);
    InputStream in =
        new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8)) {
          @Override
          public void close() throws IOException {
            closed.set(true);
            super.close();
          }
        };

    FileUtils.write(target, in);

    assertFalse(closed.get());
    assertEquals("data", Files.readString(target, StandardCharsets.UTF_8));
  }

  @Test
  void testCopySameFilePreservesContent(@TempDir Path tempDir) throws IOException {
    Path target = tempDir.resolve("same.txt");
    Files.writeString(target, "keep this content", StandardCharsets.UTF_8);

    FileUtils.copyFile(target.toFile(), target.toFile());
    assertEquals("keep this content", Files.readString(target, StandardCharsets.UTF_8));

    FileUtils.copyPath(target, target);
    assertEquals("keep this content", Files.readString(target, StandardCharsets.UTF_8));
  }

  @Test
  void testCopyDirectorySourceKeepsDestination(@TempDir Path tempDir) throws IOException {
    Path directory = Files.createDirectory(tempDir.resolve("directory"));
    Path target = tempDir.resolve("target.txt");
    Files.writeString(target, "keep this content", StandardCharsets.UTF_8);

    assertThrows(IOException.class, () -> FileUtils.copyPath(directory, target));
    assertEquals("keep this content", Files.readString(target, StandardCharsets.UTF_8));

    assertThrows(IOException.class, () -> FileUtils.copyFile(directory.toFile(), target.toFile()));
    assertEquals("keep this content", Files.readString(target, StandardCharsets.UTF_8));

    Path missing = tempDir.resolve("missing.txt");
    assertThrows(IOException.class, () -> FileUtils.copyPath(directory, missing));
    assertFalse(Files.exists(missing));
  }

  @Test
  void testCopyToDirectoryFails(@TempDir Path tempDir) throws IOException {
    Path source = tempDir.resolve("source.txt");
    Files.writeString(source, "data", StandardCharsets.UTF_8);
    Path directory = Files.createDirectory(tempDir.resolve("directory"));

    assertThrows(IOException.class, () -> FileUtils.copyPath(source, directory));
    assertTrue(Files.isDirectory(directory));
    assertNotOpenInProcFd(source);
  }

  // Linux-only FD check; Windows still fails Files.delete() on open handles.
  private static void assertNotOpenInProcFd(Path path) throws IOException {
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
