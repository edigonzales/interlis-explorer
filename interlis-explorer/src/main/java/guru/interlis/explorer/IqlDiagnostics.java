package guru.interlis.explorer;

import guru.interlis.explorer.Iql.Correction;
import guru.interlis.explorer.Iql.QueryException;
import guru.interlis.explorer.Iql.TextEdit;
import guru.interlis.model.CardinalityUpper;
import guru.interlis.model.CollectionType;
import guru.interlis.model.EnumerationType;
import guru.interlis.model.NumericType;
import guru.interlis.model.QualifiedName;
import guru.interlis.transfer.ObjectDescriptor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import static guru.interlis.explorer.IqlSyntax.*;

/** Builds model-dependent hints only after binding has failed. */
record IqlDiagnostics(IqlModel model, String text) {
    private static final int MAX_HINTS = 5;

    QueryException ambiguousSource(Path path, List<ObjectDescriptor> matches) {
        var qualified = source(path, matches, null);
        var choices = new ArrayList<>(qualified.corrections());
        var tokens = scan(text, true);
        // A context can change every class test, inner source or VIA binding in a statement.
        if (tokens.getFirst().is("USING") || path.segments().size() != 1
                || tokens.stream().filter(t -> t.is("FROM")).count() != 1
                || tokens.stream().anyMatch(t -> t.is("VIA") || t.is("OF"))) return qualified;
        if (choices.size() == MAX_HINTS) return qualified;
        var models = matches.stream().map(t -> t.name().declared().segments().getFirst()).sorted().toList();
        for (var name : models) {
            if (choices.size() == MAX_HINTS) break;
            if (java.util.Collections.frequency(models, name) != 1) continue;
            int start = tokens.getFirst().start();
            String clause = "USING " + name;
            choices.add(new Correction(clause, List.of(new TextEdit(start, start, clause + " "))));
        }
        return problem(path.first(), qualified.getMessage(), choices);
    }

    QueryException source(Path path, List<ObjectDescriptor> matches, List<ObjectDescriptor> related) {
        return source(path, matches, related, "class or association");
    }

    QueryException source(Path path, List<ObjectDescriptor> matches, List<ObjectDescriptor> related, String kind) {
        var sources = related == null ? model.sources() : related;
        return declaration(path, kind, matches.stream().map(t -> t.name().declared()).toList(),
                sources.stream().map(t -> t.name().declared()).toList(), "");
    }

    QueryException enumerationDomain(Path path, List<IqlModel.EnumDomain> matches, List<IqlModel.EnumDomain> domains) {
        return declaration(path, "enumeration domain", matches.stream().map(IqlModel.EnumDomain::name).toList(),
                domains.stream().map(IqlModel.EnumDomain::name).toList(),
                ". Use a domain name or a path such as Class->attribute");
    }

    private QueryException declaration(Path path, String kind, List<QualifiedName> matches,
                                       List<QualifiedName> sources, String hint) {
        var index = new IqlSpellings(model, sources);
        String name = path.name();
        if (!matches.isEmpty()) {
            var names = matches.stream().map(index::shortest).distinct().sorted().limit(MAX_HINTS).toList();
            return alternatives(text, path.first(), path.last().end(), "Ambiguous " + kind + " " + name
                    + ". Qualify the name with " + String.join(", ", names), names);
        }
        var candidates = sources.stream().map(n -> index.correction(n, path.segments().size())).toList();
        return suggest(path.first(), path.last().end(), "Unknown " + kind + " " + name + hint, name, candidates);
    }

    QueryException scalarElement(Token token, Collection<String> aliases) {
        return suggest(token, token.end(), "Use THIS for a scalar element or qualify an outer attribute",
                token.text(), aliases);
    }

    QueryException member(ObjectDescriptor owner, Token token, Collection<String> aliases) {
        return member(owner, token, aliases, false);
    }

    QueryException member(ObjectDescriptor owner, Token token, Collection<String> aliases, boolean selectAliases) {
        var candidates = new ArrayList<>(aliases);
        IqlModel.attributes(owner).forEach(a -> candidates.add(IqlModel.shortName(a)));
        model.roles(owner).forEach(r -> candidates.add(IqlModel.shortName(r.target())));
        var seen = new java.util.HashSet<String>();
        var ambiguous = new java.util.HashSet<String>();
        for (String name : candidates) {
            if (!seen.add(name) && !aliases.contains(name)) ambiguous.add(name);
        }
        candidates.removeAll(ambiguous);
        String message = selectAliases ? "Unknown attribute or SELECT alias " : "Unknown member ";
        return suggest(token, token.end(), message + token.text() + " on " + owner.name().declared(),
                token.text(), candidates);
    }

    QueryException association(ObjectDescriptor owner, Token token, List<IqlModel.Role> links) {
        if (!links.isEmpty()) {
            var paths = links.stream().map(r -> model.relationships.qualifiedPath(owner, r))
                    .distinct().sorted().limit(MAX_HINTS).toList();
            return alternatives(text, token, token.end(), "Ambiguous association access " + token.text()
                    + ". Choose the source role with " + String.join(" or ", paths), paths);
        }
        var names = model.roles(owner).stream().map(r -> r.name()).distinct()
                .filter(name -> model.relationships.links(owner, name).size() == 1).map(name -> "\\" + name).toList();
        return suggest(token, token.end(), "Unknown association access " + token.text(), token.text(), names);
    }

    QueryException collection(Query query, Path path, int index, IqlBinder.Type type) {
        var token = path.segments().get(index);
        var collection = type.value() instanceof CollectionType c ? c : null;
        var cardinality = collection == null ? type.role().cardinality() : collection.cardinality();
        String kind = collection != null ? collection.collectionKind().name()
                : type.role().link() ? "collection of association objects" : "multi-valued role";
        String upper = cardinality.upper() instanceof CardinalityUpper.Finite f ? f.value().toString() : "*";
        String message = token.text() + " is a " + kind + " with cardinality " + cardinality.lower() + ".." + upper;
        boolean selected = query.selections().stream().anyMatch(s -> s.expression() == path);
        message += selected
                ? ". Use EXPAND for one row per element, LEFT EXPAND to keep empty owners or ELEMENT_COUNT to count elements"
                : ". Use EXISTS with a collection filter to test whether an element matches, or EXPAND for one row per element";
        if (!path.selectors().isEmpty()) return token.error(message);
        int start = path.first().start();
        String prefix = text.substring(start, token.end());
        if (selected && query.expansions().isEmpty() && query.group().isEmpty()
                && query.groupAll() == null && !query.distinct() && !hasComment(prefix)
                && query.selections().stream().noneMatch(s -> containsAggregate(s.expression()))) {
            var words = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (var word : scan(text, true)) if (word.kind() == Kind.WORD) words.add(word.text());
            String alias = "e";
            for (int n = 2; words.contains(alias); n++) alias = "e" + n;
            int offset = (query.alias() == null ? query.source().last() : query.alias()).end();
            var reference = new TextEdit(start, token.end(), alias);
            var choices = new ArrayList<Correction>();
            for (var join : List.of("EXPAND", "LEFT EXPAND")) {
                String clause = join + " " + prefix + " AS " + alias;
                choices.add(new Correction(clause, List.of(reference, new TextEdit(offset, offset, " " + clause))));
            }
            return problem(token, message, choices);
        }
        if (query.filter() instanceof Comparison comparison && comparison.left() == path
                && comparison.right() instanceof Literal literal) {
            int end = literal.token().end();
            int next = path.segments().get(index + 1).start();
            // Parentheses around just one operand must not be moved across the filter boundary.
            String gap = text.substring(token.end(), next);
            String operands = text.substring(path.last().end(), literal.token().start());
            if (gap.strip().equals("->") && operands.strip().equals(text.substring(comparison.operator().start(), comparison.operator().end()))) {
                var edits = List.of(new TextEdit(start, start, "EXISTS("), new TextEdit(token.end(), next, "["),
                        new TextEdit(end, end, "])"));
                return problem(token, message, List.of(new Correction("Test matching elements with EXISTS", edits)));
            }
        }
        return token.error(message);
    }

    QueryException grouping(Query query, Token token) {
        String message = token.text() + " is selected alongside a group aggregate. Add GROUP BY ALL or group by the selected expressions";
        int offset = query.groupOffset();
        var edit = new TextEdit(offset, offset, " GROUP BY ALL");
        return problem(token, message, List.of(new Correction("Add GROUP BY ALL", List.of(edit))));
    }

    QueryException enumeration(EnumerationType type, Literal literal, boolean branch, Token operator) {
        String name = literal.value().toString();
        var candidates = new ArrayList<String>();
        for (int i = 0; i < type.values().size(); i++) {
            var path = type.values().get(i).path();
            if (branch || IqlModel.selectable(type, i)) candidates.add(path);
            else if (path.equals(name)) {
                String comparison = operator != null && (operator.is("!=") || operator.is("<>")) ? "NOT IN" : "IN";
                String message = "#" + name + " is an enumeration branch. Use " + comparison
                        + " #" + name + " to test the branch and its descendants";
                if (operator == null || !List.of("=", "!=", "<>").contains(operator.text())) {
                    return literal.token().error(message);
                }
                if (!literal.token().is("#") || !text.substring(operator.end(), literal.token().start()).isBlank()) {
                    return literal.token().error(message);
                }
                String before = Character.isWhitespace(text.charAt(operator.start() - 1)) ? "" : " ";
                String after = Character.isWhitespace(text.charAt(operator.end())) ? "" : " ";
                var edit = new TextEdit(operator.start(), operator.end(), before + comparison + after);
                return problem(literal.token(), message, List.of(new Correction("Use " + comparison + " for the branch",
                        List.of(edit))));
            }
        }
        return suggest(literal.token(), literal.token().end(), "Unknown enumeration " + (branch ? "node" : "value")
                + " #" + name, name, candidates);
    }

    QueryException quantities(Token token, IqlBinder.Type left, IqlBinder.Type right, String message) {
        return token.error(message + ". Left operand [" + quantity(left) + "], right operand [" + quantity(right) + "]");
    }

    private String quantity(IqlBinder.Type type) {
        if (type.metric() != null) return type.metric() == IqlBinder.Metric.METRES ? "m" : "m²";
        if (!(type.value() instanceof NumericType number)) return "unitless";
        var range = number.range();
        return range.unit().map(model::symbolName).orElse("unitless")
                + range.referenceSystem().map(r -> ", " + model.symbolName(r.target())
                + (r.axis().isPresent() ? " axis " + r.axis().getAsInt() : "")
                + r.startBasket().map(b -> " in " + model.symbolName(b)).orElse("")).orElse("")
                + (range.circular() ? ", circular" : "")
                + (range.direction() == guru.interlis.model.NumericDirection.NONE ? "" : ", " + range.direction());
    }

    static QueryException unknownContext(String text, Token token, String kind, List<String> choices) {
        return suggest(text, token, token.end(), "Unknown " + kind + " " + token.text(), token.text(), choices);
    }

    private record Candidate(String name, int score) {}

    private QueryException suggest(Token token, int end, String message, String name, Collection<String> candidates) {
        return suggest(text, token, end, message, name, candidates);
    }

    private static QueryException suggest(String text, Token token, int end, String message,
                                          String name, Collection<String> candidates) {
        String search = name.toLowerCase(Locale.ROOT);
        int limit = Math.min(3, (search.length() + 2) / 3);
        var ranked = new ArrayList<Candidate>();
        for (var candidate : candidates) {
            String key = candidate.toLowerCase(Locale.ROOT);
            if (!search.contains(".")) key = key.substring(key.lastIndexOf('.') + 1);
            int score = distance(search, key, limit);
            if (score <= limit || search.length() >= 2 && key.startsWith(search)) {
                ranked.add(new Candidate(candidate, score));
            }
        }
        int best = ranked.stream().mapToInt(Candidate::score).min().orElse(limit);
        var names = ranked.stream().filter(c -> best > 1 || c.score() == best)
                .sorted(Comparator.comparingInt(Candidate::score).thenComparing(Candidate::name))
                .map(Candidate::name).distinct().limit(MAX_HINTS).toList();
        if (names.isEmpty()) return token.error(message);
        return alternatives(text, token, end, message + ". Did you mean " + String.join(", ", names) + "?", names);
    }

    private static QueryException alternatives(String text, Token token, int end, String message, List<String> names) {
        String original = text.substring(token.start(), end);
        if (original.startsWith(":") || hasComment(original)) return token.error(message);
        var edits = names.stream().map(name -> token.is("#") ? "#" + name : name)
                .map(value -> new Correction("Use " + value, List.of(new TextEdit(token.start(), end, value)))).toList();
        return problem(token, message, edits);
    }

    static boolean hasComment(String source) {
        return source.contains("!!") || source.contains("/*");
    }

    private static QueryException problem(Token token, String message, List<Correction> alternatives) {
        return new QueryException(Iql.Code.BINDING, message, token.start(), token.end(), alternatives);
    }

    // Banded edit distance with adjacent transpositions. Stop once no alignment can qualify.
    private static int distance(String a, String b, int limit) {
        int out = limit + 1;
        if (Math.abs(a.length() - b.length()) > limit) return out;
        int[] older = new int[b.length() + 1], last = new int[b.length() + 1], row = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) last[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int start = Math.max(1, i - limit), end = Math.min(i + limit, b.length());
            row[start - 1] = start == 1 ? i : out;
            if (end < b.length()) row[end + 1] = out;
            int best = row[start - 1];
            for (int j = start; j <= end; j++) {
                row[j] = Math.min(1 + Math.min(row[j - 1], last[j]),
                        last[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
                    row[j] = Math.min(row[j], older[j - 2] + 1);
                }
                best = Math.min(best, row[j]);
            }
            if (best > limit) return out;
            var swap = older;
            older = last;
            last = row;
            row = swap;
        }
        return last[b.length()];
    }
}
