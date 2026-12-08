package dev.simplecore.simplix.core.entity.converter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.simplecore.simplix.core.security.hashing.HashingUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("HashingAttributeConverter")
class HashingAttributeConverterTest {

    private HashingAttributeConverter converter;

    @BeforeEach
    void setUp() {
        converter = new HashingAttributeConverter();
    }

    @Nested
    @DisplayName("convertToDatabaseColumn")
    class ConvertToDatabaseColumn {

        @Test
        @DisplayName("should hash plain text value")
        void shouldHashPlainTextValue() {
            String plainText = "test@example.com";

            String result = converter.convertToDatabaseColumn(plainText);

            assertThat(result).isNotEqualTo(plainText);
            assertThat(HashingUtils.isValidSha256Hash(result)).isTrue();
        }

        @Test
        @DisplayName("should return null for null input")
        void shouldReturnNullForNull() {
            String result = converter.convertToDatabaseColumn(null);

            assertThat(result).isNull();
        }

        @Test
        @DisplayName("should return empty string for empty input")
        void shouldReturnEmptyForEmptyInput() {
            String result = converter.convertToDatabaseColumn("");

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("should not double-hash already hashed value")
        void shouldNotDoubleHash() {
            String plainText = "test@example.com";
            String hashed = HashingUtils.hash(plainText);

            String result = converter.convertToDatabaseColumn(hashed);

            assertThat(result).isEqualTo(hashed);
        }

        @Test
        @DisplayName("should hash a 44-character value that does not have the shape of a hash")
        void shouldHashFortyFourCharactersWithoutHashShape() {
            String alphanumeric = "Kim0Minsu0PersonalNote0Plain0Value0abcdefghi";
            String thirtyThreeBytesBase64 = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVphYmNkZWZn";

            assertThat(alphanumeric).hasSize(44);
            assertThat(thirtyThreeBytesBase64).hasSize(44);
            assertThat(converter.convertToDatabaseColumn(alphanumeric))
                    .isEqualTo(HashingUtils.hash(alphanumeric));
            assertThat(converter.convertToDatabaseColumn(thirtyThreeBytesBase64))
                    .isEqualTo(HashingUtils.hash(thirtyThreeBytesBase64));
        }

        @Test
        @DisplayName("should produce consistent hash for same input")
        void shouldProduceConsistentHash() {
            String input = "consistent-input";

            String result1 = converter.convertToDatabaseColumn(input);
            String result2 = converter.convertToDatabaseColumn(input);

            assertThat(result1).isEqualTo(result2);
        }
    }

    @Nested
    @DisplayName("logging")
    class Logging {

        private final Logger logger = (Logger) LoggerFactory.getLogger(HashingAttributeConverter.class);
        private final ListAppender<ILoggingEvent> events = new ListAppender<>();
        private Level previousLevel;

        @BeforeEach
        void attach() {
            previousLevel = logger.getLevel();
            logger.setLevel(Level.TRACE);
            events.start();
            logger.addAppender(events);
        }

        @AfterEach
        void detach() {
            logger.detachAppender(events);
            logger.setLevel(previousLevel);
        }

        @Test
        @DisplayName("should log neither the value nor its hash at TRACE")
        void shouldLogNeitherValueNorHash() {
            String plainText = "kim.minsu@example.com";
            String hashed = HashingUtils.hash(plainText);

            converter.convertToDatabaseColumn(plainText);
            converter.convertToDatabaseColumn(hashed);

            assertThat(events.list).isNotEmpty();
            assertThat(events.list).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain(plainText);
                assertThat(event.getFormattedMessage()).doesNotContain(hashed);
            });
        }
    }

    @Nested
    @DisplayName("convertToEntityAttribute")
    class ConvertToEntityAttribute {

        @Test
        @DisplayName("should return hashed value as-is since hashing is one-way")
        void shouldReturnHashedValueAsIs() {
            String hashed = HashingUtils.hash("test@example.com");

            String result = converter.convertToEntityAttribute(hashed);

            assertThat(result).isEqualTo(hashed);
        }

        @Test
        @DisplayName("should return null for null dbData")
        void shouldReturnNullForNull() {
            String result = converter.convertToEntityAttribute(null);

            assertThat(result).isNull();
        }
    }
}
