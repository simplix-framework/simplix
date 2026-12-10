package dev.simplecore.simplix.file.infrastructure.storage.impl;

import dev.simplecore.simplix.file.infrastructure.storage.StoredFileInfo;

import java.time.LocalDate;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The name and path a new object is stored under: {@code {directory}/{yyyy/MM/dd}/{uuid}.{ext}}.
 * <p>
 * Every storage implementation and the direct upload ticket build the key here, so an object
 * uploaded by either route lands in the same place.
 * <p>
 * The original name comes from the client, so only its extension reaches the key, and only when
 * it is a plain token of ASCII letters and digits. Any other extension, such as one that holds a
 * path separator or dots, is left out and the object is stored under the UUID alone.
 *
 * @param extension  extension of the original name in lower case, without dot; empty when the
 *                   name has none or its extension is not a plain token
 * @param storedName generated file name
 * @param storedPath path relative to the storage root
 */
record StoredKey(String extension, String storedName, String storedPath) {

    /** Longest extension a key carries. */
    static final int MAX_EXTENSION_LENGTH = 16;

    private static final Pattern PLAIN_EXTENSION = Pattern.compile("[a-z0-9]{1," + MAX_EXTENSION_LENGTH + "}");

    static StoredKey create(String directory, String originalName) {
        String extension = plainExtension(originalName);
        String storedName = UUID.randomUUID() + (extension.isEmpty() ? "" : "." + extension);
        LocalDate now = LocalDate.now();
        String datePath = String.format("%d/%02d/%02d", now.getYear(), now.getMonthValue(), now.getDayOfMonth());
        String fullDirectory = directory != null ? directory + "/" + datePath : datePath;
        return new StoredKey(extension, storedName, fullDirectory + "/" + storedName);
    }

    private static String plainExtension(String originalName) {
        String extension = StoredFileInfo.extractExtension(originalName);
        return PLAIN_EXTENSION.matcher(extension).matches() ? extension : "";
    }
}
