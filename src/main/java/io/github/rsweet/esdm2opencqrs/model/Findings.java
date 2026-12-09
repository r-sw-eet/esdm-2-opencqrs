package io.github.rsweet.esdm2opencqrs.model;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** The messages of a gate; each begins with the code of its rule, such as {@code 0007 E2: }. */
public record Findings(List<String> errors, List<String> warnings) {

    public Findings() {
        this(new ArrayList<>(), new ArrayList<>());
    }

    public static Findings errors(List<String> errors) {
        return new Findings(errors, List.of());
    }

    public void error(String message) {
        errors.add(message);
    }

    public void warn(String message) {
        warnings.add(message);
    }

    public Findings add(Findings more) {
        errors.addAll(more.errors);
        warnings.addAll(more.warnings);
        return this;
    }

    public Findings distinct() {
        return new Findings(List.copyOf(new LinkedHashSet<>(errors)), List.copyOf(new LinkedHashSet<>(warnings)));
    }
}
