package dev.simplecore.simplix.web.i18n;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class I18nMessagesServiceLabeledEnumTest {

    private final I18nMessagesService service =
            new I18nMessagesService(List.of("dev.simplecore.simplix.web.i18n.enumscan"));

    @Test
    @DisplayName("exports an enum labeled through the framework's interface or an application's own over the same contract")
    void exportsEveryLabeledEnum() {
        assertThat(service.getEnumMessages()).containsKeys("ApplicationColor", "FrameworkSize");
    }

    @Test
    @DisplayName("exports each constant of a labeled enum")
    void exportsEachConstant() {
        assertThat(service.getEnumMessages().get("ApplicationColor").getValues()).containsKeys("RED", "BLUE");
    }

    @Test
    @DisplayName("leaves out an enum that carries no label")
    void leavesOutPlainEnum() {
        assertThat(service.getEnumMessages()).doesNotContainKey("PlainShape");
    }
}
