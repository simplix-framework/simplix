package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.rotating.KeyedHasher.KeyedHash;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyedHasherTest {

    private static final String PURPOSE = "member-hash";
    private static final String OTHER = "phone-hash";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final String TEXT = "Hi There";

    private final SettableClock clock = new SettableClock(START);
    private final InMemoryKeyStore store = new InMemoryKeyStore(clock);
    private final List<KeyRing> rings = new ArrayList<>();

    @AfterEach
    void tearDown() {
        rings.forEach(KeyRing::close);
    }

    @Test
    void hashIsFullHmacSha256InLowercaseHex() throws GeneralSecurityException {
        createKey(PURPOSE, "v1", bytes(32, 0x0b));
        store.createRecord(PURPOSE, VersionRecord.first());

        KeyedHash hash = hasher(PURPOSE).hash(PURPOSE, TEXT);

        assertThat(hash.value()).isEqualTo(hmac(bytes(32, 0x0b), TEXT)).hasSize(64);
        assertThat(hash.keyVersion()).isEqualTo("v1");
    }

    /** Test case 1 of RFC 4231. */
    @Test
    void hashMatchesThePublishedValueOfRfc4231() {
        createKey(PURPOSE, "v1", bytes(20, 0x0b));
        store.createRecord(PURPOSE, VersionRecord.first());

        assertThat(hasher(PURPOSE).hash(PURPOSE, TEXT).value())
                .isEqualTo("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7");
    }

    @Test
    void textIsHashedAsUtf8AsGiven() throws GeneralSecurityException {
        createKey(PURPOSE, "v1", bytes(32, 1));
        store.createRecord(PURPOSE, VersionRecord.first());
        // The same letter as one character and as a letter with a combining mark
        String text = "  J\u00fcrgen.Mu\u0308ller@Example.org ";

        assertThat(hasher(PURPOSE).hash(PURPOSE, text).value()).isEqualTo(hmac(bytes(32, 1), text));
    }

    @Test
    void hashUsesTheWriteVersion() throws GeneralSecurityException {
        Instant switchAt = START.plusSeconds(20);
        createKey(PURPOSE, "v1", bytes(32, 1));
        createKey(PURPOSE, "v2", bytes(32, 2));
        store.writeRecord(PURPOSE, new VersionRecord("v1", "v2", switchAt));
        KeyedHasher hasher = hasher(PURPOSE);

        clock.set(switchAt.minusMillis(1));
        assertThat(hasher.hash(PURPOSE, TEXT)).isEqualTo(new KeyedHash(hmac(bytes(32, 1), TEXT), "v1"));

        clock.set(switchAt);
        assertThat(hasher.hash(PURPOSE, TEXT)).isEqualTo(new KeyedHash(hmac(bytes(32, 2), TEXT), "v2"));
    }

    @Test
    void candidatesCoverEveryHeldVersion() throws GeneralSecurityException {
        createKey(PURPOSE, "v1", bytes(32, 1));
        createKey(PURPOSE, "v2", bytes(32, 2));
        createKey(PURPOSE, "v3", bytes(32, 3));
        store.writeRecord(PURPOSE, new VersionRecord("v2", "v3", START));

        assertThat(hasher(PURPOSE).candidates(PURPOSE, TEXT)).containsExactly(
                new KeyedHash(hmac(bytes(32, 1), TEXT), "v1"),
                new KeyedHash(hmac(bytes(32, 2), TEXT), "v2"),
                new KeyedHash(hmac(bytes(32, 3), TEXT), "v3"));
    }

    @Test
    void sameTextUnderTwoPurposesDiffers() {
        createKey(PURPOSE, "v1", bytes(32, 1));
        createKey(OTHER, "v1", bytes(32, 2));
        store.createRecord(PURPOSE, VersionRecord.first());
        store.createRecord(OTHER, VersionRecord.first());
        KeyedHasher hasher = hasher(PURPOSE, OTHER);

        assertThat(hasher.hash(PURPOSE, TEXT).value()).isNotEqualTo(hasher.hash(OTHER, TEXT).value());
    }

    @Test
    void unavailablePurposeThrows() {
        createKey(PURPOSE, "v1", bytes(32, 1));
        store.createRecord(PURPOSE, VersionRecord.first());
        store.fail(PURPOSE, new KeyStoreException("The store is unreachable"));
        KeyedHasher hasher = hasher(PURPOSE);

        assertThatThrownBy(() -> hasher.hash(PURPOSE, TEXT)).isInstanceOf(KeyUnavailableException.class);
        assertThatThrownBy(() -> hasher.candidates(PURPOSE, TEXT)).isInstanceOf(KeyUnavailableException.class);
    }

    @Test
    void nullOrEmptyTextGivesNullAndNoCandidates() {
        // Never polled, so asking the ring for a key would throw
        KeyedHasher hasher = new KeyedHasher(ring(PURPOSE));

        for (String text : Arrays.asList(null, "")) {
            assertThat(hasher.hash(PURPOSE, text)).isNull();
            assertThat(hasher.candidates(PURPOSE, text)).isEmpty();
        }
    }

    private KeyedHasher hasher(String... purposes) {
        KeyRing ring = ring(purposes);
        ring.poll();
        return new KeyedHasher(ring);
    }

    private KeyRing ring(String... purposes) {
        KeyRing ring = new KeyRing(store, List.of(purposes), KeyTimings.defaults(), clock, Map.of());
        rings.add(ring);
        return ring;
    }

    private void createKey(String purpose, String version, byte[] value) {
        store.createKey(purpose, version, value, DataRule.KEEP);
    }

    private static byte[] bytes(int length, int filler) {
        byte[] value = new byte[length];
        Arrays.fill(value, (byte) filler);
        return value;
    }

    private static String hmac(byte[] key, String text) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
    }
}
