package dev.simplecore.simplix.auth.jwe.service;

import dev.simplecore.simplix.auth.jwe.SettableClock;
import dev.simplecore.simplix.auth.jwe.exception.JweKeyException;
import dev.simplecore.simplix.auth.jwe.provider.DatabaseJweKeyProvider;
import dev.simplecore.simplix.auth.jwe.store.InMemoryJweKeyStore;
import dev.simplecore.simplix.auth.jwe.store.JweKeyData;
import dev.simplecore.simplix.auth.jwe.store.JweKeyStore;
import dev.simplecore.simplix.auth.properties.SimpliXAuthProperties;
import dev.simplecore.simplix.auth.security.SimpliXJweTokenProvider;
import dev.simplecore.simplix.encryption.service.EncryptionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.security.KeyPair;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@DisplayName("JweKeyRotationService")
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class JweKeyRotationServiceTest {

    @Mock
    private JweKeyStore keyStore;

    @Mock
    private EncryptionService encryptionService;

    @Mock
    private DatabaseJweKeyProvider keyProvider;

    private JweKeyRotationService service;

    @BeforeEach
    void setUp() {
        service = new JweKeyRotationService(keyStore, encryptionService, keyProvider);
    }

    @Nested
    @DisplayName("rotateKey")
    class RotateKey {

        @Test
        @DisplayName("should generate new key pair and store it")
        void shouldGenerateAndStoreNewKey() {
            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted-data");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(Collections.emptyList());

            String version = service.rotateKey();

            assertThat(version).isNotNull();
            assertThat(version).startsWith("jwe-v");

            ArgumentCaptor<JweKeyData> captor = ArgumentCaptor.forClass(JweKeyData.class);
            verify(keyStore).save(captor.capture());
            JweKeyData saved = captor.getValue();

            assertThat(saved.isActive()).isTrue();
            assertThat(saved.getEncryptedPublicKey()).isEqualTo("encrypted-data");
            assertThat(saved.getEncryptedPrivateKey()).isEqualTo("encrypted-data");
            assertThat(saved.getExpiresAt()).isNull();

            verify(keyStore).deactivateAllExcept(version);
            verify(keyProvider).refresh();
        }

        @Test
        @DisplayName("should use rotation marker based on current active key")
        void shouldUseRotationMarkerBasedOnCurrentKey() {
            JweKeyData currentKey = JweKeyData.builder()
                    .version("old-v1")
                    .active(true)
                    .build();
            when(keyStore.findCurrent()).thenReturn(Optional.of(currentKey));

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);

            service.rotateKey();

            ArgumentCaptor<JweKeyData> captor = ArgumentCaptor.forClass(JweKeyData.class);
            verify(keyStore).save(captor.capture());
            assertThat(captor.getValue().getInitializationMarker()).isEqualTo("AFTER-old-v1");
        }

        @Test
        @DisplayName("should return null when unique constraint violation occurs")
        void shouldReturnNullOnUniqueConstraintViolation() {
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(Collections.emptyList());

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);
            anotherServerSavesFirst(new RuntimeException("unique constraint violation"));

            String result = service.rotateKey();

            assertThat(result).isNull();
            verify(keyProvider).refresh();
        }
    }

    @Nested
    @DisplayName("cleanupExpiredKeys")
    class CleanupExpiredKeys {

        @Test
        @DisplayName("should delete expired keys and refresh provider")
        void shouldDeleteExpiredKeys() {
            when(keyStore.deleteExpired()).thenReturn(3);

            int deleted = service.cleanupExpiredKeys();

            assertThat(deleted).isEqualTo(3);
            verify(keyProvider).refresh();
        }

        @Test
        @DisplayName("should not refresh provider when no keys deleted")
        void shouldNotRefreshWhenNoKeysDeleted() {
            when(keyStore.deleteExpired()).thenReturn(0);

            int deleted = service.cleanupExpiredKeys();

            assertThat(deleted).isZero();
            verify(keyProvider, never()).refresh();
        }

        @Test
        @DisplayName("should delete nothing when the active key cannot lose its expiry")
        void shouldDeleteNothingWhenTheActiveKeyKeepsItsExpiry() {
            when(keyStore.findAll()).thenReturn(List.of(
                    JweKeyData.builder().version("v1").active(true).expiresAt(Instant.EPOCH).build()));
            doThrow(new RuntimeException("DB error")).when(keyStore).expireAt("v1", null);

            assertThat(service.cleanupExpiredKeys()).isZero();

            verify(keyStore, never()).deleteExpired();
        }

        @Test
        @DisplayName("should handle cleanup exception gracefully")
        void shouldHandleCleanupException() {
            when(keyStore.deleteExpired()).thenThrow(new RuntimeException("DB error"));

            int deleted = service.cleanupExpiredKeys();

            assertThat(deleted).isZero();
        }
    }

    @Nested
    @DisplayName("initializeIfEmpty")
    class InitializeIfEmpty {

        @Test
        @DisplayName("should create initial key when store is empty")
        void shouldCreateInitialKeyWhenEmpty() {
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(Collections.emptyList());

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);

            boolean result = service.initializeIfEmpty();

            assertThat(result).isTrue();
            verify(keyStore).save(any());
        }

        @Test
        @DisplayName("should skip when keys already exist")
        void shouldSkipWhenKeysExist() {
            JweKeyData existing = JweKeyData.builder().version("v1").active(true).build();
            when(keyStore.findCurrent()).thenReturn(Optional.of(existing));

            boolean result = service.initializeIfEmpty();

            assertThat(result).isFalse();
            verify(keyStore, never()).save(any());
        }

        @Test
        @DisplayName("should return false when another server already initialized")
        void shouldReturnFalseWhenRaceConditionLost() {
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(Collections.emptyList());

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);
            anotherServerSavesFirst(new RuntimeException("unique constraint violation"));

            boolean result = service.initializeIfEmpty();

            assertThat(result).isFalse();
        }
    }

    @Nested
    @DisplayName("with auto cleanup enabled")
    class WithAutoCleanup {

        @BeforeEach
        void setUp() {
            service = new JweKeyRotationService(
                    keyStore, encryptionService, keyProvider,
                    2048, 604800, 86400, true);
        }

        @Test
        @DisplayName("should cleanup expired keys after the new key is stored and used")
        void shouldCleanupAfterRotation() {
            when(keyStore.deleteExpired()).thenReturn(2);
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(Collections.emptyList());

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);

            String version = service.rotateKey();

            InOrder order = inOrder(keyStore, keyProvider);
            order.verify(keyStore).save(any());
            order.verify(keyStore).deactivateAllExcept(version);
            order.verify(keyProvider).refresh();
            order.verify(keyStore).deleteExpired();
        }

        @Test
        @DisplayName("should delete nothing when another server has rotated")
        void shouldNotCleanupWhenAnotherServerHasRotated() {
            stubEncryption();
            anotherServerSavesFirst(new RuntimeException("unique constraint violation"));

            assertThat(service.rotateKey()).isNull();

            verify(keyStore, never()).deleteExpired();
        }
    }

    /** Has the store refuse the key to be saved, since it holds one with the same marker by then. */
    private void anotherServerSavesFirst(RuntimeException refusal) {
        doAnswer(save -> {
            JweKeyData refused = save.getArgument(0);
            when(keyStore.findAll()).thenReturn(List.of(JweKeyData.builder()
                    .version("of-another")
                    .active(true)
                    .initializationMarker(refused.getInitializationMarker())
                    .build()));
            throw refusal;
        }).when(keyStore).save(any());
    }

    private void stubEncryption() {
        when(encryptionService.encrypt(anyString()))
                .thenReturn(new EncryptionService.EncryptedData("encrypted", "v1"));
    }

    @Nested
    @DisplayName("life of a key")
    class LifeOfAKey {

        private static final int TOKEN_LIFETIME = 86400;
        private static final int BUFFER = 86400;
        private static final Duration RETENTION = Duration.ofDays(2);

        private final SettableClock clock = new SettableClock(Instant.parse("2026-12-20T02:00:00Z"));
        private JweKeyStore store;
        private DatabaseJweKeyProvider provider;

        @BeforeEach
        void setUp() {
            // The key material passes through unchanged
            lenient().when(encryptionService.encrypt(anyString())).thenAnswer(invocation ->
                    new EncryptionService.EncryptedData(invocation.getArgument(0), "v1"));
            lenient().when(encryptionService.decrypt(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
            use(new InMemoryJweKeyStore(clock));
        }

        private void use(JweKeyStore keyStore) {
            store = keyStore;
            provider = new DatabaseJweKeyProvider(store, encryptionService);
            service = new JweKeyRotationService(store, encryptionService, provider,
                    2048, TOKEN_LIFETIME, BUFFER, true, clock);
        }

        private JweKeyStore storeThatOnlyInserts() {
            return new InMemoryJweKeyStore(clock) {
                @Override
                public JweKeyData save(JweKeyData keyData) {
                    if (findByVersion(keyData.getVersion()).isPresent()) {
                        throw new IllegalStateException("duplicate key value violates unique constraint");
                    }
                    return super.save(keyData);
                }
            };
        }

        private DatabaseJweKeyProvider restartedProvider() {
            DatabaseJweKeyProvider restarted = new DatabaseJweKeyProvider(store, encryptionService);
            restarted.initialize();
            return restarted;
        }

        private void storeKey(String version, boolean active, Instant expiresAt) {
            store.save(JweKeyData.builder()
                    .version(version)
                    .active(active)
                    .createdAt(clock.instant().minus(Duration.ofDays(7)))
                    .expiresAt(expiresAt)
                    .build());
        }

        /** Stores the active key as earlier releases did, with an expiry counted from its creation, a week ago. */
        private String keyOfAWeekAgoStoredWithAnExpiry() {
            String version = service.rotateKey();
            store.expireAt(version, clock.instant().plus(RETENTION));
            clock.advance(Duration.ofDays(7));
            return version;
        }

        private SimpliXJweTokenProvider tokenProvider(DatabaseJweKeyProvider keys) {
            return new SimpliXJweTokenProvider(new SimpliXAuthProperties(), null, null, null, keys, null);
        }

        private Instant expiryOf(String version) {
            return store.findByVersion(version).orElseThrow().getExpiresAt();
        }

        @Test
        @DisplayName("should not delete the active key in a rotation a week later")
        void theActiveKeyIsNotDeletedByARotationAWeekLater() {
            String first = service.rotateKey();
            KeyPair firstKeyPair = provider.getKeyPair(first);
            clock.advance(Duration.ofDays(7));

            String second = service.rotateKey();

            // Tokens of the last day name the first key until they expire, after a restart too
            clock.advance(Duration.ofDays(1));
            service.cleanupExpiredKeys();
            DatabaseJweKeyProvider restarted = restartedProvider();
            assertThat(restarted.getCurrentVersion()).isEqualTo(second);
            assertThat(restarted.getAvailableVersions()).containsExactlyInAnyOrder(first, second);
            assertThat(restarted.getKeyPair(first).getPrivate()).isEqualTo(firstKeyPair.getPrivate());
        }

        @Test
        @DisplayName("should keep a replaced key for the token lifetime and the buffer")
        void aReplacedKeyIsKeptForTheTokenLifetimeAndTheBuffer() {
            String first = service.rotateKey();
            clock.advance(Duration.ofDays(7));
            String second = service.rotateKey();

            clock.advance(RETENTION);
            assertThat(service.cleanupExpiredKeys()).isZero();
            assertThat(provider.getAvailableVersions()).containsExactlyInAnyOrder(first, second);

            clock.advance(Duration.ofSeconds(1));
            assertThat(service.cleanupExpiredKeys()).isEqualTo(1);
            assertThat(store.findAll()).extracting(JweKeyData::getVersion).containsExactly(second);
            assertThat(provider.getAvailableVersions()).containsExactly(second);
            assertThat(expiryOf(second)).isNull();
        }

        @Test
        @DisplayName("should take the expiry off an active key before a cleanup")
        void anActiveKeyStoredWithAnExpiryLosesItBeforeTheCleanup() {
            storeKey("active", true, clock.instant().minus(Duration.ofDays(5)));
            storeKey("expired", false, clock.instant().minus(Duration.ofDays(5)));

            assertThat(service.cleanupExpiredKeys()).isEqualTo(1);

            assertThat(store.findAll()).extracting(JweKeyData::getVersion).containsExactly("active");
            assertThat(expiryOf("active")).isNull();
        }

        @Test
        @DisplayName("should count the expiry of a key stored with one from its replacement")
        void aReplacedKeyStoredWithAnExpiryGetsANewOne() {
            storeKey("old", true, clock.instant().minus(Duration.ofDays(5)));

            service.rotateKey();

            assertThat(expiryOf("old")).isEqualTo(clock.instant().plus(RETENTION));
        }

        @Test
        @DisplayName("should give an expiry to the keys that a rotation cut off has left active or without one")
        void keysLeftByARotationThatWasCutOffExpireAtTheNextRotation() {
            Instant expiry = clock.instant().plus(Duration.ofHours(1));
            storeKey("notDeactivated", true, clock.instant().minus(Duration.ofDays(5)));
            storeKey("current", true, null);
            storeKey("withoutExpiry", false, null);
            storeKey("replaced", false, expiry);

            service.rotateKey();

            Instant newExpiry = clock.instant().plus(RETENTION);
            assertThat(expiryOf("notDeactivated")).isEqualTo(newExpiry);
            assertThat(expiryOf("current")).isEqualTo(newExpiry);
            assertThat(expiryOf("withoutExpiry")).isEqualTo(newExpiry);
            assertThat(expiryOf("replaced")).isEqualTo(expiry);
        }

        @Test
        @DisplayName("should keep a key stored with an expiry when its rotation is cut off after the deactivation")
        void aKeyOf2011SurvivesARotationThatIsCutOffAfterTheDeactivation() throws Exception {
            AtomicBoolean cutOff = new AtomicBoolean();
            use(new InMemoryJweKeyStore(clock) {
                @Override
                public void deactivateAllExcept(String exceptVersion) {
                    super.deactivateAllExcept(exceptVersion);
                    if (cutOff.getAndSet(false)) {
                        throw new IllegalStateException("Server stopped");
                    }
                }
            });
            String old = keyOfAWeekAgoStoredWithAnExpiry();
            String token = tokenProvider(provider).createTokenPair("testuser", "127.0.0.1", "Agent").getAccessToken();

            cutOff.set(true);
            assertThatThrownBy(() -> service.rotateKey()).isInstanceOf(JweKeyException.class);
            clock.advance(Duration.ofMinutes(1));
            service.rotateKey();

            assertThat(expiryOf(old)).isEqualTo(clock.instant().plus(RETENTION));
            assertThat(tokenProvider(restartedProvider()).parseToken(token).getSubject()).isEqualTo("testuser");
        }

        @Test
        @DisplayName("should keep the replaced key when another server cleans up before it has its new expiry")
        void aCleanupBesideARotationKeepsTheReplacedKey() {
            AtomicInteger deleted = new AtomicInteger(-1);
            use(new InMemoryJweKeyStore(clock) {
                @Override
                public void deactivateAllExcept(String exceptVersion) {
                    super.deactivateAllExcept(exceptVersion);
                    deleted.set(new JweKeyRotationService(this, encryptionService, restartedProvider(),
                            2048, TOKEN_LIFETIME, BUFFER, true, clock).cleanupExpiredKeys());
                }
            });
            String old = keyOfAWeekAgoStoredWithAnExpiry();

            String version = service.rotateKey();

            assertThat(deleted).hasValue(0);
            assertThat(expiryOf(old)).isEqualTo(clock.instant().plus(RETENTION));
            assertThat(provider.getAvailableVersions()).containsExactlyInAnyOrder(old, version);
        }

        @Test
        @DisplayName("should change nothing when the store cannot take the expiry off the active key")
        void aRotationThatCannotTakeTheExpiryOffChangesNothing() {
            use(storeThatOnlyInserts());
            storeKey("old", true, clock.instant().minus(Duration.ofDays(5)));
            List<JweKeyData> before = store.findAll();

            assertThatThrownBy(() -> service.rotateKey())
                    .isInstanceOf(JweKeyException.class)
                    .hasMessageContaining("Failed to rotate JWE key");

            assertThat(store.findAll()).isEqualTo(before);
        }

        @Test
        @DisplayName("should complete a rotation that was cut off before the deactivation")
        void aRotationCutOffBeforeTheDeactivationIsCompletedByTheNextOne() {
            AtomicBoolean cutOff = new AtomicBoolean();
            use(new InMemoryJweKeyStore(clock) {
                @Override
                public void deactivateAllExcept(String exceptVersion) {
                    if (cutOff.getAndSet(false)) {
                        throw new IllegalStateException("Server stopped");
                    }
                    super.deactivateAllExcept(exceptVersion);
                }
            });
            String first = service.rotateKey();
            clock.advance(Duration.ofDays(7));
            cutOff.set(true);
            assertThatThrownBy(() -> service.rotateKey()).isInstanceOf(JweKeyException.class);
            assertThat(store.findAll()).hasSize(2).allMatch(JweKeyData::isActive);
            String second = store.findCurrent().orElseThrow().getVersion();
            assertThat(second).isNotEqualTo(first);
            clock.advance(Duration.ofMinutes(1));

            String third = service.rotateKey();

            assertThat(third).isNotNull();
            assertThat(store.findAll()).filteredOn(JweKeyData::isActive)
                    .extracting(JweKeyData::getVersion).containsExactly(third);
            assertThat(expiryOf(first)).isEqualTo(clock.instant().plus(RETENTION));
            assertThat(expiryOf(second)).isEqualTo(clock.instant().plus(RETENTION));
            assertThat(expiryOf(third)).isNull();
        }

        @Test
        @DisplayName("should not read an error after the save as a rotation by another server")
        void anErrorAfterTheSaveFailsTheRotation() {
            use(storeThatOnlyInserts());
            String first = service.rotateKey();

            assertThatThrownBy(() -> service.rotateKey())
                    .isInstanceOf(JweKeyException.class)
                    .hasMessageContaining("Failed to rotate JWE key");

            // The new key is in use, and the replaced one is still there for its tokens
            String second = store.findCurrent().orElseThrow().getVersion();
            assertThat(second).isNotEqualTo(first);
            assertThat(provider.getCurrentVersion()).isEqualTo(second);
            assertThat(provider.getAvailableVersions()).containsExactlyInAnyOrder(first, second);
        }

        @Test
        @DisplayName("should fail when the store refuses the key for a reason of its own")
        void aRefusalWithoutAnotherRotationFailsTheRotation() {
            AtomicBoolean refusing = new AtomicBoolean(true);
            use(new InMemoryJweKeyStore(clock) {
                @Override
                public JweKeyData save(JweKeyData keyData) {
                    if (refusing.get()) {
                        // As MySQL answers, with the state of a unique constraint
                        throw new IllegalStateException("could not execute statement",
                                new SQLException("Column 'expires_at' cannot be null", "23000"));
                    }
                    return super.save(keyData);
                }
            });
            assertThatThrownBy(() -> service.rotateKey())
                    .isInstanceOf(JweKeyException.class)
                    .hasRootCauseMessage("Column 'expires_at' cannot be null");

            refusing.set(false);
            String first = service.rotateKey();
            refusing.set(true);

            assertThatThrownBy(() -> service.rotateKey())
                    .isInstanceOf(JweKeyException.class)
                    .hasRootCauseMessage("Column 'expires_at' cannot be null");
            assertThat(store.findCurrent().orElseThrow().getVersion()).isEqualTo(first);
            assertThat(provider.getCurrentVersion()).isEqualTo(first);
        }

        @Test
        @DisplayName("should see the rotation of another server by its current key when the store returns no marker")
        void theCurrentKeyOfAnotherServerEndsTheRotation() {
            use(new InMemoryJweKeyStore(clock) {
                private boolean overtaken;

                @Override
                public JweKeyData save(JweKeyData keyData) {
                    if (keyData.getVersion().equals("of-another") || overtaken || findAll().isEmpty()) {
                        return super.save(keyData);
                    }
                    overtaken = true;
                    clock.advance(Duration.ofSeconds(1));
                    super.save(JweKeyData.builder()
                            .version("of-another")
                            .encryptedPublicKey(keyData.getEncryptedPublicKey())
                            .encryptedPrivateKey(keyData.getEncryptedPrivateKey())
                            .active(true)
                            .createdAt(clock.instant())
                            .initializationMarker(keyData.getInitializationMarker())
                            .build());
                    deactivateAllExcept("of-another");
                    return super.save(keyData);
                }

                @Override
                public List<JweKeyData> findAll() {
                    List<JweKeyData> keys = super.findAll();
                    keys.forEach(key -> key.setInitializationMarker(null));
                    return keys;
                }
            });
            service.rotateKey();

            assertThat(service.rotateKey()).isNull();

            assertThat(provider.getCurrentVersion()).isEqualTo("of-another");
        }

        @Test
        @DisplayName("should not fail the rotation when the cleanup fails")
        void aFailedCleanupDoesNotFailTheRotation() {
            use(new InMemoryJweKeyStore(clock) {
                @Override
                public int deleteExpired() {
                    throw new IllegalStateException("DB error");
                }
            });
            String first = service.rotateKey();

            String second = service.rotateKey();

            assertThat(second).isNotNull().isNotEqualTo(first);
            assertThat(provider.getCurrentVersion()).isEqualTo(second);
            assertThat(expiryOf(first)).isEqualTo(clock.instant().plus(RETENTION));
        }

        @Test
        @DisplayName("should not overflow with a long token lifetime")
        void aLongTokenLifetimeDoesNotOverflow() {
            service = new JweKeyRotationService(store, encryptionService, provider,
                    2048, Integer.MAX_VALUE, BUFFER, true, clock);
            String first = service.rotateKey();

            service.rotateKey();

            assertThat(expiryOf(first)).isEqualTo(clock.instant().plusSeconds(Integer.MAX_VALUE).plusSeconds(BUFFER));
        }

        @Test
        @DisplayName("should take the version and the creation time from the clock")
        void theVersionAndTheCreationTimeComeFromTheClock() {
            String version = service.rotateKey();

            assertThat(version).startsWith("jwe-v" + clock.millis() + "-");
            assertThat(store.findByVersion(version).orElseThrow().getCreatedAt()).isEqualTo(clock.instant());
        }
    }

    @Nested
    @DisplayName("rotateKey - fallback marker")
    class RotateKeyFallbackMarker {

        @Test
        @DisplayName("should use latest key version as marker when no active key")
        void shouldUseLatestKeyVersionAsMarker() {
            JweKeyData oldKey = JweKeyData.builder()
                    .version("old-v1")
                    .active(false)
                    .createdAt(Instant.now().minusSeconds(3600))
                    .build();
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(List.of(oldKey));

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);

            service.rotateKey();

            ArgumentCaptor<JweKeyData> captor = ArgumentCaptor.forClass(JweKeyData.class);
            verify(keyStore).save(captor.capture());
            assertThat(captor.getValue().getInitializationMarker()).isEqualTo("AFTER-old-v1");
        }

        @Test
        @DisplayName("should use latest key version as marker when multiple inactive keys")
        void shouldUseLatestWhenMultipleInactiveKeys() {
            JweKeyData oldKey1 = JweKeyData.builder()
                    .version("old-v1").active(false)
                    .createdAt(Instant.now().minusSeconds(7200))
                    .build();
            JweKeyData oldKey2 = JweKeyData.builder()
                    .version("old-v2").active(false)
                    .createdAt(Instant.now().minusSeconds(3600))
                    .build();
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(List.of(oldKey1, oldKey2));

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);

            service.rotateKey();

            ArgumentCaptor<JweKeyData> captor = ArgumentCaptor.forClass(JweKeyData.class);
            verify(keyStore).save(captor.capture());
            assertThat(captor.getValue().getInitializationMarker()).isEqualTo("AFTER-old-v2");
        }

        @Test
        @DisplayName("should throw JweKeyException for non-unique-constraint failures")
        void shouldThrowForNonUniqueErrors() {
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(Collections.emptyList());

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);
            doThrow(new RuntimeException("connection refused"))
                    .when(keyStore).save(any());

            assertThatThrownBy(() -> service.rotateKey())
                    .isInstanceOf(JweKeyException.class)
                    .hasMessageContaining("Failed to rotate JWE key");
        }

        @Test
        @DisplayName("should handle SQL unique constraint via SQLState")
        void shouldHandleSqlUniqueConstraintViaSqlState() {
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(Collections.emptyList());

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);

            SQLException sqlEx = new SQLException("dup", "23505");
            anotherServerSavesFirst(new RuntimeException("wrap", sqlEx));

            String result = service.rotateKey();
            assertThat(result).isNull();
            verify(keyProvider).refresh();
        }

        @Test
        @DisplayName("should handle duplicate key message")
        void shouldHandleDuplicateKeyMessage() {
            when(keyStore.findCurrent()).thenReturn(Optional.empty());
            when(keyStore.findAll()).thenReturn(Collections.emptyList());

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);
            anotherServerSavesFirst(new RuntimeException("duplicate key value violates unique constraint"));

            String result = service.rotateKey();
            assertThat(result).isNull();
        }
    }

    @Nested
    @DisplayName("initializeIfEmpty - edge cases")
    class InitializeIfEmptyEdgeCases {

        @Test
        @DisplayName("should return false when another server already initialized during race")
        void shouldReturnFalseWhenAnotherServerInitializedDuringRace() {
            when(keyStore.findCurrent())
                    .thenReturn(Optional.empty())
                    .thenReturn(Optional.of(JweKeyData.builder().version("v1").active(true).build()));
            when(keyStore.findAll()).thenReturn(Collections.emptyList());

            EncryptionService.EncryptedData encResult = mock(EncryptionService.EncryptedData.class);
            when(encResult.getData()).thenReturn("encrypted");
            when(encryptionService.encrypt(anyString())).thenReturn(encResult);

            // Simulate JweKeyException (not unique constraint - general failure)
            doThrow(new RuntimeException("connection error"))
                    .when(keyStore).save(any());

            boolean result = service.initializeIfEmpty();

            assertThat(result).isFalse();
        }
    }

    @Nested
    @DisplayName("log of a failure")
    class LogOfAFailure {

        /** As PostgreSQL quotes the row it refuses, which holds the encrypted login keys. */
        private static final String ROW = "Failing row contains (jwe-v1, ENCRYPTED-LOGIN-KEY, t)";

        private final RuntimeException refusal =
                new IllegalStateException("could not execute statement: " + ROW, new SQLException(ROW, "23502"));

        @Test
        @DisplayName("should name a failed rotation without the messages of the store")
        void aFailedRotationIsLoggedWithoutMessages(CapturedOutput output) {
            stubEncryption();
            doThrow(refusal).when(keyStore).save(any());

            // The caller gets the exception of the store as it is
            assertThatThrownBy(() -> service.rotateKey()).isInstanceOf(JweKeyException.class).hasCause(refusal);

            assertLoggedWithoutMessages(output, "ERROR", "JWE key rotation failed", IllegalStateException.class);
        }

        @Test
        @DisplayName("should name a failed cleanup without the messages of the store")
        void aFailedCleanupIsLoggedWithoutMessages(CapturedOutput output) {
            when(keyStore.deleteExpired()).thenThrow(refusal);

            assertThat(service.cleanupExpiredKeys()).isZero();

            assertLoggedWithoutMessages(output, "WARN", "Failed to cleanup expired JWE keys",
                    IllegalStateException.class);
        }

        @Test
        @DisplayName("should name a failed initialization without the messages of the store")
        void aFailedInitializationIsLoggedWithoutMessages(CapturedOutput output) {
            stubEncryption();
            doThrow(refusal).when(keyStore).save(any());

            assertThat(service.initializeIfEmpty()).isFalse();

            assertLoggedWithoutMessages(output, "ERROR", "Failed to initialize JWE key", JweKeyException.class);
        }

        /** The line of the failure begins a trace of the exception and its causes that has no message. */
        private void assertLoggedWithoutMessages(CapturedOutput output, String level, String line, Class<?> thrown) {
            assertThat(output.getAll()).doesNotContain("ENCRYPTED-LOGIN-KEY").doesNotContain("could not execute");
            assertThat(output.getAll().lines().filter(logged -> logged.contains(line))).singleElement()
                    .satisfies(logged -> assertThat(logged).contains(level).endsWith(": " + thrown.getName()));
            assertThat(output.getAll().substring(output.getAll().indexOf(line))).containsSubsequence(
                    IllegalStateException.class.getName() + "\n\tat ", JweKeyRotationServiceTest.class.getName(),
                    "\nCaused by: " + SQLException.class.getName() + "\n\tat ");
        }
    }

    @Test
    @DisplayName("should return configured RSA key size")
    void shouldReturnConfiguredKeySize() {
        assertThat(service.getRsaKeySize()).isEqualTo(2048);

        JweKeyRotationService customService = new JweKeyRotationService(
                keyStore, encryptionService, keyProvider, 4096);
        assertThat(customService.getRsaKeySize()).isEqualTo(4096);
    }
}
