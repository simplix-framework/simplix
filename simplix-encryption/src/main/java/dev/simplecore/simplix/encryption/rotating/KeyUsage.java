package dev.simplecore.simplix.encryption.rotating;

import java.util.List;
import java.util.Map;

/**
 * Rows, files or other data made with the keys of one purpose. The application registers one bean per target.
 *
 * <p>What a usage does not do right loses data:
 * <ul>
 *   <li>All data of a purpose has a usage registered, in every application and in every release that shares
 *       the key store. A key whose rows nobody counts is deleted once the deletion delay, a day by default, has
 *       passed after the next switch, and is lost for good after the recovery time.</li>
 *   <li>{@link #convert} writes a row only while it still holds the value that was read, as in
 *       {@code UPDATE ... SET column = <new value> WHERE id = <id> AND column = <old value>}. Otherwise it
 *       overwrites what a user has saved meanwhile.</li>
 *   <li>A value under a version that the operator has declared missing reads as empty and must not be written
 *       back: such a row stays as it is, for the case that the key is restored, and is reported as a
 *       {@link Failure}.</li>
 * </ul>
 *
 * <p>A usage must not depend on a bean that encrypts while it is created, since the first start of an
 * environment, which asks the usages before it makes a key, then fails with a circular reference.
 */
public interface KeyUsage {

    /**
     * A row that could not be converted.
     *
     * @param rowId  ID of the row
     * @param reason A code, never a value
     */
    record Failure(String rowId, String reason) {
    }

    /**
     * Result of one batch of a conversion.
     *
     * @param lastId    ID of the last row looked at; null when there are no more rows
     * @param converted Number of rows converted
     * @param failures  Rows that could not be converted
     */
    record Batch(String lastId, int converted, List<Failure> failures) {
    }

    /** @return the name of the data, such as a table */
    String name();

    /** @return the key purpose the data is made with */
    String purpose();

    /**
     * @return the number of rows per key version they name; a version no row names is left out. Rows
     *         that hold null or anything else in the place of a version are counted under that, and
     *         taken as rows of an {@code invalid} version
     */
    Map<String, Long> countByVersion();

    /**
     * Moves rows of a version numbered below {@code toVersion} to it, in the order of their IDs.
     * Called for purposes of rule {@link DataRule#CONVERT} only.
     *
     * @param toVersion Version to convert to
     * @param afterId   Rows after this ID; null to begin with the first
     * @param limit     Most rows to take
     * @throws UnsupportedOperationException for data of a purpose of rule {@link DataRule#KEEP}
     */
    Batch convert(String toVersion, String afterId, int limit);
}
