package io.github.rsweet.esdm2opencqrs.conformance;

import io.github.rsweet.esdm2opencqrs.model.Raw;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Compares normalized observations against the golden answers field by field (conformance README
 * step 7). A difference is masked only when a registry entry's endpoint and field globs match and,
 * when the entry is target-scoped, this target is listed. Anything else fails the run.
 */
public final class Differ {

    /** One answer: a step or a checkpoint under the key {@code "<METHOD> <path>#<name>"}. */
    public record Observed(String kind, String key, Object status, Object body) {

        static Observed of(Map<String, Object> record) {
            String kind = record.containsKey("step") ? "step" : "checkpoint";
            return new Observed(kind, Raw.string(record.get("endpoint"), "") + "#" + Raw.string(record.get(kind), ""),
                    record.get("status"), record.get("body"));
        }

        private Map<String, String> fields() {
            Map<String, String> out = new LinkedHashMap<>(Observations.flatten("body", body));
            out.put("status", Observations.canonical(status));
            return out;
        }
    }

    /** One field that differs, both sides as JSON text or {@code absent}. */
    public record Divergence(String record, String field, String golden, String got, boolean masked) {}

    private static final String ABSENT = "absent";

    private final List<Map<String, Object>> registered;
    private final String target;

    public Differ(List<Object> registered, String target) {
        this.registered = registered.stream().map(Raw::record).toList();
        this.target = target;
    }

    public static boolean passed(List<Divergence> divergences) {
        return divergences.stream().allMatch(Divergence::masked);
    }

    public List<Divergence> compare(List<Observed> golden, List<Observed> got) {
        Map<List<String>, Observed> expected = index(golden);
        Map<List<String>, Observed> actual = index(got);
        List<Divergence> out = new ArrayList<>();
        expected.forEach((key, want) -> {
            Observed have = actual.get(key);
            if (have == null) {
                out.add(new Divergence(want.key(), "record", "present", ABSENT, false));
                return;
            }
            Map<String, String> wanted = want.fields();
            Map<String, String> had = have.fields();
            TreeSet<String> names = new TreeSet<>(wanted.keySet());
            names.addAll(had.keySet());
            for (String name : names) {
                String left = wanted.getOrDefault(name, ABSENT);
                String right = had.getOrDefault(name, ABSENT);
                if (!left.equals(right)) {
                    out.add(new Divergence(want.key(), name, left, right, isRegistered(want.key(), name)));
                }
            }
        });
        actual.forEach((key, have) -> {
            if (!expected.containsKey(key)) {
                out.add(new Divergence(have.key(), "record", ABSENT, "present", false));
            }
        });
        return out;
    }

    public int report(List<Map<String, Object>> records, Map<String, Object> golden) {
        List<Observed> expected = new ArrayList<>();
        Raw.list(golden.get("steps")).forEach(record -> expected.add(Observed.of(Raw.record(record))));
        Raw.list(golden.get("checkpoints")).forEach(record -> expected.add(Observed.of(Raw.record(record))));
        List<Divergence> divergences = compare(expected, records.stream().map(Observed::of).toList());
        divergences.forEach(found -> System.out.println((found.masked() ? "  registered divergence  " : "  DIVERGENCE  ")
                + found.record() + " " + found.field() + ": golden=" + found.golden() + " got=" + found.got()));
        long masked = divergences.stream().filter(Divergence::masked).count();
        if (passed(divergences)) {
            System.out.println("\n[OK] " + expected.size() + " records match the golden answers (" + masked + " registered divergences).");
            return 0;
        }
        System.out.println("\n[FAIL] " + (divergences.size() - masked) + " unregistered divergences.");
        return 1;
    }

    private static Map<List<String>, Observed> index(List<Observed> records) {
        Map<List<String>, Observed> out = new LinkedHashMap<>();
        records.forEach(record -> out.put(List.of(record.kind(), record.key()), record));
        return out;
    }

    private boolean isRegistered(String key, String field) {
        return registered.stream()
                .filter(entry -> !entry.containsKey("targets") || Raw.list(entry.get("targets")).contains(target))
                .anyMatch(entry -> matches(Raw.string(entry.get("endpoint"), "*"), key) && matches(Raw.string(entry.get("field"), "*"), field));
    }

    private static boolean matches(String glob, String value) {
        return Pattern.matches("(?s)" + ("\\Q" + glob + "\\E").replace("*", "\\E.*\\Q"), value);
    }
}
