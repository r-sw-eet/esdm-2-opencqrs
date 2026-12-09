package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelNode;
import io.github.rsweet.esdm2opencqrs.feel.FeelType;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Query.NamedRule;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** A rule that was checked against its scope, so it can be compiled. */
public record CompiledRule(String name, FeelNode node) {

    private static final Pattern OF_THE_TEXT = Pattern.compile("takes \\d|takes a literal|no existing day|literal zero");

    /** The rules of a document that are compiled one by one (0002): FEEL ones are checked, prose ones are named. */
    static List<CompiledRule> all(String where, String what, List<NamedRule> rules, List<Map<String, FeelType>> scopes, Findings findings) {
        List<CompiledRule> compiled = new ArrayList<>();
        for (NamedRule rule : rules) {
            if (!rule.feel()) {
                findings.warn("0002 W1: " + where + ": " + what + " \"" + rule.name() + "\" is prose, so it is not compiled");
                continue;
            }
            // Each scope on its own, then the common one: that last check tells the filters their names.
            Feel.Read read = Feel.read(rule.rule(), FeelType.common(scopes), FeelType.PREDICATE);
            Set<String> errors = new LinkedHashSet<>();
            if (scopes.size() > 1) {
                scopes.forEach(scope -> errors.addAll(Feel.read(rule.rule(), scope, FeelType.PREDICATE).errors()));
            }
            errors.addAll(read.errors());
            errors.forEach(error -> findings.error(code(read.node(), error) + ": " + where + ": " + what + " \"" + rule.name() + "\": " + error));
            if (read.node() != null) {
                compiled.add(new CompiledRule(rule.name(), read.node()));
            }
        }
        return compiled;
    }

    /** The codes of 0002: E1 the text, E2 a name, E3 the types, E4 a predicate that gives no boolean. */
    static String code(FeelNode node, String error) {
        return "0002 " + (node == null || OF_THE_TEXT.matcher(error).find() ? "E1"
                : error.startsWith("unknown field") ? "E2"
                : error.startsWith("the rule gives") ? "E4" : "E3");
    }
}
