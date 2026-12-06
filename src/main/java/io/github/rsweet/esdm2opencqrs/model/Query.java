package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;
import java.util.Map;

/**
 * An ESDM {@code query}. {@code rawParameters} keeps the parameter JSON Schema in full (limits,
 * enums, defaults), which proposal 0008 turns into request validation.
 */
public record Query(
        String name,
        String domain,
        String boundedContext,
        String readModel,
        Schema parameters,
        Map<String, Object> rawParameters,
        List<NamedRule> constraints,
        boolean resultIsList,
        Map<String, String> annotations) {

    /** One {@code constraints[]} entry: a name and its rule text. */
    public record NamedRule(String name, String rule) {}

    public static final String LANG_ANNOTATION = "esdm-extensions.io/lang";

    /** A query with parameters reads a single row; without, it lists the read model. */
    public boolean isGet() {
        return !parameters.isEmpty();
    }

    /** Proposal 0008 applies: the query opts its constraints into FEEL. */
    public boolean isParameterized() {
        return "feel".equals(annotations.get(LANG_ANNOTATION));
    }

    public String annotation(String key) {
        return annotations.get(key);
    }
}
