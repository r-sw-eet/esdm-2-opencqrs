package io.github.rsweet.esdm2opencqrs.plan;

import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.ReadModel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The search settings of a read model (proposal 0009).
 *
 * @param prefix the shortest word that matches a beginning, 0 when that is off
 * @param typos the word lengths from which one and two typos are allowed, empty when that is off
 * @param prefixFields the fields whose words are cut at a verb prefix, null when that is off
 * @param geo the columns of latitude and longitude, empty without a point
 */
public record SearchPlan(
        List<SearchField> fields,
        int prefix,
        List<Integer> typos,
        boolean secondSpelling,
        Map<String, List<String>> synonyms,
        boolean stemming,
        List<String> prefixFields,
        List<String> geo) {

    public record SearchField(String name, double weight) {}

    private static final String NAMESPACE = "esdm-extensions.io/";
    private static final String FIELDS = NAMESPACE + "search-fields";
    private static final String GEO_POINT = NAMESPACE + "geo-point";
    private static final List<String> SETTINGS = Stream.of(
            "search-prefix", "search-typos", "search-second-spelling", "search-synonyms", "search-stemming", "search-prefixes")
            .map(NAMESPACE::concat).toList();

    private static final Pattern WEIGHT = Pattern.compile("[0-9]+(\\.[0-9]+)?");
    private static final Pattern WHOLE = Pattern.compile("[1-9][0-9]{0,8}");
    private static final Pattern TWO_WHOLE = Pattern.compile("\\s*([1-9][0-9]{0,8})\\s*,\\s*([1-9][0-9]{0,8})\\s*");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{Nd}]+");
    private static final Pattern BRANCHES = Pattern.compile("branches(?:\\s*:\\s*(.+))?");

    /** The plan of a read model, null when it is no search index with fields. */
    public static SearchPlan of(ReadModel readModel) {
        return of(readModel, new Findings());
    }

    static boolean isTexts(Field column) {
        return column != null && (column.jsonType().equals("string")
                || column.isCollection() && column.element() != null && column.element().jsonType().equals("string"));
    }

    static List<String> split(String text) {
        return Arrays.stream(text.split(",")).map(String::trim).filter(part -> !part.isEmpty()).toList();
    }

    static SearchPlan of(ReadModel readModel, Findings findings) {
        String at = ": read model \"" + readModel.name() + "\": ";
        String fields = readModel.annotation(FIELDS);
        boolean index = "search-index".equals(readModel.paradigm());
        if (!index && (fields != null || readModel.annotation(GEO_POINT) != null)) {
            findings.error("0009 E1" + at + "search-fields or geo-point without the paradigm search-index");
            return null;
        }
        if (fields == null) {
            if (index) {
                findings.warn("0009 W1" + at + "search-index without search-fields");
            }
            SETTINGS.stream().filter(setting -> readModel.annotation(setting) != null)
                    .forEach(setting -> findings.error("0009 E9" + at + "\"" + setting + "\" without search-fields"));
            return null;
        }

        String prefix = setting(readModel, "search-prefix", "3");
        boolean noPrefix = prefix.equals("off");
        if (!noPrefix && !WHOLE.matcher(prefix).matches()) {
            findings.error("0009 E9" + at + "search-prefix \"" + prefix + "\" is not a whole number or off");
            noPrefix = true;
        }
        String typos = setting(readModel, "search-typos", "5, 9");
        Matcher limits = TWO_WHOLE.matcher(typos);
        List<Integer> lengths = limits.matches() ? List.of(Integer.parseInt(limits.group(1)), Integer.parseInt(limits.group(2))) : List.of();
        if (!typos.equals("off") && (lengths.isEmpty() || lengths.getFirst() > lengths.getLast())) {
            findings.error("0009 E9" + at + "search-typos \"" + typos + "\" is not \"a, b\" with 1 <= a <= b, or off");
        }
        String second = setting(readModel, "search-second-spelling", "on");
        if (!second.equals("on") && !second.equals("off")) {
            findings.error("0009 E9" + at + "search-second-spelling \"" + second + "\" is neither on nor off");
        }
        String stemming = setting(readModel, "search-stemming", "off");
        if (!stemming.equals("off") && !stemming.equals("light")) {
            findings.error("0009 E9" + at + "search-stemming \"" + stemming + "\" is neither off nor light");
        }
        return new SearchPlan(
                fields(readModel, fields, at, findings),
                noPrefix ? 0 : Integer.parseInt(prefix),
                lengths,
                !second.equals("off"),
                synonyms(setting(readModel, "search-synonyms", ""), at, findings),
                stemming.equals("light"),
                prefixFields(readModel, setting(readModel, "search-prefixes", ""), at, findings),
                geo(readModel, at, findings));
    }

    private static String setting(ReadModel readModel, String name, String missing) {
        String given = readModel.annotation(NAMESPACE + name);
        return given == null ? missing : given;
    }

    private static List<SearchField> fields(ReadModel readModel, String raw, String at, Findings findings) {
        List<SearchField> fields = new ArrayList<>();
        for (String part : split(raw)) {
            String[] sides = part.split("\\^", 2);
            String weight = sides.length == 1 ? "1" : sides[1].trim();
            if (!isTexts(readModel.columns().field(sides[0]))) {
                findings.error("0009 E2" + at + "search field \"" + sides[0] + "\" is not a string or string array of \"" + readModel.name() + "\"");
            } else if (!WEIGHT.matcher(weight).matches() || Double.parseDouble(weight) <= 0 || Double.parseDouble(weight) * 2 % 1 != 0) {
                findings.error("0009 E2" + at + "weight of \"" + sides[0] + "\" is not a positive multiple of 0.5");
            } else {
                fields.add(new SearchField(sides[0], Double.parseDouble(weight)));
            }
        }
        return fields;
    }

    private static Map<String, List<String>> synonyms(String raw, String at, Findings findings) {
        Map<String, List<String>> synonyms = new LinkedHashMap<>();
        raw.lines().map(String::trim).filter(line -> !line.isEmpty()).forEach(line -> {
            int equals = line.indexOf('=');
            List<String> words = equals < 0 ? List.of() : Stream.concat(Stream.of(line.substring(0, equals)),
                    Arrays.stream(line.substring(equals + 1).split(",", -1))).map(String::trim).toList();
            if (words.isEmpty() || !words.stream().allMatch(word -> WORD.matcher(word).matches())) {
                findings.error("0009 E9" + at + "search-synonyms entry \"" + line + "\" is not \"a = b, c\" of words");
            } else {
                synonyms.computeIfAbsent(words.getFirst(), word -> new ArrayList<>()).addAll(words.subList(1, words.size()));
            }
        });
        return synonyms;
    }

    private static List<String> prefixFields(ReadModel readModel, String raw, String at, Findings findings) {
        if (raw.isEmpty()) {
            return null;
        }
        Matcher branches = BRANCHES.matcher(raw.trim());
        if (!branches.matches()) {
            findings.error("0009 E9" + at + "search-prefixes \"" + raw + "\" is not \"branches\" or \"branches: <fields>\"");
            return null;
        }
        List<String> fields = split(branches.group(1) == null ? "branchTitles" : branches.group(1)).stream().filter(readModel.columns()::has).toList();
        if (fields.isEmpty()) {
            findings.error("0009 E9" + at + "search-prefixes names no field of \"" + readModel.name() + "\"");
        }
        return fields;
    }

    private static List<String> geo(ReadModel readModel, String at, Findings findings) {
        String raw = readModel.annotation(GEO_POINT);
        if (raw == null) {
            return List.of();
        }
        List<String> point = Arrays.stream(raw.split(",", -1)).map(String::trim).toList();
        for (String name : point) {
            Field column = readModel.columns().field(name);
            if (column == null || !column.jsonType().equals("number") || !column.required()) {
                findings.error("0009 E7" + at + "geo-point field \"" + name + "\" is not a required number");
            }
        }
        if (point.size() != 2) {
            findings.error("0009 E7" + at + "geo-point names " + point.size() + " fields, not two");
            return List.of();
        }
        return point;
    }
}
