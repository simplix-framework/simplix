package dev.simplecore.simplix.auth.jwe.store;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("JweKeyStore default methods")
class JweKeyStoreTest {

    /**
     * Minimal implementation for testing default methods.
     */
    private static class TestJweKeyStore implements JweKeyStore {
        @Override
        public JweKeyData save(JweKeyData keyData) {
            return keyData;
        }

        @Override
        public Optional<JweKeyData> findByVersion(String version) {
            return Optional.empty();
        }

        @Override
        public Optional<JweKeyData> findCurrent() {
            return Optional.empty();
        }

        @Override
        public List<JweKeyData> findAll() {
            return List.of();
        }

        @Override
        public void deactivateAllExcept(String exceptVersion) {
        }
    }

    @Test
    @DisplayName("findExpired should return empty list by default")
    void findExpiredShouldReturnEmptyList() {
        JweKeyStore store = new TestJweKeyStore();
        assertThat(store.findExpired()).isEmpty();
    }

    @Test
    @DisplayName("deleteByVersion should return false by default")
    void deleteByVersionShouldReturnFalse() {
        JweKeyStore store = new TestJweKeyStore();
        assertThat(store.deleteByVersion("v1")).isFalse();
    }

    @Test
    @DisplayName("deleteExpired should return 0 when no expired keys")
    void deleteExpiredShouldReturnZero() {
        JweKeyStore store = new TestJweKeyStore();
        assertThat(store.deleteExpired()).isZero();
    }

    @Test
    @DisplayName("deleteExpired should iterate and delete expired keys")
    void deleteExpiredShouldIterateAndDelete() {
        JweKeyStore store = new JweKeyStore() {
            @Override
            public JweKeyData save(JweKeyData keyData) { return keyData; }
            @Override
            public Optional<JweKeyData> findByVersion(String version) { return Optional.empty(); }
            @Override
            public Optional<JweKeyData> findCurrent() { return Optional.empty(); }
            @Override
            public List<JweKeyData> findAll() { return List.of(); }
            @Override
            public void deactivateAllExcept(String exceptVersion) {}

            @Override
            public List<JweKeyData> findExpired() {
                return List.of(
                        JweKeyData.builder().version("v1").build(),
                        JweKeyData.builder().version("v2").build()
                );
            }

            @Override
            public boolean deleteByVersion(String version) {
                return "v1".equals(version); // Only v1 is successfully deleted
            }
        };

        int deleted = store.deleteExpired();
        assertThat(deleted).isEqualTo(1);
    }

    @Test
    @DisplayName("deleteExpired should count all successful deletions")
    void deleteExpiredShouldCountAllSuccessful() {
        JweKeyStore store = new JweKeyStore() {
            @Override
            public JweKeyData save(JweKeyData keyData) { return keyData; }
            @Override
            public Optional<JweKeyData> findByVersion(String version) { return Optional.empty(); }
            @Override
            public Optional<JweKeyData> findCurrent() { return Optional.empty(); }
            @Override
            public List<JweKeyData> findAll() { return List.of(); }
            @Override
            public void deactivateAllExcept(String exceptVersion) {}

            @Override
            public List<JweKeyData> findExpired() {
                return List.of(
                        JweKeyData.builder().version("v1").build(),
                        JweKeyData.builder().version("v2").build(),
                        JweKeyData.builder().version("v3").build()
                );
            }

            @Override
            public boolean deleteByVersion(String version) {
                return true; // All deleted
            }
        };

        int deleted = store.deleteExpired();
        assertThat(deleted).isEqualTo(3);
    }

    @Test
    @DisplayName("expireAt should save the key with the given expiry and nothing else changed")
    void expireAtShouldSetTheExpiry() {
        JweKeyStore store = new InMemoryJweKeyStore(Clock.systemUTC());
        JweKeyData key = JweKeyData.builder()
                .version("v1").encryptedPublicKey("pub").encryptedPrivateKey("priv")
                .createdAt(Instant.parse("2026-12-01T00:00:00Z")).initializationMarker("INITIAL")
                .build();
        store.save(key);
        Instant expiry = Instant.parse("2026-12-24T00:00:00Z");

        store.expireAt("v1", expiry);

        key.setExpiresAt(expiry);
        assertThat(store.findAll()).containsExactly(key);
    }

    @Test
    @DisplayName("expireAt should take the expiry off when given none")
    void expireAtShouldTakeTheExpiryOff() {
        JweKeyStore store = new InMemoryJweKeyStore(Clock.systemUTC());
        store.save(JweKeyData.builder().version("v1").active(true).expiresAt(Instant.now()).build());

        store.expireAt("v1", null);

        assertThat(store.findAll()).containsExactly(JweKeyData.builder().version("v1").active(true).build());
    }

    @Test
    @DisplayName("expireAt should change nothing for an unknown version")
    void expireAtShouldIgnoreAnUnknownVersion() {
        JweKeyStore store = new InMemoryJweKeyStore(Clock.systemUTC());

        store.expireAt("v1", Instant.now());

        assertThat(store.findAll()).isEmpty();
    }
}
