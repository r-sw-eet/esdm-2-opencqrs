package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The IDE rule on the emitted Java: javac {@code -Xlint:all} finds nothing in the runtime or in compiled FEEL rules. */
class EmittedLintTest {

    private static Map<String, String> runtime(boolean postgres) {
        return RuntimeHarness.sources(postgres, Map.of(
                "t.support.Dyn", Runtime.source("Dyn", "t"),
                "t.support.Text", Runtime.source("Text", "t")));
    }

    /** Catches runtime classes the linter flags, such as exceptions without a serialVersionUID. */
    @Test
    void theRuntimeOfBothStoresCompilesWithoutAWarning() {
        assertThat(InMemoryJava.warnings(runtime(false), "t.")).as("EventSourcingDB").isEmpty();
        assertThat(InMemoryJava.warnings(runtime(true), "t.")).as("PostgreSQL").isEmpty();
    }

    /** Catches casts to Object on what is Object already, e.g. {@code (Object) (Object) null} in a process rule. */
    @Test
    void compiledFeelRulesCarryNoRedundantCast() {
        FeelDyn feel = new FeelDyn("t", root -> switch (root) {
            case "next" -> "(Object) next";
            case "events" -> "(Object) events";
            default -> null;
        });
        List<String> rules = List.of(
                "if next.heldFor != null then {id: next.copyId, heldFor: next.heldFor} else null",
                "if next.heldFor = null then {id: next.copyId} else null",
                "count(events[type = \"loan-renewed\"]) <= 2",
                "count(events[type = \"a\"]) - count(events[type = \"b\"]) <= 1",
                "next.status in [\"open\", \"closed\", 3]");
        Map<String, String> sources = new LinkedHashMap<>(runtime(false));
        StringBuilder body = new StringBuilder("package t.feel;\npublic final class Rules {\n");
        for (int i = 0; i < rules.size(); i++) {
            body.append("    static Object rule").append(i).append("(java.util.Map<String, Object> next, java.util.List<Object> events) {\n")
                    .append("        return ").append(feel.value(Feel.parse(rules.get(i)))).append(";\n    }\n");
        }
        sources.put("t.feel.Rules", body.append("}\n").toString());

        assertThat(InMemoryJava.warnings(sources, "t.feel")).isEmpty();
    }
}
