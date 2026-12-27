package dev.simplecore.simplix.encryption.config;

import dev.simplecore.simplix.encryption.config.SimpliXEncryptionProperties.Rotating;
import dev.simplecore.simplix.encryption.provider.ConfigurableKeyProvider;
import dev.simplecore.simplix.encryption.provider.KeyProvider;
import dev.simplecore.simplix.encryption.provider.SimpleKeyProvider;
import dev.simplecore.simplix.encryption.provider.VaultKeyProvider;
import dev.simplecore.simplix.encryption.rotating.DataRule;
import dev.simplecore.simplix.encryption.rotating.KeyBootstrap;
import dev.simplecore.simplix.encryption.rotating.KeyEvent;
import dev.simplecore.simplix.encryption.rotating.KeyMaintenance;
import dev.simplecore.simplix.encryption.rotating.KeyRestore;
import dev.simplecore.simplix.encryption.rotating.KeyRing;
import dev.simplecore.simplix.encryption.rotating.KeyRotation;
import dev.simplecore.simplix.encryption.rotating.KeyStore;
import dev.simplecore.simplix.encryption.rotating.KeyStores;
import dev.simplecore.simplix.encryption.rotating.KeyUnavailableException;
import dev.simplecore.simplix.encryption.rotating.KeyUsage;
import dev.simplecore.simplix.encryption.rotating.KeyedHasher;
import dev.simplecore.simplix.encryption.rotating.RotatingKeyProvider;
import dev.simplecore.simplix.encryption.rotating.VersionRecord;
import dev.simplecore.simplix.encryption.service.EncryptionService;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

@ExtendWith(OutputCaptureExtension.class)
class RotatingKeyConfigurationTest {

    private static final String PURPOSE = "encryption";
    private static final String ROTATING = "simplix.encryption.rotating.";
    private static final String ALLOW_MISSING = ROTATING + "allow-missing=";

    private static final String WITHOUT_A_UNIT = "number without a unit is read as milliseconds";

    /** Short enough to wait for a switch, and long enough for a slow machine to keep up with the polls. */
    private static final String[] SHORT_TIMES = {ROTATING + "poll-interval=200ms", ROTATING + "retry-interval=200ms",
            ROTATING + "reference-time=4s", ROTATING + "clock-margin=0s", ROTATING + "switch-delay=4s"};

    @TempDir
    private Path directory;

    // --- choice of the provider

    @ParameterizedTest
    @ValueSource(strings = {"", "prod", "staging", "dev"})
    void rotatingIsChosenInEveryProfile(String profile, CapturedOutput output) {
        rotating().withPropertyValues("spring.profiles.active=" + profile).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(KeyProvider.class);
            assertThat(context.getBean(KeyProvider.class)).isInstanceOf(RotatingKeyProvider.class);
            for (Class<?> type : List.of(KeyStore.class, KeyRing.class, KeyRotation.class, KeyBootstrap.class,
                    KeyMaintenance.class, KeyRestore.class, KeyedHasher.class)) {
                assertThat(context).hasSingleBean(type);
            }
            EncryptionService service = context.getBean(EncryptionService.class);
            EncryptionService.EncryptedData encrypted = service.encrypt("secret");
            assertThat(encrypted.getKeyVersion()).isEqualTo("v1");
            assertThat(service.decrypt(encrypted.getData())).isEqualTo("secret");
        });
        assertThat(output).contains("Expected KeyProvider: RotatingKeyProvider");
    }

    @Test
    void otherProvidersAreChosenAsBefore(CapturedOutput output) {
        assertProvider(module(), SimpleKeyProvider.class);
        assertProvider(module().withPropertyValues("simplix.encryption.provider=simple"), SimpleKeyProvider.class);
        assertProvider(module().withPropertyValues("simplix.encryption.provider=configurable",
                "simplix.encryption.configurable.current-version=v1",
                "simplix.encryption.configurable.keys.v1.key=" + "A".repeat(43) + "="), ConfigurableKeyProvider.class);
        assertProvider(module().withPropertyValues("spring.profiles.active=prod",
                "simplix.encryption.vault.enabled=false"), VaultKeyProvider.class);
        assertThat(output).doesNotContain("Rotating").doesNotContain("rotating");
    }

    @Test
    void wrongRotatingSettingsDoNotMatterToAnotherProvider() {
        assertProvider(module().withPropertyValues(ROTATING + "purposes.x=", ROTATING + "allow-missing=nonsense",
                ROTATING + "switch-delay=1s", ROTATING + "batch-size=0"), SimpleKeyProvider.class);
    }

    @Test
    void theModuleStartsWithoutTheAwsSdk() throws Exception {
        try (WithoutAwsSdk loader = new WithoutAwsSdk()) {
            // AutoConfigurations would load the class again, with the class loader of the test
            ApplicationContextRunner runner = new ApplicationContextRunner()
                    .withClassLoader(loader)
                    .withUserConfiguration(loader.loadClass(SimpliXEncryptionAutoConfiguration.class.getName()));

            runner.run(context -> assertThat(context).hasNotFailed());
            runner.withPropertyValues(fileStore()).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context).hasSingleBean(loader.loadClass(RotatingKeyProvider.class.getName()));
            });
        }
    }

    /** Spring Cloud Stream binds a lone bean of these types to a message channel. */
    @ParameterizedTest
    @ValueSource(classes = {Supplier.class, Function.class, Consumer.class})
    void noBeanIsAFunction(Class<?> type) {
        rotating().run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(type));
    }

    // --- start

    @Test
    void aBeanThatEncryptsWhileItIsCreatedGetsTheFirstKey() {
        rotating().withBean(EncryptsAtCreation.class).run(context -> {
            assertThat(context).hasNotFailed();
            EncryptsAtCreation bean = context.getBean(EncryptsAtCreation.class);
            assertThat(bean.failure).isNull();
            assertThat(context.getBean(EncryptionService.class).decrypt(bean.encrypted)).isEqualTo("login key");
        });
    }

    @Test
    void firstKeysOfAllPurposesExistBeforeThePhaseOfTheWebServer() {
        rotating().withPropertyValues(ROTATING + "purposes.member-hash=keep").withBean(WebServer.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(WebServer.class).versions)
                            .isEqualTo(Map.of(PURPOSE, "v1", "member-hash", "v1"));
                    KeyStore store = context.getBean(KeyStore.class);
                    assertThat(store.readRuleTag(PURPOSE, "v1")).contains("convert");
                    assertThat(store.readRuleTag("member-hash", "v1")).contains("keep");
                });
    }

    @Test
    void aRowOfAMissingVersionStopsTheStart() {
        keys("v1");
        rotating().withBean(KeyUsage.class, () -> new Rows(PURPOSE, Map.of("v1", 5L, "v3", 2L)))
                .withBean(WebServer.class)
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("'encryption' version v3 (2 rows")
                        .hasMessageContaining(ALLOW_MISSING + "encryption:v3")
                        .hasMessageNotContaining("v1"));
    }

    @Test
    void anUnreadableStoreStopsTheStart() throws IOException {
        Path file = Files.createFile(directory.resolve("file"));
        module().withPropertyValues(fileStore(file)).run(context ->
                assertThat(context).getFailure().hasStackTraceContaining("KeyStoreException")
                        .hasStackTraceContaining("Cannot use the key store directory " + file));
    }

    @Test
    void aMissingCurrentKeyThatNoRowNamesStopsTheStart() {
        KeyStore store = keys("v1");
        assertThat(store.replaceRecord(PURPOSE, new VersionRecord(null, "v2", null),
                store.readRecord(PURPOSE).orElseThrow().etag())).isTrue();

        Listener listener = new Listener();
        rotating().withBean(Listener.class, () -> listener).run(context -> assertThat(context).getFailure().rootCause()
                .hasMessageContaining("'encryption'")
                .hasMessageContaining("v2 is not in the key store")
                .hasMessageContaining("Restore")
                .hasMessageContaining("add encryption:v2 to the setting " + ROTATING + "allow-missing"));
        assertThat(listener.events).containsExactly(
                new KeyEvent(KeyEvent.Type.KEY_MISSING, PURPOSE, "v2", null, null, false));
    }

    @Test
    void aStoreLostWholeTellsTheListenersBeforeItStopsTheStart(CapturedOutput output) {
        Listener listener = new Listener();
        rotating().withPropertyValues(ROTATING + "purposes.member-hash=keep")
                .withBean("members", KeyUsage.class, () -> new Rows(PURPOSE, Map.of("v1", 5L, "v2", 2L)))
                .withBean("hashes", KeyUsage.class, () -> new Rows("member-hash", Map.of("v1", 5L)))
                .withBean(Listener.class, () -> listener)
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("has no version record")
                        .hasMessageContaining("KeyRestore.restoreRecord"));

        assertThat(listener.events).containsExactlyInAnyOrder(
                new KeyEvent(KeyEvent.Type.KEY_MISSING, PURPOSE, "v1", null, null, false),
                new KeyEvent(KeyEvent.Type.KEY_MISSING, PURPOSE, "v2", null, null, false),
                new KeyEvent(KeyEvent.Type.KEY_MISSING, "member-hash", "v1", null, null, false));
        assertThat(output.getAll().lines().filter(line -> line.contains("KEY_MISSING"))).hasSize(3)
                .allSatisfy(line -> assertThat(line).contains("WARN"));
    }

    @Test
    void anAllowedMissingVersionStartsWithAnEvent(CapturedOutput output) {
        keys("v4");
        rotating().withPropertyValues(ALLOW_MISSING + "encryption:v3")
                .withBean(KeyUsage.class, () -> new Rows(PURPOSE, Map.of("v3", 2L, "v4", 1L)))
                .withBean(Listener.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(Listener.class).events).containsExactly(
                            new KeyEvent(KeyEvent.Type.KEY_MISSING, PURPOSE, "v3", null, null, true));
                    assertThat(context.getBean(KeyProvider.class).getCurrentVersion()).isEqualTo("v4");
                });
        assertThat(output.getAll().lines().filter(line -> line.contains("KEY_MISSING"))).singleElement()
                .satisfies(line -> assertThat(line).contains("WARN").contains("encryption").contains("v3"));
    }

    @Test
    void aMissingCurrentThatIsAllowedIsReplacedAtTheStart() {
        KeyStore store = keys("v3");
        store.deleteKey(PURPOSE, "v3");

        // The key is missing for longer than the time after which an outage is reported
        rotating().withPropertyValues(SHORT_TIMES).withPropertyValues(ALLOW_MISSING + "encryption:v3",
                        ROTATING + "unavailable-notice-after=1s")
                .withBean(KeyUsage.class, () -> new Rows(PURPOSE, Map.of("v3", 2L)))
                .withBean(WebServer.class)
                .withBean(Listener.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    VersionRecord record = store.readRecord(PURPOSE).orElseThrow().parsed();
                    assertThat(record.previous()).isEqualTo("v3");
                    assertThat(record.current()).isEqualTo("v4");
                    WebServer server = context.getBean(WebServer.class);
                    assertThat(server.startedAt).isAfterOrEqualTo(record.switchAt());
                    assertThat(server.versions).isEqualTo(Map.of(PURPOSE, "v4"));
                    assertThat(context.getBean(Listener.class).events).extracting(KeyEvent::type)
                            .containsExactly(KeyEvent.Type.KEY_MISSING, KeyEvent.Type.KEY_REPLACED);
                });
    }

    @Test
    void aBeanThatEncryptsInAForcedStartOfALostStoreGetsNoKey() {
        rotating().withPropertyValues(SHORT_TIMES).withPropertyValues(ALLOW_MISSING + "encryption:v3")
                .withBean(KeyUsage.class, () -> new Rows(PURPOSE, Map.of("v3", 2L)))
                .withBean(EncryptsAtCreation.class)
                .withBean(WebServer.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    // No key may be made before the start check
                    assertThat(context.getBean(EncryptsAtCreation.class).failure)
                            .isInstanceOf(KeyUnavailableException.class);
                    assertThat(context.getBean(WebServer.class).versions).isEqualTo(Map.of(PURPOSE, "v4"));
                });
    }

    @Test
    void aUsageMayNeedTheKeyProviderItself() {
        rotating().withBean(EncryptsAtCreation.class).withBean(UsageThatEncrypts.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(UsageThatEncrypts.class).counts).isPositive();
        });
    }

    @Test
    void theStartCheckRunsInALazyContextToo() {
        rotating().withBean(KeyUsage.class, () -> new Rows(PURPOSE, Map.of("v3", 2L)))
                .withInitializer(context ->
                        context.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor()))
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining(ALLOW_MISSING + "encryption:v3"));
    }

    @Test
    void theEndOfTheContextEndsThePolling() {
        rotating().run(context -> assertThat(ringThreads()).isNotEmpty());

        await().until(() -> ringThreads().isEmpty());
    }

    @Test
    void aRefusedStartEndsThePollingAndClosesTheStore() throws Exception {
        KeyStore store = mock(KeyStore.class, withSettings().extraInterfaces(AutoCloseable.class)
                .defaultAnswer(delegatesTo(keys("v1"))));
        doNothing().when((AutoCloseable) store).close();
        List<Thread> polling = new ArrayList<>();
        KeyUsage usage = new Rows(PURPOSE, Map.of("v3", 2L)) {
            @Override
            public Map<String, Long> countByVersion() {
                polling.addAll(ringThreads());
                return super.countByVersion();
            }
        };

        try (MockedStatic<KeyStores> stores = mockStatic(KeyStores.class, CALLS_REAL_METHODS)) {
            stores.when(() -> KeyStores.create(any())).thenReturn(store);
            rotating().withBean(KeyUsage.class, () -> usage).run(context -> assertThat(context).getFailure()
                    .rootCause().hasMessageContaining(ALLOW_MISSING + "encryption:v3"));
        }

        assertThat(polling).isNotEmpty();
        await().until(() -> ringThreads().isEmpty());
        verify((AutoCloseable) store).close();
    }

    // --- settings

    @Test
    void aSwitchDelayBelowTheMinimumStopsTheStart() {
        rotating().withPropertyValues(ROTATING + "switch-delay=59s").run(context ->
                assertThat(context).getFailure().hasStackTraceContaining("The times of simplix.encryption.rotating.* "
                        + "do not fit together. The switch-delay of 59s is below the 60s"));
        assertThat(directory).isEmptyDirectory();
        rotating().withPropertyValues(ROTATING + "switch-delay=60").run(context ->
                assertThat(context).getFailure().hasStackTraceContaining("The switch-delay of 60ms is below the 60s "
                        + "that reference-time and clock-margin make together. A " + WITHOUT_A_UNIT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"deletion-delay", "rotation-age", "recovery"})
    void aTimeShorterThanTheSwitchDelayStopsTheStart(String name) {
        assertRefused(name + "=24", ROTATING + name + " is 24ms", "switch-delay of 60s", WITHOUT_A_UNIT);
        assertRefused(name + "=0", ROTATING + name + " is 0s", "switch-delay of 60s", WITHOUT_A_UNIT);
        assertRefused(name + "=-24h", ROTATING + name + " is -86400s", "switch-delay of 60s", WITHOUT_A_UNIT);
        assertRefused(name + "=59s", ROTATING + name + " is 59s", "switch-delay of 60s", WITHOUT_A_UNIT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"poll-interval", "retry-interval"})
    void anIntervalBelow100MillisecondsStopsTheStart(String name) {
        for (String value : List.of("30", "99ms", "0", "-24")) {
            String text = value.equals("0") ? "0s" : value.replace("ms", "") + "ms";
            assertRefused(name + "=" + value, ROTATING + name + " is " + text, "below 100ms", WITHOUT_A_UNIT);
        }
        rotating().withPropertyValues(ROTATING + name + "=100ms")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"poll-timeout", "reference-time", "switch-delay"})
    void aTimeThatIsNotAboveZeroStopsTheStart(String name) {
        assertRefused(name + "=0", ROTATING + name + " is 0s", "above zero", WITHOUT_A_UNIT);
        assertRefused(name + "=-24", ROTATING + name + " is -24ms", "above zero", WITHOUT_A_UNIT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"clock-margin", "unavailable-notice-after"})
    void aNegativeTimeStopsTheStart(String name) {
        assertRefused(name + "=-24", ROTATING + name + " is -24ms", "negative", WITHOUT_A_UNIT);
    }

    @Test
    void theDefaultTimesAndTheShortestOnesPass() {
        rotating().run(context -> assertThat(context).hasNotFailed());
        rotating().withPropertyValues(SHORT_TIMES)
                .withPropertyValues(ROTATING + "deletion-delay=4s", ROTATING + "rotation-age=4s",
                        ROTATING + "recovery=4s", ROTATING + "clock-margin=0", ROTATING + "unavailable-notice-after=0")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void aPurposeOfAnEnvironmentVariableHasNoHyphenAndIsRefused() {
        rotating().withInitializer(context -> TestPropertyValues
                        .of("SIMPLIX_ENCRYPTION_ROTATING_PURPOSES_MEMBER_HASH=keep")
                        .applyTo(context.getEnvironment(), TestPropertyValues.Type.SYSTEM_ENVIRONMENT))
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("'member.hash'")
                        .hasMessageContaining("configuration file"));
        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void aPurposeIsNamedInLowerCaseWordsWithHyphens() {
        for (String name : List.of("", "member.hash", "member_hash", "memberHash", "-hash", "hash-", "member--hash",
                "../hash")) {
            Rotating settings = settings();
            settings.getPurposes().put(name, DataRule.KEEP);
            assertThatThrownBy(() -> KeyStores.create(settings)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(ROTATING + "purposes").hasMessageContaining("'" + name + "'");
        }
        Rotating settings = settings();
        List.of("hash", "member-hash", "watchlist-hash-2").forEach(name ->
                settings.getPurposes().put(name, DataRule.KEEP));
        assertThatCode(() -> KeyStores.create(settings)).doesNotThrowAnyException();
    }

    @Test
    void aPurposeWithoutARuleStopsTheStart() {
        rotating().withPropertyValues(ROTATING + "purposes.member-hash=").run(context ->
                assertThat(context).getFailure().rootCause()
                        .hasMessageContaining(ROTATING + "purposes.member-hash")
                        .hasMessageContaining("convert")
                        .hasMessageContaining("keep"));
        // The default does not stand in for a rule that was left blank
        rotating().withPropertyValues(ROTATING + "purposes.encryption=").run(context ->
                assertThat(context).getFailure().rootCause()
                        .hasMessageContaining(ROTATING + "purposes.encryption"));
        rotating().withBean(KeyUsage.class, () -> new Rows("member-hash", Map.of())).run(context ->
                assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("'member-hash', which has no data rule"));
    }

    @Test
    void declaredPurposesAreAddedToTheDefault() {
        rotating().withPropertyValues(ROTATING + "purposes.member-hash=keep").run(context ->
                assertThat(KeyStores.settings(context.getEnvironment()).getPurposes())
                        .isEqualTo(Map.of(PURPOSE, DataRule.CONVERT, "member-hash", DataRule.KEEP)));
    }

    @Test
    void anEmptyAllowMissingIsAnEmptyList() {
        rotating().withPropertyValues(ALLOW_MISSING + "${KEY_ALLOW_MISSING:}").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(KeyStores.settings(context.getEnvironment()).getAllowMissing()).isEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"encryption", "encryption:3", "encryption:v0", "encryption:v3:", ":v3", "v3", "typo:v3"})
    void anEntryOfAllowMissingThatMeansNothingStopsTheStart(String entry) {
        rotating().withPropertyValues(ALLOW_MISSING + "encryption:v2, " + entry).run(context ->
                assertThat(context).getFailure().rootCause()
                        .hasMessageContaining(ROTATING + "allow-missing")
                        .hasMessageContaining("'" + entry + "'"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "-                                                | store",
            "store=                                           | store",
            "store=file                                       | file.directory",
            "store=file;file.directory=                       | file.directory",
            "store=s3;s3.access-key=AK;s3.secret-key=hidden   | s3.bucket",
            "store=s3;s3.bucket=b;s3.region=;s3.credentials=chain        | s3.region",
            "store=s3;s3.bucket=b;s3.secret-key=hidden        | s3.access-key",
            "store=s3;s3.bucket=b;s3.access-key=hidden        | s3.secret-key",
            "store=s3;s3.bucket=b;s3.credentials=chain;s3.access-key=hidden | s3.access-key",
            "store=s3;s3.bucket=b;s3.credentials=chain;s3.secret-key=hidden | s3.secret-key",
            "store=file;file.directory=d;batch-size=0         | batch-size"})
    void aStoreThatIsNotSetUpStopsTheStart(String settings, String property) {
        String[] properties = settings == null ? new String[0]
                : List.of(settings.split(";")).stream().map(setting -> ROTATING + setting).toArray(String[]::new);

        module().withPropertyValues("simplix.encryption.provider=rotating").withPropertyValues(properties)
                .run(context -> assertThat(context).getFailure()
                        .satisfies(failure -> assertThat(failure).rootCause()
                                .hasMessageContaining(ROTATING + property))
                        .satisfies(failure -> assertThat(failure.toString()).doesNotContain("hidden"))
                        .rootCause().hasMessageNotContaining("hidden"));
    }

    @Test
    void aMissingStoreNamesItsTwoValues() {
        module().withPropertyValues("simplix.encryption.provider=rotating").run(context ->
                assertThat(context).getFailure().rootCause()
                        .hasMessageContaining(ROTATING + "store")
                        .hasMessageContaining("file")
                        .hasMessageContaining("s3"));
    }

    // --- without a context

    @Test
    void theCommandClassesWorkWithoutAContext() {
        keys("v1");
        Rotating settings = KeyStores.settings(environment("purposes.member-hash=keep", "switch-delay=90s"));
        KeyStore store = KeyStores.create(settings);
        byte[] value = store.readKey(PURPOSE, "v1").orElseThrow().value();

        KeyRotation rotation = KeyRotation.create(settings, store);
        KeyRotation.Change change = rotation.next(PURPOSE, "v1");
        Instant before = Instant.now();
        VersionRecord record = rotation.rotate(change);

        assertThat(change).isEqualTo(new KeyRotation.Change(PURPOSE, "v1", "v2"));
        assertThat(record.current()).isEqualTo("v2");
        assertThat(record.switchAt()).isAfterOrEqualTo(before.plusSeconds(90));
        assertThat(store.readRecord(PURPOSE).orElseThrow().parsed()).isEqualTo(record);

        store.deleteKey(PURPOSE, "v1");
        KeyRestore.create(settings, store).restore(PURPOSE, "v1");

        assertThat(store.readKey(PURPOSE, "v1").orElseThrow().value()).isEqualTo(value);
    }

    @Test
    void settingsReadWithoutAContextShowARuleLeftBlank() {
        Rotating settings = KeyStores.settings(environment("purposes.encryption="));

        assertThatThrownBy(() -> KeyStores.create(settings)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(ROTATING + "purposes.encryption has no rule");
        assertThat(KeyStores.settings(new MockEnvironment())).isEqualTo(new Rotating());
    }

    @Test
    void theFactoriesRefuseWrongSettingsToo() {
        KeyStore store = keys("v1");
        Rotating settings = settings();
        settings.getPurposes().put("member-hash", null);

        for (ThrowingCallable factory : List.<ThrowingCallable>of(() -> KeyStores.create(settings),
                () -> KeyRotation.create(settings, store), () -> KeyRestore.create(settings, store))) {
            assertThatThrownBy(factory).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(ROTATING + "purposes.member-hash");
        }
    }

    // --- helpers

    private static ApplicationContextRunner module() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SimpliXEncryptionAutoConfiguration.class));
    }

    /** The module with the rotating provider and a file store. */
    private ApplicationContextRunner rotating() {
        return module().withPropertyValues(fileStore());
    }

    private String[] fileStore() {
        return fileStore(directory);
    }

    private static String[] fileStore(Path directory) {
        return new String[] {"simplix.encryption.provider=rotating", ROTATING + "store=file",
                ROTATING + "file.directory=" + directory};
    }

    /** What a command starts from: the settings of the file store and these. */
    private ConfigurableEnvironment environment(String... settings) {
        ConfigurableEnvironment environment = new MockEnvironment();
        TestPropertyValues.of(fileStore()).and(Stream.of(settings).map(setting -> ROTATING + setting)
                .toArray(String[]::new)).applyTo(environment);
        return environment;
    }

    private void assertRefused(String setting, String... parts) {
        rotating().withPropertyValues(ROTATING + setting).run(context ->
                assertThat(context).getFailure().rootCause().satisfies(cause ->
                        assertThat(cause.getMessage()).contains(parts)));
    }

    private Rotating settings() {
        Rotating settings = new Rotating();
        settings.setStore(Rotating.Store.FILE);
        settings.getFile().setDirectory(directory.toString());
        return settings;
    }

    /** The store of the tests with one key and a record that names it. */
    private KeyStore keys(String version) {
        KeyStore store = KeyStores.create(settings());
        store.createKey(PURPOSE, version, new byte[32], DataRule.CONVERT);
        store.createRecord(PURPOSE, new VersionRecord(null, version, null));
        return store;
    }

    private static void assertProvider(ApplicationContextRunner runner, Class<? extends KeyProvider> type) {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(KeyProvider.class).doesNotHaveBean(KeyStore.class)
                    .doesNotHaveBean(KeyRing.class).doesNotHaveBean(RotatingKeyConfiguration.class);
            assertThat(context.getBean(KeyProvider.class)).isInstanceOf(type);
        });
    }

    private static List<Thread> ringThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith("simplix-key-"))
                .toList();
    }

    /** As a bean that keeps a key of its own encrypted, and makes it when there is none. */
    static class EncryptsAtCreation {

        private String encrypted;
        private RuntimeException failure;

        EncryptsAtCreation(EncryptionService service) {
            try {
                encrypted = service.encrypt("login key").getData();
            } catch (RuntimeException e) {
                failure = e;
            }
        }
    }

    /** What a request would find: started in the phase of the web server. */
    static class WebServer implements SmartLifecycle {

        private final KeyRing ring;
        private final SimpliXEncryptionProperties properties;
        private final Map<String, String> versions = new TreeMap<>();
        private Instant startedAt;

        WebServer(KeyRing ring, SimpliXEncryptionProperties properties) {
            this.ring = ring;
            this.properties = properties;
        }

        @Override
        public void start() {
            startedAt = Instant.now();
            for (String purpose : properties.getRotating().getPurposes().keySet()) {
                // current() alone would make a first key that is missing
                versions.put(purpose, ring.available(purpose) ? ring.current(purpose).version() : "none");
            }
        }

        @Override
        public void stop() {
            startedAt = null;
        }

        @Override
        public boolean isRunning() {
            return startedAt != null;
        }

        @Override
        public int getPhase() {
            return 2147481599;
        }
    }

    static class Listener {

        private final List<KeyEvent> events = new CopyOnWriteArrayList<>();

        @EventListener
        void on(KeyEvent event) {
            events.add(event);
        }
    }

    static class Rows implements KeyUsage {

        private final String purpose;
        private final Map<String, Long> rows;

        Rows(String purpose, Map<String, Long> rows) {
            this.purpose = purpose;
            this.rows = rows;
        }

        @Override
        public String name() {
            return "rows";
        }

        @Override
        public String purpose() {
            return purpose;
        }

        @Override
        public Map<String, Long> countByVersion() {
            return rows;
        }

        @Override
        public Batch convert(String toVersion, String afterId, int limit) {
            throw new UnsupportedOperationException();
        }
    }

    /** As a usage whose repository needs the converters, and so the key provider. */
    static class UsageThatEncrypts extends Rows {

        private int counts;

        UsageThatEncrypts(EncryptionService service) {
            super(PURPOSE, Map.of());
        }

        @Override
        public Map<String, Long> countByVersion() {
            counts++;
            return super.countByVersion();
        }
    }

    /**
     * Hides the AWS SDK, also from the classes of this module: it defines them itself, so that what they
     * refer to is looked up here.
     */
    private static final class WithoutAwsSdk extends FilteredClassLoader {

        WithoutAwsSdk() {
            super("software.amazon.awssdk");
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("dev.simplecore.simplix.encryption.")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : define(name);
            }
        }

        private Class<?> define(String name) throws ClassNotFoundException {
            try (InputStream content = getResourceAsStream(name.replace('.', '/') + ".class")) {
                if (content == null) {
                    throw new ClassNotFoundException(name);
                }
                byte[] bytes = content.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }
}
