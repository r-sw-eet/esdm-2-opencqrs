package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.check;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.load;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.object;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Vectors.value;

import io.github.rsweet.esdm2opencqrs.conformance.Differ;
import io.github.rsweet.esdm2opencqrs.conformance.Observations;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** The shared vectors of the generator itself: the conformance runner. */
class GeneratorVectorsTest {

    private static Map<String, String> captures(Map<String, Object> input) {
        Map<String, String> captures = new TreeMap<>();
        object(input.get("captures")).forEach((name, value) -> captures.put(name, (String) value));
        return captures;
    }

    // blueprint-test: V.runner-normalize
    @Test
    void runnerNormalize() {
        check(load("runner-normalize"), one -> value(Observations.normalize((String) one.input().get("endpoint"),
                (Boolean) one.input().get("sorted"), one.input().get("body"), captures(one.input()))));
    }

    // blueprint-test: V.runner-capture
    @Test
    void runnerCapture() {
        check(load("runner-capture"), one -> {
            Map<String, String> captures = captures(one.input());
            Observations.capture(object(one.input().get("step")), one.input().get("answer"), captures);
            return value(captures);
        });
    }

    private static List<Differ.Observed> observed(Object records) {
        return ((List<?>) records).stream().map(Vectors::object)
                .map(record -> new Differ.Observed((String) record.get("kind"), (String) record.get("key"), record.get("status"), record.get("body"))).toList();
    }

    // blueprint-test: V.runner-compare
    @Test
    void runnerCompare() {
        Vectors.Suite suite = load("runner-compare");
        check(suite, one -> {
            Differ differ = new Differ(new ArrayList<>((List<?>) suite.data().get("registry")), (String) one.input().get("target"));
            List<Differ.Divergence> found = differ.compare(observed(one.input().get("golden")), observed(one.input().get("got")));
            List<Map<String, Object>> divergences = found.stream().map(each -> Map.<String, Object>of("record", each.record(), "field", each.field(),
                    "golden", each.golden(), "got", each.got(), "masked", each.masked())).toList();
            return value(Map.of("passed", Differ.passed(found), "divergences", divergences));
        });
    }
}
