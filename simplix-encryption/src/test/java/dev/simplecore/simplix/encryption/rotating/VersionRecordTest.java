package dev.simplecore.simplix.encryption.rotating;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VersionRecordTest {

    private static final Instant SWITCH_AT = Instant.parse("2026-01-01T00:01:00Z");

    @Test
    void writesWithPreviousBeforeTheSwitchAndWithCurrentFromIt() {
        VersionRecord record = new VersionRecord("v1", "v2", SWITCH_AT);

        assertThat(record.writeVersion(SWITCH_AT.minusMillis(1))).isEqualTo("v1");
        assertThat(record.writeVersion(SWITCH_AT)).isEqualTo("v2");
        assertThat(VersionRecord.first().writeVersion(SWITCH_AT)).isEqualTo("v1");
    }

    @Test
    void leavesEmptyFieldsOutOfTheJson() {
        assertThat(VersionRecord.first().toJson()).isEqualTo("{\"current\":\"v1\"}");
        assertThat(new VersionRecord("v1", "v2", SWITCH_AT).toJson())
                .isEqualTo("{\"previous\":\"v1\",\"current\":\"v2\",\"switch_at\":\"2026-01-01T00:01:00Z\"}");
    }

    @Test
    void readsWhatItWrites() {
        VersionRecord record = new VersionRecord("v9", "v10", SWITCH_AT);

        assertThat(VersionRecord.fromJson(record.toJson())).isEqualTo(record);
        assertThat(VersionRecord.fromJson(VersionRecord.first().toJson())).isEqualTo(VersionRecord.first());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "{", "[]", "null", "{}",
            "{\"current\":1}",
            "{\"current\":\"v0\"}",
            "{\"current\":\"2\"}",
            "{\"current\":\"v2\",\"previous\":\"x\"}",
            "{\"current\":\"v2\",\"switch_at\":\"tomorrow\"}"})
    void refusesContentThatIsNoRecord(String json) {
        assertThatThrownBy(() -> VersionRecord.fromJson(json)).isInstanceOf(KeyStoreException.class);
    }
}
