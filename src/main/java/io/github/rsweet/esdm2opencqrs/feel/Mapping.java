package io.github.rsweet.esdm2opencqrs.feel;

import java.util.Map;

/** The FEEL context literal of a reaction (proposal 0005), such as <code>{ requestId: id, cents: durationSeconds * rate }</code>. */
public final class Mapping {

    private Mapping() {}

    /** The fields of the command in the order of the author, each with its expression over the handled event. */
    public static Map<String, FeelNode> parse(String source) {
        Map<String, FeelNode> entries = ContextLiteral.parsed(ContextLiteral.entries(source, false));
        if (entries.isEmpty()) {
            throw new FeelException("a mapping must assign at least one field");
        }
        return entries;
    }
}
