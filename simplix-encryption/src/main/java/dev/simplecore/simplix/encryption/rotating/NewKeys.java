package dev.simplecore.simplix.encryption.rotating;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Numbers and makes the keys that follow the ones there are. */
final class NewKeys {

    private static final int KEY_BYTES = 32;

    /** What has become of a key to be made. */
    enum Result {

        /** Stored, and read back as it was written. */
        MADE,

        /** Another one stored a key of this version first. */
        NAME_TAKEN,

        /** Stored, but what the store gives back is something else. */
        READS_BACK_DIFFERENTLY
    }

    private NewKeys() {
    }

    /**
     * The version above every key in the store, above the versions of the record, whose keys may be
     * lost, and above {@code named}.
     *
     * @param named Versions named elsewhere; what is no version takes no part
     */
    static String nextVersion(KeyStore store, String purpose, VersionRecord record, Collection<String> named) {
        List<String> taken = new ArrayList<>(store.listVersions(purpose));
        taken.add(record.current());
        if (record.previous() != null) {
            taken.add(record.previous());
        }
        named.stream().filter(version -> VersionRecord.VERSION.matcher(version).matches()).forEach(taken::add);
        String highest = taken.stream().max(VersionRecord.BY_NUMBER).orElseThrow();
        return "v" + new BigInteger(highest.substring(1)).add(BigInteger.ONE);
    }

    /** Stores a new key and compares what the store gives back, before anything names it. */
    static Result create(KeyStore store, SecureRandom random, String purpose, String version, DataRule rule) {
        byte[] value = new byte[KEY_BYTES];
        random.nextBytes(value);
        if (!store.createKey(purpose, version, value, rule)) {
            return Result.NAME_TAKEN;
        }
        boolean same = store.readKey(purpose, version)
                .map(stored -> MessageDigest.isEqual(value, stored.value()))
                .orElse(false);
        return same ? Result.MADE : Result.READS_BACK_DIFFERENTLY;
    }
}
