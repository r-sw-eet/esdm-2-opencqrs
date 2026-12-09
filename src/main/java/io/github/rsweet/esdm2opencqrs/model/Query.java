package io.github.rsweet.esdm2opencqrs.model;

import java.util.List;
import java.util.Map;

/** An ESDM {@code query}; {@code result} is the JSON Schema of one row or of the list. */
public record Query(
        String name,
        String domain,
        String boundedContext,
        String readModel,
        Schema parameters,
        List<NamedRule> constraints,
        Map<String, Object> result,
        Map<String, String> annotations) {

    public boolean resultIsList() {
        return "array".equals(result.get("type"));
    }

    /** A rule with its name; {@code feel} is false for prose, which nobody compiles (proposal 0002). */
    public record NamedRule(String name, String rule, boolean feel) {

        public NamedRule(String name, String rule) {
            this(name, rule, true);
        }
    }

    public static final String LANG_ANNOTATION = "esdm-extensions.io/lang";

    public String annotation(String key) {
        return annotations.get(key);
    }
}
