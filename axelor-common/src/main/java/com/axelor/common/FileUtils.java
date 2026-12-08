/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.common;

import static java.nio.file.FileVisitOption.FOLLOW_LINKS;
import static java.nio.file.FileVisitResult.CONTINUE;
import static java.nio.file.StandardCopyOption.COPY_ATTRIBUTES;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.EnumSet;
import java.util.Objects;

/** This class provides some helper methods to deal with files. */
public final class FileUtils {

  /**
   * Get a file from the given path elements.
   *
   * @param first the first path element
   * @param more the additional path elements
   * @return the file
   */
  public static File getFile(String first, String... more) {
    Objects.requireNonNull(first, "first element must not be null");
    File file = new File(first);
    if (more != null) {
      for (String name : more) {
        file = new File(file, name);
      }
    }
    return file;
  }

  /**
   * Get a file from the given path elements.
   *
   * @param directory the parent directory
   * @param next next path element
   * @param more additional path elements
   * @return the file
   */
  public static File getFile(File directory, String next, String... more) {
    Objects.requireNonNull(directory, "directory must not be null");
    Objects.requireNonNull(next, "next element must not be null");
    File file = new File(directory, next);
    if (more != null) {
      for (String name : more) {
        file = new File(file, name);
      }
    }
    return file;
  }

  /**
   * Copy the source directory to the target directory.
   *
   * @param source the source directory
   * @param target the target directory
   * @throws IOException if IO error occurs during copying
   */
  public static void copyDirectory(File source, File target) throws IOException {
    copyDirectory(source.toPath(), target.toPath());
  }

  /**
   * Copy the source directory to the target directory.
   *
   * @param source the source directory
   * @param target the target directory
   * @throws IOException if IO error occurs during copying
   */
  public static void copyDirectory(Path source, Path target) throws IOException {
    if (!Files.isDirectory(source)) {
      throw new IOException("Invalid source directory: " + source);
    }
    if (Files.exists(target) && !Files.isDirectory(target)) {
      throw new IOException("Invalid target directory: " + target);
    }
    if (!Files.exists(target)) {
      Files.createDirectories(target);
    }
    final DirCopier copier = new DirCopier(source, target);
    final EnumSet<FileVisitOption> opts = EnumSet.of(FOLLOW_LINKS);
    Files.walkFileTree(source, opts, Integer.MAX_VALUE, copier);
  }

  /**
   * Delete the given directory recursively.
   *
   * @param directory the directory to delete
   * @throws IOException in case deletion is unsuccessful
   */
  public static void deleteDirectory(File directory) throws IOException {
    deleteDirectory(directory.toPath());
  }

  /**
   * Delete the given directory recursively.
   *
   * @param directory the directory to delete
   * @throws IOException in case deletion is unsuccessful
   */
  public static void deleteDirectory(Path directory) throws IOException {
    if (!Files.isDirectory(directory)) {
      throw new IOException("Invalid directory: " + directory);
    }
    final DirCleaner cleaner = new DirCleaner();
    final EnumSet<FileVisitOption> opts = EnumSet.of(FOLLOW_LINKS);
    Files.walkFileTree(directory, opts, Integer.MAX_VALUE, cleaner);
  }

  static class DirCopier extends SimpleFileVisitor<Path> {

    private final Path source;
    private final Path target;

    DirCopier(Path source, Path target) {
      this.source = source;
      this.target = target;
    }

    @Override
    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
      final Path dest = target.resolve(source.relativize(file));
      Files.copy(file, dest, COPY_ATTRIBUTES, REPLACE_EXISTING);
      return CONTINUE;
    }

    @Override
    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
        throws IOException {
      Path dest = target.resolve(source.relativize(dir));
      try {
        Files.copy(dir, dest, COPY_ATTRIBUTES);
      } catch (FileAlreadyExistsException e) {
      }
      return CONTINUE;
    }

    @Override
    public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
      if (exc == null) {
        Path dest = target.resolve(source.relativize(dir));
        try {
          FileTime time = Files.getLastModifiedTime(dir);
          Files.setLastModifiedTime(dest, time);
        } catch (IOException e) {
        }
      }
      return CONTINUE;
    }
  }

  static class DirCleaner extends SimpleFileVisitor<Path> {

    @Override
    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
      Files.delete(file);
      return CONTINUE;
    }

    @Override
    public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
      Files.delete(dir);
      return CONTINUE;
    }
  }

  private static final char ILLEGAL_FILENAME_CHARS_REPLACE = '-';
  private static final Character[] INVALID_FILENAME_CHARS = {
    '?', '[', ']', '/', '\\', '=', '<', '>', ':', ';', ',', '\'',
    '"', '&', '$', '#', '*', '(', ')', '|', '~', '`', '!', '{',
    '}', '%', '+', '’', '«', '»', '”', '“', 0x7F, '\n', '\r', '\t'
  };

  /**
   * Sanitizes a filename, replacing with dash
   *
   * <ul>
   *   <li>Removes special characters that are illegal in filenames on certain operating systems
   *   <li>Replaces spaces and consecutive underscore with a single dash
   *   <li>Trims dot, dash and underscore from beginning and end of filename (with and without the
   *       extension part)
   * </ul>
   *
   * @param originalFileName The filename to be sanitized
   * @return string The sanitized filename
   */
  public static String safeFileName(String originalFileName) {
    if (StringUtils.isEmpty(originalFileName)) {
      return originalFileName;
    }
    // trim
    String fileName = originalFileName.trim();
    // unaccent
    fileName = StringUtils.stripAccent(fileName);
    // replace illegal and space
    char[] chars = fileName.toCharArray();
    for (int i = 0; i < chars.length; i++) {
      char c = chars[i];
      if (c == '\u0020') {
        chars[i] = ILLEGAL_FILENAME_CHARS_REPLACE;
        continue;
      }
      for (char illegal : INVALID_FILENAME_CHARS) {
        if (c == illegal) {
          chars[i] = ILLEGAL_FILENAME_CHARS_REPLACE;
          break;
        }
      }
    }
    fileName = new String(chars);
    // consecutive underscore
    fileName =
        fileName.replaceAll(
            "(" + ILLEGAL_FILENAME_CHARS_REPLACE + ")+",
            String.valueOf(ILLEGAL_FILENAME_CHARS_REPLACE));
    // leading and trailing dot/dash/underscore
    fileName = fileName.replaceAll("(?:^[-_.]+)|(?:[-_.]+$)", "");
    // leading and trailing dot/dash/underscore on file name only (without extension)
    if (fileName.indexOf('.') > 0) {
      String extension = getExtension(fileName);
      String fileNameWithoutExtension =
          stripExtension(fileName).replaceAll("(?:^[-_.]+)|(?:[-_.]+$)", "");
      fileName = fileNameWithoutExtension + "." + extension;
    }
    // end
    return fileName;
  }

  /**
   * Gets the extension part of the given fileName
   *
   * <p>It returns the extension of the fileName after the last dot
   *
   * @param fileName the fileName to retrieve the extension of
   * @return the extension of the file or an empty string is not found or null if the given filename
   *     is null
   */
  public static String getExtension(String fileName) {
    if (fileName == null) {
      return null;
    }

    int pos = fileName.lastIndexOf('.');

    if (pos > 0) {
      return fileName.substring(pos + 1);
    }

    return "";
  }

  /**
   * Strip the extension part of the given fileName
   *
   * <p>It returns the name of file before the last dot
   *
   * @param fileName the fileName to strip the extension
   * @return the file name
   */
  public static String stripExtension(String fileName) {
    if (fileName == null) {
      return null;
    }

    int pos = fileName.lastIndexOf('.');

    if (pos > 0) {
      return fileName.substring(0, pos);
    }

    return fileName;
  }

  /**
   * Return the name of the file
   *
   * @param filePath the file path
   * @return name of the file
   */
  public static String getFileName(String filePath) {
    if (filePath == null) {
      return null;
    }

    return getFileName(Path.of(filePath));
  }

  /**
   * Return the name of the file
   *
   * @param filePath the file path
   * @return name of the file
   */
  public static String getFileName(Path filePath) {
    if (filePath == null) {
      return null;
    }

    return filePath.getFileName().toString();
  }

  /**
   * Copy the contents of the given source file to the given destination file.
   *
   * @param source the source file to copy from
   * @param destination the destination file to copy to
   * @throws IOException in case of I/O errors
   */
  public static void copyFile(File source, File destination) throws IOException {
    copyPath(source.toPath(), destination.toPath());
  }

  /**
   * Copy the contents of the given source path to the given destination path.
   *
   * @param source the source path to copy from
   * @param destination the destination path to copy to
   * @throws IOException in case of I/O errors, or if the source or the destination is a directory
   */
  public static void copyPath(Path source, Path destination) throws IOException {
    if (!Files.exists(source)) {
      return;
    }

    if (Files.isDirectory(source)) {
      throw new FileSystemException(source.toString(), null, "Is a directory");
    }
    if (Files.isDirectory(destination)) {
      throw new FileSystemException(destination.toString(), null, "Is a directory");
    }

    // write() truncates the destination, which would empty the source before reading it
    if (Files.exists(destination) && Files.isSameFile(source, destination)) {
      return;
    }

    try (InputStream in = Files.newInputStream(source)) {
      write(destination, in);
    }
  }

  private static final int BUFFER_SIZE = 4096;

  /**
   * Copy the contents of the given InputStream to the given File.
   *
   * @param file the file to copy to
   * @param inputStream the inputStream to copy from
   * @throws IOException in case of I/O errors
   */
  public static void write(File file, InputStream inputStream) throws IOException {
    write(file, inputStream, false);
  }

  /**
   * Copy the contents of the given InputStream to the given File.
   *
   * @param file the file to copy to
   * @param inputStream the inputStream to copy from
   * @param append write to the end of the file rather than the beginning
   * @throws IOException in case of I/O errors
   */
  public static void write(File file, InputStream inputStream, boolean append) throws IOException {
    write(file.toPath(), inputStream, append);
  }

  /**
   * Copy the contents of the given InputStream to the given Path.
   *
   * @param path the path to copy to
   * @param inputStream the inputStream to copy from
   * @throws IOException in case of I/O errors
   */
  public static void write(Path path, InputStream inputStream) throws IOException {
    write(path, inputStream, false);
  }

  /**
   * Copy the contents of the given InputStream to the given Path.
   *
   * @param path the path to copy to
   * @param inputStream the inputStream to copy from
   * @param append write to the end of the file rather than the beginning
   * @throws IOException in case of I/O errors
   */
  public static void write(Path path, InputStream inputStream, boolean append) throws IOException {
    Path parent = path.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }

    StandardOpenOption writeMode =
        append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING;
    try (BufferedOutputStream bos =
        new BufferedOutputStream(
            Files.newOutputStream(path, StandardOpenOption.CREATE, writeMode))) {
      int read = 0;
      byte[] bytes = new byte[BUFFER_SIZE];
      while ((read = inputStream.read(bytes)) != -1) {
        bos.write(bytes, 0, read);
      }
      bos.flush();
    }
  }

  /**
   * Check if the candidate path is located inside the parent path
   *
   * @param parent the parent path
   * @param candidate the candidate path
   * @return true if the candidate path is located inside the parent path, otherwise false
   */
  public static boolean isChildPath(Path parent, Path candidate) {
    return resolveChild(parent, candidate) != null;
  }

  private static Path resolveChild(Path parent, Path child) {
    final Path normalizedParent = parent.toAbsolutePath().normalize();
    final Path normalizedChild = normalizedParent.resolve(child).normalize();
    if (normalizedChild.startsWith(normalizedParent) && !normalizedChild.equals(normalizedParent)) {
      return parent.isAbsolute() ? normalizedChild : parent.resolve(child).normalize();
    }
    return null;
  }

  /**
   * Safely resolve the given child path against the given parent path, ensuring that the resolved
   * path is located inside the parent path.
   *
   * @param parent the parent path
   * @param child the child path to resolve against the parent path
   * @return the resolved path
   * @throws IllegalArgumentException if the resolved path is not located inside the parent path
   */
  public static Path resolveAsChild(Path parent, Path child) {
    final Path resolved = resolveChild(parent, child);

    if (resolved == null) {
      throw new IllegalArgumentException("Invalid path: " + child + " is not a child of " + parent);
    }

    return resolved;
  }

  /**
   * Safely resolve the given child path against the given parent path, ensuring that the resolved
   * path is located inside the parent path.
   *
   * @param parent the parent path
   * @param child the child path to resolve against the parent path
   * @return the resolved path
   * @throws IllegalArgumentException if the resolved path is not located inside the parent path
   */
  public static Path resolveAsChild(Path parent, String child) {
    return resolveAsChild(parent, Path.of(child));
  }

  private static Path requireSingleSegment(Path path) {
    if (path.getNameCount() != 1 || path.isAbsolute() || path.toString().isEmpty()) {
      throw new IllegalArgumentException("Invalid path: " + path + " is not a single segment");
    }
    return path;
  }

  /**
   * Safely resolve the given child path against the given parent path, ensuring that the resolved
   * path is located inside the parent path and that the child path is a single segment.
   *
   * @param parent the parent path
   * @param child the child path to resolve against the parent path
   * @return the resolved path
   * @throws IllegalArgumentException if the resolved path is not located inside the parent path or
   *     if the child path is not a single segment
   */
  public static Path resolveAsSingleChild(Path parent, Path child) {
    return resolveAsChild(parent, requireSingleSegment(child));
  }

  /**
   * Safely resolve the given child path against the given parent path, ensuring that the resolved
   * path is located inside the parent path and that the child path is a single segment.
   *
   * @param parent the parent path
   * @param child the child path to resolve against the parent path
   * @return the resolved path
   * @throws IllegalArgumentException if the resolved path is not located inside the parent path or
   *     if the child path is not a single segment
   */
  public static Path resolveAsSingleChild(Path parent, String child) {
    return resolveAsSingleChild(parent, Path.of(child));
  }

  /**
   * Safely resolve the given sibling path against the parent of the given path, ensuring that the
   * resolved path is located inside that parent.
   *
   * @param path the path whose parent the sibling is resolved against
   * @param sibling the sibling path to resolve against the parent of the given path
   * @return the resolved path
   * @throws IllegalArgumentException if the resolved path is not located inside the parent of the
   *     given path or if the given path has no parent
   */
  public static Path resolveSiblingAsChild(Path path, Path sibling) {
    Path parentPath = path.toAbsolutePath().normalize().getParent();

    if (parentPath == null) {
      throw new IllegalArgumentException("Path has no parent: " + path);
    }

    return resolveAsChild(parentPath, sibling);
  }

  /**
   * Safely resolve the given sibling path against the parent of the given path, ensuring that the
   * resolved path is located inside that parent.
   *
   * @param path the path whose parent the sibling is resolved against
   * @param sibling the sibling path to resolve against the parent of the given path
   * @return the resolved path
   * @throws IllegalArgumentException if the resolved path is not located inside the parent of the
   *     given path or if the given path has no parent
   */
  public static Path resolveSiblingAsChild(Path path, String sibling) {
    return resolveSiblingAsChild(path, Path.of(sibling));
  }

  /**
   * Safely resolve the given sibling path against the parent of the given path, ensuring that the
   * resolved path is located inside that parent and that the sibling path is a single segment.
   *
   * @param path the path whose parent the sibling is resolved against
   * @param sibling the sibling path to resolve against the parent of the given path
   * @return the resolved path
   * @throws IllegalArgumentException if the resolved path is not located inside the parent of the
   *     given path or if the given path has no parent or if the sibling path is not a single
   *     segment
   */
  public static Path resolveSiblingAsSingleChild(Path path, Path sibling) {
    return resolveSiblingAsChild(path, requireSingleSegment(sibling));
  }

  /**
   * Safely resolve the given sibling path against the parent of the given path, ensuring that the
   * resolved path is located inside that parent and that the sibling path is a single segment.
   *
   * @param path the path whose parent the sibling is resolved against
   * @param sibling the sibling path to resolve against the parent of the given path
   * @return the resolved path
   * @throws IllegalArgumentException if the resolved path is not located inside the parent of the
   *     given path or if the given path has no parent or if the sibling path is not a single
   *     segment
   */
  public static Path resolveSiblingAsSingleChild(Path path, String sibling) {
    return resolveSiblingAsSingleChild(path, Path.of(sibling));
  }
}
