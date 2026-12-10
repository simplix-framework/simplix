package dev.simplecore.simplix.file.infrastructure.upload;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Decides the storage directory of a file from its MIME type.
 * <p>
 * The built-in rules send {@code image/*} to {@code images} and {@code video/*} to
 * {@code videos}; every other type, and a missing one, goes to {@value #FALLBACK_DIRECTORY}.
 * An application adds rules under {@code simplix.file.directories}, where the key is the
 * directory name and the value is a list of MIME values. A MIME value is either an exact type
 * ({@code application/pdf}) or a range of the form {@code type/*}. A rule whose name is
 * {@code images} or {@code videos} replaces the built-in rule of that name.
 * <p>
 * An exact type wins over a range, so {@code documents: [image/svg+xml]} sends SVG files to
 * {@code documents} while other images stay in {@code images}. The same MIME value under two
 * directories is refused when the resolver is created, which stops the application from
 * starting.
 */
public class FileDirectoryResolver {

    /**
     * Directory of a file that no rule matches.
     */
    public static final String FALLBACK_DIRECTORY = "files";

    private static final String RANGE_SUFFIX = "/*";

    private final Map<String, String> directoryByExactType = new LinkedHashMap<>();
    private final Map<String, String> directoryByRange = new LinkedHashMap<>();

    /**
     * @param custom the application's rules, directory name to MIME values; null or empty for
     *               the built-in rules alone
     * @throws IllegalStateException when a directory name is empty or contains {@code ..}, a
     *                               MIME value is malformed, or one MIME value is listed under
     *                               two directories
     */
    public FileDirectoryResolver(Map<String, List<String>> custom) {
        Map<String, List<String>> rules = new LinkedHashMap<>();
        rules.put("images", List.of("image/*"));
        rules.put("videos", List.of("video/*"));

        Map<String, String> keyByDirectory = new LinkedHashMap<>();
        if (custom != null) {
            custom.forEach((key, mimeValues) -> {
                String directory = normalizeDirectory(key);
                String earlierKey = keyByDirectory.put(directory, key);
                if (earlierKey != null) {
                    throw new IllegalStateException("simplix.file.directories: the keys '" + earlierKey
                        + "' and '" + key + "' name the same directory '" + directory + "'");
                }
                rules.put(directory, mimeValues == null ? List.of() : mimeValues);
            });
        }

        rules.forEach((directory, mimeValues) -> mimeValues.forEach(value -> register(directory, value)));
    }

    /**
     * Returns the directory for a MIME type.
     * <p>
     * The comparison ignores case, surrounding whitespace and parameters such as
     * {@code ; charset=utf-8}.
     *
     * @param mimeType MIME type of the content to store; may be null or empty
     * @return the directory of the matching rule, or {@value #FALLBACK_DIRECTORY}
     */
    public String resolve(String mimeType) {
        if (mimeType == null) {
            return FALLBACK_DIRECTORY;
        }
        int parameters = mimeType.indexOf(';');
        String type = (parameters == -1 ? mimeType : mimeType.substring(0, parameters))
            .trim().toLowerCase(Locale.ROOT);

        String exact = directoryByExactType.get(type);
        if (exact != null) {
            return exact;
        }
        int slash = type.indexOf('/');
        if (slash > 0) {
            String range = directoryByRange.get(type.substring(0, slash) + RANGE_SUFFIX);
            if (range != null) {
                return range;
            }
        }
        return FALLBACK_DIRECTORY;
    }

    private void register(String directory, String value) {
        String mimeValue = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        boolean range = mimeValue.endsWith(RANGE_SUFFIX);
        String type = range ? mimeValue.substring(0, mimeValue.length() - RANGE_SUFFIX.length()) : mimeValue;
        if (range ? !isToken(type) : !isExactType(type)) {
            throw new IllegalStateException("simplix.file.directories: '" + value + "' under '" + directory
                + "' is not a MIME value; write an exact type such as application/pdf"
                + " or a range such as image/*");
        }

        String other = (range ? directoryByRange : directoryByExactType).putIfAbsent(mimeValue, directory);
        if (other != null) {
            throw new IllegalStateException("simplix.file.directories: '" + mimeValue
                + "' is listed under both '" + other + "' and '" + directory + "'");
        }
    }

    private static String normalizeDirectory(String key) {
        String directory = key == null ? "" : key.trim();
        while (directory.startsWith("/")) {
            directory = directory.substring(1);
        }
        while (directory.endsWith("/")) {
            directory = directory.substring(0, directory.length() - 1);
        }
        if (directory.isEmpty() || directory.contains("..")) {
            throw new IllegalStateException("simplix.file.directories: '" + key
                + "' is not a directory name; it must not be empty or contain '..'");
        }
        return directory;
    }

    private static boolean isExactType(String type) {
        int slash = type.indexOf('/');
        return slash > 0
            && isToken(type.substring(0, slash))
            && isToken(type.substring(slash + 1));
    }

    private static boolean isToken(String part) {
        if (part.isEmpty()) {
            return false;
        }
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c == '/' || c == '*' || c == ';' || Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }
}
