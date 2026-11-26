package dev.simplecore.simplix.web.meta.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * The display name of one operation tag that is not named after an entity: a second set of
 * operations over an entity another controller already serves, such as the terms among the
 * documents, which a screen titles by its own name. The name, plural and description come from
 * the entity label bundles under the tag's simple name ({@code entities.<Tag>},
 * {@code entities.<Tag>._plural} and {@code entities.<Tag>._description}), resolved for every
 * locale the bundles ship. A tag whose name no bundle carries has no entry, and a screen over it
 * is titled by the entity its operations name.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TagMeta(
        String labelKey,
        String pluralKey,
        String descriptionKey,
        Map<String, String> label,
        Map<String, String> plural,
        Map<String, String> description) {}
