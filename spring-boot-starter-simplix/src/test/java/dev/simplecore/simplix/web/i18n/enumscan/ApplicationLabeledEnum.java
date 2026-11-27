package dev.simplecore.simplix.web.i18n.enumscan;

import dev.simplecore.simplix.core.enums.SimpliXLabeledEnum;

/** An application's own labeled-enum interface: a sibling of the framework's, over the same contract. */
public interface ApplicationLabeledEnum extends SimpliXLabeledEnum {

    @Override
    default String getLabel() {
        return name();
    }
}
