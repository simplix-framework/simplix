package dev.simplecore.simplix.auth.jwe.store;

import java.time.Clock;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A store that behaves like a table: it takes and returns copies, allows a marker once, and deletes
 * every key past its expiry, the active one included, as stores of applications do.
 */
public class InMemoryJweKeyStore implements JweKeyStore {

    private final Map<String, JweKeyData> rows = new LinkedHashMap<>();
    private final Clock clock;

    public InMemoryJweKeyStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public JweKeyData save(JweKeyData keyData) {
        String marker = keyData.getInitializationMarker();
        boolean markerTaken = marker != null && rows.values().stream()
                .anyMatch(row -> marker.equals(row.getInitializationMarker())
                        && !row.getVersion().equals(keyData.getVersion()));
        if (markerTaken) {
            throw new IllegalStateException("duplicate key value violates unique constraint");
        }
        rows.put(keyData.getVersion(), copy(keyData));
        return copy(keyData);
    }

    @Override
    public Optional<JweKeyData> findByVersion(String version) {
        return Optional.ofNullable(rows.get(version)).map(InMemoryJweKeyStore::copy);
    }

    @Override
    public Optional<JweKeyData> findCurrent() {
        return rows.values().stream()
                .filter(JweKeyData::isActive)
                .max(Comparator.comparing(JweKeyData::getCreatedAt))
                .map(InMemoryJweKeyStore::copy);
    }

    @Override
    public List<JweKeyData> findAll() {
        return rows.values().stream().map(InMemoryJweKeyStore::copy).toList();
    }

    @Override
    public void deactivateAllExcept(String exceptVersion) {
        rows.values().stream()
                .filter(row -> !row.getVersion().equals(exceptVersion))
                .forEach(row -> row.setActive(false));
    }

    @Override
    public List<JweKeyData> findExpired() {
        return findAll().stream()
                .filter(row -> row.getExpiresAt() != null && row.getExpiresAt().isBefore(clock.instant()))
                .toList();
    }

    @Override
    public boolean deleteByVersion(String version) {
        return rows.remove(version) != null;
    }

    private static JweKeyData copy(JweKeyData row) {
        return JweKeyData.builder()
                .version(row.getVersion())
                .encryptedPublicKey(row.getEncryptedPublicKey())
                .encryptedPrivateKey(row.getEncryptedPrivateKey())
                .active(row.isActive())
                .createdAt(row.getCreatedAt())
                .expiresAt(row.getExpiresAt())
                .initializationMarker(row.getInitializationMarker())
                .build();
    }
}
