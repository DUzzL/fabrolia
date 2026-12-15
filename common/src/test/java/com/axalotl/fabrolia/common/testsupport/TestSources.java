package com.axalotl.fabrolia.common.testsupport;

import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shared source-text reader and text-slicing helpers for unit tests.
 */
public final class TestSources {

    private TestSources() {
    }

    /**
     * Walks up at most 6 parent directories from the working directory looking for
     * {@code src/main/java/com/axalotl/fabrolia/<relative>} or
     * {@code common/src/main/java/com/axalotl/fabrolia/<relative>}, throwing
     * {@link AssertionError} if not found.
     */
    public static String fabroliaSource(String relative) throws IOException {
        Path root = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && root != null; i++, root = root.getParent()) {
            Path direct = root.resolve("src/main/java/com/axalotl/fabrolia").resolve(relative);
            Path viaCommon = root.resolve("common/src/main/java/com/axalotl/fabrolia").resolve(relative);
            if (Files.isRegularFile(direct)) {
                return Files.readString(direct);
            }
            if (Files.isRegularFile(viaCommon)) {
                return Files.readString(viaCommon);
            }
        }
        throw new AssertionError("source tree not available");
    }

    /**
     * Walks up to the filesystem root looking for
     * {@code src/main/java/com/axalotl/fabrolia/<relative>} or
     * {@code common/src/main/java/com/axalotl/fabrolia/<relative>}, throwing
     * {@link IllegalStateException} if not found.
     */
    public static String fabroliaSourceOrThrow(String relative) throws IOException {
        Path root = Path.of("").toAbsolutePath();
        while (root != null) {
            Path direct = root.resolve("src/main/java/com/axalotl/fabrolia").resolve(relative);
            Path common = root.resolve("common/src/main/java/com/axalotl/fabrolia").resolve(relative);
            if (Files.isRegularFile(direct)) {
                return Files.readString(direct);
            }
            if (Files.isRegularFile(common)) {
                return Files.readString(common);
            }
            root = root.getParent();
        }
        throw new IllegalStateException("cannot locate source: " + relative);
    }

    /**
     * Walks up at most 6 parent directories looking for
     * {@code src/main/java/com/axalotl/fabrolia/<relative>} or
     * {@code common/src/main/java/com/axalotl/fabrolia/<relative>}, skipping via
     * {@link Assumptions#assumeTrue(boolean, String)} if not found.
     */
    public static String fabroliaSourceOrSkip(String relative) throws IOException {
        Path root = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && root != null; i++, root = root.getParent()) {
            Path direct = root.resolve("src/main/java/com/axalotl/fabrolia").resolve(relative);
            Path viaCommon = root.resolve("common/src/main/java/com/axalotl/fabrolia").resolve(relative);
            if (Files.isRegularFile(direct)) {
                return Files.readString(direct);
            }
            if (Files.isRegularFile(viaCommon)) {
                return Files.readString(viaCommon);
            }
        }
        Assumptions.assumeTrue(false, "source tree not available");
        throw new AssertionError("unreachable");
    }

    /**
     * Walks up at most 6 parent directories looking for {@code <relative>},
     * throwing {@link AssertionError} if not found.
     */
    public static String repoSource(String relative) throws IOException {
        Path root = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && root != null; i++, root = root.getParent()) {
            Path candidate = root.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                return Files.readString(candidate);
            }
        }
        throw new AssertionError("source tree not available");
    }

    /**
     * Walks up at most 6 parent directories looking for {@code <relative>},
     * skipping via {@link Assumptions#assumeTrue(boolean, String)} if not found.
     */
    public static String repoSourceOrSkip(String relative) throws IOException {
        Path root = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && root != null; i++, root = root.getParent()) {
            Path file = root.resolve(relative);
            if (Files.isRegularFile(file)) {
                return Files.readString(file);
            }
        }
        Assumptions.assumeTrue(false, relative + " not found");
        return "";
    }

    /**
     * Reads {@code src/main/java/com/axalotl/fabrolia/common/<relative>} directly
     * from the working directory.
     */
    public static String commonSource(String relative) throws IOException {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/" + relative));
    }

    /**
     * Reads {@code src/main/java/com/axalotl/fabrolia/common/regions/<file>} directly
     * from the working directory.
     */
    public static String commonRegionsSource(String file) throws IOException {
        return Files.readString(Path.of("src/main/java/com/axalotl/fabrolia/common/regions", file));
    }

    /**
     * Reads {@code src/main/java/com/axalotl/fabrolia/common/<relative>}, falling back
     * to {@code common/src/main/java/com/axalotl/fabrolia/common/<relative>} when
     * the direct directory does not exist.
     */
    public static String commonSourceWithFallback(String relative) throws IOException {
        Path root = Path.of("src/main/java/com/axalotl/fabrolia/common");
        if (!Files.isDirectory(root)) {
            root = Path.of("common").resolve(root);
        }
        return Files.readString(root.resolve(relative));
    }

    /**
     * Walks up to the filesystem root looking for {@code src/main/resources/<relative>}
     * or {@code common/src/main/resources/<relative>}, throwing {@link IllegalStateException}
     * if not found.
     */
    public static String resourceOrThrow(String relative) throws IOException {
        Path root = Path.of("").toAbsolutePath();
        while (root != null) {
            Path direct = root.resolve("src/main/resources").resolve(relative);
            Path common = root.resolve("common/src/main/resources").resolve(relative);
            if (Files.isRegularFile(direct)) {
                return Files.readString(direct);
            }
            if (Files.isRegularFile(common)) {
                return Files.readString(common);
            }
            root = root.getParent();
        }
        throw new IllegalStateException("cannot locate resource: " + relative);
    }

    /**
     * Walks up at most 6 parent directories looking for {@code <relative>} or
     * {@code common/<relative>} via {@link Files#exists}, returning {@code null} if not found.
     */
    public static Path findSource(String relative) {
        Path p = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++, p = p.getParent()) {
            Path direct = p.resolve(relative);
            if (Files.exists(direct)) {
                return direct;
            }
            Path viaCommon = p.resolve("common").resolve(relative);
            if (Files.exists(viaCommon)) {
                return viaCommon;
            }
        }
        return null;
    }

    /**
     * Walks up at most 6 parent directories looking for directory
     * {@code src/main/java/com/axalotl/fabrolia} or
     * {@code common/src/main/java/com/axalotl/fabrolia}, returning {@code null} if not found.
     */
    public static Path sourceRoot() {
        Path root = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 6 && root != null; i++, root = root.getParent()) {
            Path direct = root.resolve("src/main/java/com/axalotl/fabrolia");
            Path viaCommon = root.resolve("common/src/main/java/com/axalotl/fabrolia");
            if (Files.isDirectory(direct)) {
                return direct;
            }
            if (Files.isDirectory(viaCommon)) {
                return viaCommon;
            }
        }
        return null;
    }

    /**
     * Extracts the substring starting at {@code startNeedle} and ending at the first
     * {@code endNeedle} occurring at or after the end of {@code startNeedle}, asserting
     * both bounds exist.
     */
    public static String section(String text, String startNeedle, String endNeedle) {
        int start = text.indexOf(startNeedle);
        int end = text.indexOf(endNeedle, Math.max(0, start + startNeedle.length()));
        assertTrue(start >= 0 && end > start,
                () -> "source section not found: " + startNeedle + " .. " + endNeedle);
        return text.substring(start, end);
    }

    /**
     * Counts non-overlapping occurrences of {@code needle} in {@code text}.
     */
    public static int occurrences(String text, String needle) {
        int matches = 0;
        for (int at = 0; (at = text.indexOf(needle, at)) >= 0; at += needle.length()) {
            matches++;
        }
        return matches;
    }

    /**
     * Counts occurrences of {@code needle} in {@code text}, advancing by 1 character per match.
     */
    public static int overlappingOccurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) {
            count++;
        }
        return count;
    }
}
