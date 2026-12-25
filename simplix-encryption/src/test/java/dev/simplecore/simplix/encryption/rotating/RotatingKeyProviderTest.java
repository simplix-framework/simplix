package dev.simplecore.simplix.encryption.rotating;

import dev.simplecore.simplix.encryption.provider.VersionedKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RotatingKeyProviderTest {

    private static final String PURPOSE = "encryption";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private final SettableClock clock = new SettableClock(START);
    private final InMemoryKeyStore store = new InMemoryKeyStore(clock);
    private final KeyRing ring = new KeyRing(store, List.of(PURPOSE, "member-hash"), KeyTimings.defaults(), clock,
            Map.of(PURPOSE, Set.of("v1")));
    private final RotatingKeyProvider provider = new RotatingKeyProvider(ring);

    @AfterEach
    void closeRing() {
        ring.close();
    }

    @Test
    void theKeysAreThoseOfTheEncryptionPurpose() {
        store.createKey("member-hash", "v2", value(9), DataRule.KEEP);
        rotatedAt(START.plusSeconds(60));

        assertThat(provider.current()).isEqualTo(new VersionedKey("v2", provider.getKey("v2")));
        assertThat(provider.getCurrentVersion()).isEqualTo("v2");
        assertThat(provider.getCurrentKey().getEncoded()).isEqualTo(value(2));
        assertThat(provider.getKey("v3").getEncoded()).isEqualTo(value(3));

        clock.advance(KeyTimings.defaults().switchDelay());
        ring.poll();

        assertThat(provider.current().version()).isEqualTo("v3");
        assertThat(provider.getCurrentKey().getEncoded()).isEqualTo(value(3));
    }

    @Test
    void theErrorsOfTheRingArePassedOnAsTheyAre() {
        rotatedAt(START);

        assertThatThrownBy(() -> provider.getKey("v1")).isExactlyInstanceOf(KeyDeclaredMissingException.class);
        assertThatThrownBy(() -> provider.getKey("v9")).isExactlyInstanceOf(IllegalArgumentException.class);

        store.fail(PURPOSE, new KeyStoreException("The store is unreachable"));
        ring.poll();

        assertThatThrownBy(provider::current).isExactlyInstanceOf(KeyUnavailableException.class);
        assertThatThrownBy(provider::getCurrentKey).isExactlyInstanceOf(KeyUnavailableException.class);
        assertThatThrownBy(provider::getCurrentVersion).isExactlyInstanceOf(KeyUnavailableException.class);
        assertThatThrownBy(() -> provider.getKey("v2")).isExactlyInstanceOf(KeyUnavailableException.class);
    }

    @Test
    void rotateKeyNamesTheClassThatRotates() {
        assertThatThrownBy(provider::rotateKey)
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("KeyRotation");
    }

    @Test
    void theStateIsToldWithoutTheStoreAndWithoutAnError() {
        // Without a record current() would run the hook, which asks the store
        ring.onMissingRecord(purpose -> {
            throw new AssertionError("No key is made to tell the state");
        });
        ring.poll();
        store.clearCalls();

        assertThat(provider.isConfigured()).isTrue();
        assertThat(provider.getKeyStatistics()).isEqualTo(Map.of("provider", "RotatingKeyProvider",
                "currentVersion", "none", "configured", true, "available", false));
        assertThat(store.calls()).isEmpty();

        rotatedAt(START.plusSeconds(60));
        assertThat(provider.getKeyStatistics()).containsEntry("currentVersion", "v2").containsEntry("available", true);

        store.fail(PURPOSE, new KeyStoreException("The store is unreachable"));
        ring.poll();

        assertThat(provider.isConfigured()).isTrue();
        assertThat(provider.getKeyStatistics()).containsEntry("currentVersion", "v2").containsEntry("available", false);
    }

    /** Keys v2 and v3, with a switch from the one to the other; v1 is declared missing. */
    private void rotatedAt(Instant switchAt) {
        store.createKey(PURPOSE, "v2", value(2), DataRule.CONVERT);
        store.createKey(PURPOSE, "v3", value(3), DataRule.CONVERT);
        store.writeRecord(PURPOSE, new VersionRecord("v2", "v3", switchAt));
        ring.poll();
    }

    private static byte[] value(int number) {
        byte[] value = new byte[32];
        Arrays.fill(value, (byte) number);
        return value;
    }
}
