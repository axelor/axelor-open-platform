/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.file;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.axelor.JpaTest;
import com.axelor.JpaTestModule;
import com.axelor.TestingHelpers;
import com.axelor.app.AppSettings;
import com.axelor.app.AvailableAppSettings;
import com.axelor.common.FileUtils;
import com.axelor.common.ResourceUtils;
import com.axelor.file.store.s3.S3Cache;
import com.axelor.file.temp.TempFiles;
import com.axelor.test.GuiceModules;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@GuiceModules({S3CacheTest.S3CacheTestModule.class})
public class S3CacheTest extends JpaTest {

  public static class S3CacheTestModule extends JpaTestModule {
    @Override
    protected void configure() {
      resetAllSettings();
      Map<String, String> props = AppSettings.get().getInternalProperties();
      props.put(AvailableAppSettings.DATA_OBJECT_STORAGE_CACHE_ENABLED, "true");
      props.put(AvailableAppSettings.DATA_OBJECT_STORAGE_CACHE_MAX_ENTRIES, "2");
      props.put(AvailableAppSettings.DATA_OBJECT_STORAGE_CACHE_CLEAN_FREQUENCY, "5");
      props.put(AvailableAppSettings.DATA_OBJECT_STORAGE_CACHE_TIME_TO_LIVE, "5");
      super.configure();
    }
  }

  protected static void resetAllSettings() {
    TestingHelpers.resetSettings();
    resetS3Cache();
  }

  protected static void resetS3Cache() {
    try {
      Field instance = S3Cache.class.getDeclaredField("instance");
      instance.setAccessible(true);
      instance.set(null, null);
    } catch (Exception e) {
      throw new RuntimeException();
    }
  }

  @AfterAll
  public static void clear() {
    resetAllSettings();
  }

  @BeforeEach
  public void beforeEach() {
    resetS3Cache();
  }

  protected File getTestFile(String name) throws IOException {
    File file = TempFiles.createTempFile().toFile();
    try (InputStream inputStream =
        ResourceUtils.getResource("com/axelor/files/" + name).openStream()) {
      FileUtils.write(file, inputStream);
    }
    return file;
  }

  protected Path getCacheFile(String name) {
    return Path.of(TempFiles.getRootTempPath().toString(), "s3_cache").resolve(name);
  }

  @Test
  public void addFileTest() throws IOException {
    S3Cache cache = S3Cache.getInstance();
    File file = getTestFile("Logo_Axelor.png");
    cache.put(file, "LogoAxelor.png");
    cache.put(file, "LogoAxelor2.png");

    assertEquals(2, cache.size());

    assertNotNull(cache.get("LogoAxelor.png"));
    assertTrue(Files.exists(getCacheFile("LogoAxelor.png")));
    assertNotNull(cache.get("LogoAxelor2.png"));
    assertTrue(Files.exists(getCacheFile("LogoAxelor2.png")));
  }

  @Test
  public void checkMaxEntriesTest() throws IOException {
    S3Cache cache = S3Cache.getInstance();
    File file = getTestFile("Logo_Axelor.png");
    cache.put(file, "LogoAxelor.png");
    cache.put(file, "LogoAxelor2.png");
    cache.put(file, "LogoAxelor3.png");

    assertEquals(2, cache.size());

    // last used should be evicted and file deleted
    assertNull(cache.get("LogoAxelor.png"));
    assertFalse(Files.exists(getCacheFile("LogoAxelor.png")));
  }

  @Test
  public void checkTTLTest() throws IOException, InterruptedException {
    S3Cache cache = S3Cache.getInstance();
    File file = getTestFile("Logo_Axelor.png");
    cache.put(file, "LogoAxelor.png");

    assertEquals(1, cache.size());

    Thread.sleep(TimeUnit.SECONDS.toMillis(6));

    // file should be expired
    assertNull(cache.get("LogoAxelor.png"));
    assertTrue(cache.isEmpty());
    assertFalse(Files.exists(getCacheFile("LogoAxelor.png")));
  }

  @Test
  public void checkCacheCleanupTest() throws IOException, InterruptedException {
    S3Cache cache = S3Cache.getInstance();
    File file = getTestFile("Logo_Axelor.png");
    cache.put(file, "LogoAxelor.png");

    for (int i = 0; i < 5; i++) {
      cache.get("LogoAxelor.png");
    }

    assertEquals(1, cache.size());

    Thread.sleep(TimeUnit.SECONDS.toMillis(6));

    // file should be expired
    assertNull(cache.get("LogoAxelor.png"));
    assertTrue(cache.isEmpty());
    assertFalse(Files.exists(getCacheFile("LogoAxelor.png")));
  }

  @Test
  public void checkCacheClearTest() throws IOException {
    S3Cache cache = S3Cache.getInstance();
    File file = getTestFile("Logo_Axelor.png");
    cache.put(file, "LogoAxelor.png");
    cache.put(file, "LogoAxelor2.png");
    cache.put(file, "LogoAxelor3.png");

    assertEquals(2, cache.size());
    cache.clear();
    assertTrue(cache.isEmpty());
  }

  @Test
  void putClosesSourceAndTruncatesOnOverwrite(@TempDir Path tempDir) throws IOException {
    S3Cache cache = S3Cache.getInstance();
    Path longer = tempDir.resolve("longer.txt");
    Path shorter = tempDir.resolve("shorter.txt");
    Files.writeString(longer, "the long previous content", StandardCharsets.UTF_8);
    Files.writeString(shorter, "tiny", StandardCharsets.UTF_8);

    cache.put(longer.toFile(), "overwrite.txt");
    assertEquals(
        "the long previous content",
        Files.readString(getCacheFile("overwrite.txt"), StandardCharsets.UTF_8));
    assertNotOpenInProcFd(longer);
    Files.delete(longer);

    cache.put(shorter.toFile(), "overwrite.txt");
    assertEquals("tiny", Files.readString(getCacheFile("overwrite.txt"), StandardCharsets.UTF_8));
    assertNotOpenInProcFd(shorter);
    Files.delete(shorter);

    assertTrue(cache.remove("overwrite.txt"));
    assertFalse(Files.exists(getCacheFile("overwrite.txt")));
  }

  /**
   * A file that is already cached can be put again while a reader is still reading it: two requests
   * miss the cache for the same file, the first one starts reading its cached copy, then the second
   * one puts the file again.
   *
   * <p>The reader must still get the complete content. If {@code put} rewrote the cached file in
   * place, the file would be emptied under the reader, which would stop after the bytes it had
   * already read.
   *
   * <p>The test reproduces this in a single thread: it opens a reader on the cached file and reads
   * the first bytes, then calls {@code put} with a source stream that reads the rest of the reader
   * the first time {@code put} asks it for data. At that point, {@code put} has already opened the
   * file it writes to.
   */
  @Test
  void putKeepsContentForOpenReader() throws IOException {
    S3Cache cache = S3Cache.getInstance();
    byte[] content = "the cached content\n".repeat(1000).getBytes(StandardCharsets.UTF_8);
    cache.put(new ByteArrayInputStream(content), "reader.txt");

    try (InputStream reader = Files.newInputStream(getCacheFile("reader.txt"))) {
      ByteArrayOutputStream read = new ByteArrayOutputStream();
      read.write(reader.readNBytes(10));

      // Second put of the same file: its source reads the rest of the open reader as soon as put
      // asks for data, that is once put has opened the file it writes to.
      InputStream source =
          new InputStream() {
            private final InputStream delegate = new ByteArrayInputStream(content);
            private boolean readerDrained;

            @Override
            public int read() throws IOException {
              byte[] single = new byte[1];
              return read(single, 0, 1) == -1 ? -1 : single[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
              if (!readerDrained) {
                readerDrained = true;
                reader.transferTo(read);
              }
              return delegate.read(b, off, len);
            }
          };
      cache.put(source, "reader.txt");

      assertArrayEquals(content, read.toByteArray());
    }

    assertArrayEquals(content, Files.readAllBytes(getCacheFile("reader.txt")));
    assertTrue(cache.remove("reader.txt"));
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

  @Test
  public void checkRemoveTest() throws IOException {
    S3Cache cache = S3Cache.getInstance();
    File file = getTestFile("Logo_Axelor.png");
    cache.put(file, "LogoAxelor.png");
    cache.get("LogoAxelor.png");
    assertEquals(1, cache.size());
    cache.remove("LogoAxelor.png");
    assertEquals(0, cache.size());
  }
}
