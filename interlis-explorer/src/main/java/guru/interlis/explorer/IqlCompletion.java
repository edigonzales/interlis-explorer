package guru.interlis.explorer;

import guru.interlis.model.CollectionKind;
import guru.interlis.model.CollectionType;
import guru.interlis.model.CoordinateType;
import guru.interlis.model.EnumerationType;
import guru.interlis.explorer.IqlBinder.Argument;
import guru.interlis.model.QualifiedName;
import guru.interlis.model.ReferenceType;
import guru.interlis.model.StructureValueType;
import guru.interlis.model.SymbolId;
import guru.interlis.model.SymbolKind;
import guru.interlis.model.TypeDescriptor;
import guru.interlis.transfer.ObjectDescriptor;
import guru.interlis.transfer.TransferPlan;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static guru.interlis.explorer.IqlModel.shortName;

final class IqlCompletion {
    private record Prefix(List<String> qualifiers, int left) {}
    private record Source(ObjectDescriptor type, TypeDescriptor value, String alias, String description,
                          IqlBinder.Type container) {
        IqlBinder.Type context() {
            return type == null ? null : IqlBinder.Type.object(type).inside(container);
        }
        Source(ObjectDescriptor type, String alias) {
            this(type, null, alias, "Alias of " + type.name().declared(), null);
        }
    }
    private record Root(Source source, int from, int next) {}
    private record CollectionTarget(ObjectDescriptor type, TypeDescriptor value, String description, boolean ordered,
                                    ObjectDescriptor association, IqlBinder.Type container) {
        Source as(String alias) { return new Source(type, value, alias, description, container); }
    }
    private record Expansion(List<Source> visible, Source previous, int keyword, int pathEnd, CollectionTarget target,
                             Source element, int aliasEnd, Source position, boolean hasPosition, int next, Source link) {}
    private final Map<String, IqlBinder.Projection> aliases = new LinkedHashMap<>();
    private final IqlCatalog descriptions;

    static final List<String> KEYWORDS = List.of("SELECT", "CASE", "WHEN", "THEN", "ELSE", "END", "FROM", "AS", "WHERE", "AND", "OR", "NOT", "IS", "OF",
            "LEFT", "EXPAND", "IN", "BETWEEN", "MISSING", "DEFINED", "UNDEFINED", "UNRESOLVED", "INCOMPATIBLE", "INVALID", "#true", "#false", "EXISTS", "IS_DUPLICATE", "INTERSECTS",
            "WITHIN_DISTANCE", "WITHIN", "DISJOINT", "ONLY", "DISTINCT", "MIN", "MAX", "SUM", "AVG", "CONTAINS", "STARTS_WITH", "COUNT", "GROUP", "HAVING", "ORDER", "BY", "ASC", "DESC", "LIMIT");

    private final IqlModel model;
    private final List<IqlSyntax.Token> tokens;
    private final Map<String, Iql.Completion> matches = new LinkedHashMap<>();
    private final int start;
    private final int end;
    private final int cursor;
    private final String word;
    private final boolean inLiteralOrComment;

    private final String text;
    private final int statement;

    IqlCompletion(TransferPlan plan, String text, int caret) {
        this.text = text;
        var scanned = IqlSyntax.scan(text, false, true);
        inLiteralOrComment = scanned.stream().anyMatch(token ->
                (token.kind() == IqlSyntax.Kind.STRING || token.kind() == IqlSyntax.Kind.COMMENT)
                        && token.start() < caret && (caret < token.end() || caret == token.end() && !token.closed()));
        tokens = pathTokens(scanned.stream()
                .filter(token -> token.kind() != IqlSyntax.Kind.COMMENT && token.kind() != IqlSyntax.Kind.END).toList());
        if (at(0, "USING") && wordAt(1)) {
            var names = new ArrayList<IqlSyntax.Token>();
            names.add(tokens.get(1));
            if (at(2, ".") && wordAt(3)) names.add(tokens.get(3));
            model = plan == null ? null : new IqlModel(plan, new IqlSyntax.Path(names));
            statement = names.size() == 1 ? 2 : 4;
        } else {
            model = plan == null ? null : new IqlModel(plan, null);
            statement = 0;
        }
        descriptions = model == null ? null : new IqlCatalog(model, text, 0, guru.interlis.execution.CancellationToken.none());
        int position = 0;
        while (position < tokens.size() && precedesCaret(tokens.get(position), caret)) position++;
        IqlSyntax.Token current = position < tokens.size() ? tokens.get(position) : null;
        if (current != null && current.kind() == IqlSyntax.Kind.WORD && current.start() <= caret) {
            start = current.start();
            end = current.end();
        } else {
            start = end = caret;
        }
        cursor = position;
        word = text.substring(start, caret);
    }

    // Keep a partially entered association access replaceable as a single word.
    private static List<IqlSyntax.Token> pathTokens(List<IqlSyntax.Token> input) {
        var result = new ArrayList<IqlSyntax.Token>();
        for (int i = 0; i < input.size(); i++) {
            var token = input.get(i);
            if (token.is("\\")) {
                var last = i + 1 < input.size() && input.get(i + 1).kind() == IqlSyntax.Kind.WORD
                        && input.get(i + 1).start() == token.end() ? input.get(++i) : token;
                token = new IqlSyntax.Token(IqlSyntax.Kind.WORD, last == token ? "\\" : "\\" + last.text(),
                        token.start(), last.end());
            }
            result.add(token);
        }
        return result;
    }

    private static boolean precedesCaret(IqlSyntax.Token token, int caret) {
        // At a boundary, keep a completed word or advance past punctuation to the next word.
        return token.end() < caret || token.end() == caret
                && token.kind() != IqlSyntax.Kind.WORD && token.closed();
    }

    private boolean catalogSource() {
        if (!at(statement, "SELECT")) return false;
        for (int i = statement + 1; i < tokens.size(); i++) {
            if (!at(i, "FROM") || !at(i + 1, "(")) continue;
            if (cursor == i + 2) {
                suggest("SHOW", "Model listing");
                suggest("DESCRIBE", "Model members");
                suggest("PROFILE", "Data profile");
                return true;
            }
            int end = i + 2;
            while (end < tokens.size() && !at(end, ")")) end++;
            if (cursor > i + 1 && cursor <= end) {
                int start = i + 2;
                if (at(start, "SHOW") && cursor == start + 1) {
                    for (var listing : IqlSyntax.Listing.values()) {
                        if (listing != IqlSyntax.Listing.DESCRIBE && listing != IqlSyntax.Listing.PROFILE) suggest(listing.name(), "Model information");
                    }
                } else if (at(start, "PROFILE")) {
                    catalogSuggestions(prefix(), start + 1, IqlSyntax.Listing.PROFILE);
                } else if (at(start, "DESCRIBE")) {
                    catalogSuggestions(prefix(), start + 1, IqlSyntax.Listing.DESCRIBE);
                } else if (at(start + 1, "ENUM") || at(start + 1, "RELATIONSHIPS")) {
                    catalogSuggestions(prefix(), start + 2, at(start + 1, "ENUM")
                            ? IqlSyntax.Listing.ENUM : IqlSyntax.Listing.RELATIONSHIPS);
                }
                return true;
            }
            if (end == tokens.size() || model == null) return true;
            try {
                String command = text.substring(tokens.get(i + 2).start(), tokens.get(end).start());
                if (IqlSyntax.parse(command, Map.of()).body() instanceof IqlSyntax.Catalog catalog) {
                    var schema = new IqlCatalog(model, command, 0, guru.interlis.execution.CancellationToken.none());
                    var fields = schema.columns(catalog);
                    for (var column : fields) suggest(column.name(), column.kind().name());
                    if (!at(cursor - 1, "->")) {
                        for (var keyword : List.of("WHERE", "GROUP BY", "ORDER BY", "LIMIT", "CASE", "COUNT")) {
                            suggest(keyword, "Catalog query");
                        }
                    }
                }
            } catch (Iql.QueryException incomplete) {
                // A partial catalog name has no stable column set yet.
            }
            return true;
        }
        return false;
    }

    private void statementSuggestions() {
        suggest("SELECT", "IQL query");
        suggest("SHOW", "Model information");
        suggest("PROFILE", "Data profile");
        suggest("DESCRIBE", "Effective attributes and roles");
    }

    List<Iql.Completion> suggestions() {
        if (inLiteralOrComment) return List.of();
        if (cursor == 0) {
            statementSuggestions();
            suggest("USING", "Model or topic context");
            return List.copyOf(matches.values());
        }
        if (at(0, "USING")) {
            if (cursor == 1) {
                if (model != null) model.modelNames().forEach(name -> suggest(name, "Model"));
                return List.copyOf(matches.values());
            }
            if (at(2, ".") && cursor == 3) {
                if (model != null) model.topicNames(tokens.get(1).text()).forEach(name -> suggest(name, "Topic"));
                return List.copyOf(matches.values());
            }
            if (cursor == statement) {
                statementSuggestions();
                return List.copyOf(matches.values());
            }
        }
        if (catalogSource()) return List.copyOf(matches.values());
        if (at(cursor - 2, "ELEMENT_COUNT") && at(cursor - 1, "(")) suggest("DISTINCT", "Distinct scalar values");
        int unit = cursor;
        while (unit >= 2 && at(unit - 1, ".") && wordAt(unit - 2)) unit -= 2;
        if (at(unit - 1, ",") && at(argumentStart(unit - 1) - 1, "CONVERT_UNIT")
                || at(unit - 1, "[") && unit >= 2
                && (tokens.get(unit - 2).kind() == IqlSyntax.Kind.NUMBER || at(unit - 3, ":"))) {
            if (model != null) {
                if (unit < cursor) suggestUnits(prefix());
                else unitSuggestions(unit);
            }
            return List.copyOf(matches.values());
        }
        if (at(cursor - 2, "INTERLIS") && at(cursor - 1, ".")) {
            for (var builtin : IqlBuiltin.values()) suggest(builtin.spelling, builtin.description);
            return List.copyOf(matches.values());
        }
        Prefix prefix = prefix();
        if (at(statement, "SHOW")) {
            if (cursor == statement + 1) {
                for (var listing : IqlSyntax.Listing.values()) {
                    if (listing != IqlSyntax.Listing.DESCRIBE && listing != IqlSyntax.Listing.PROFILE) suggest(listing.name(), "Model information");
                }
            } else if (at(statement + 1, "CLASSES")) {
                if (cursor == statement + 2) suggest("WITH COUNTS", "Include class populations");
                if (cursor == statement + 3 && at(statement + 2, "WITH")) suggest("COUNTS", "Include class populations");
            } else if (at(statement + 1, "RELATIONSHIPS")) {
                catalogSuggestions(prefix, statement + 2, IqlSyntax.Listing.RELATIONSHIPS);
            } else if (at(statement + 1, "ENUM")) {
                catalogSuggestions(prefix, statement + 2, IqlSyntax.Listing.ENUM);
            }
            return List.copyOf(matches.values());
        }
        if (at(statement, "PROFILE")) {
            catalogSuggestions(prefix, statement + 1, IqlSyntax.Listing.PROFILE);
            return List.copyOf(matches.values());
        }
        if (at(statement, "DESCRIBE")) {
            catalogSuggestions(prefix, statement + 1, IqlSyntax.Listing.DESCRIBE);
            return List.copyOf(matches.values());
        }
        if (at(prefix.left() - 1, ">") && (at(prefix.left() - 2, ",") || at(prefix.left() - 2, "(")
                || at(prefix.left() - 2, "==") || at(prefix.left() - 2, "<>") || at(prefix.left() - 2, "!=")
                || at(prefix.left() - 2, "SELECT"))) {
            if (model != null) sourceSuggestions(prefix, model.classValues(null));
            return List.copyOf(matches.values());
        }
        int of = prefix.left() - (at(prefix.left() - 1, "ONLY") ? 2 : 1);
        if (at(of, "OF") && (at(of - 1, "IS") || at(of - 1, "NOT") && at(of - 2, "IS"))) {
            if (model == null) return List.of();
            Root root = source();
            if (root == null) return List.of();
            int object = of - (at(of - 1, "NOT") ? 3 : 2);
            while (separator(object - 1) && wordAt(object - 2)) object -= 2;
            var names = new ArrayList<String>();
            if (!wordAt(object)) return List.of();
            path(object, names);
            if (names.isEmpty()) return List.of();
            var owner = follow(scopesUntil(root.source(), expansions(root), cursor), names);
            if (of == prefix.left() - 1 && prefix.qualifiers().isEmpty()) suggest("ONLY", "Exact class");
            sourceSuggestions(prefix, model.relatedSources(owner));
            return List.copyOf(matches.values());
        }
        if (at(prefix.left() - 1, "FROM") || at(prefix.left() - 1, "ONLY")) {
            if (model != null) sourceSuggestions(prefix, model.sources());
            return List.copyOf(matches.values());
        }

        if (prefix.qualifiers().isEmpty() && at(cursor - 1, "LEFT")) {
            suggest("EXPAND", "IQL keyword");
            return List.copyOf(matches.values());
        }
        if (prefix.qualifiers().isEmpty() && (at(cursor - 1, "GROUP") || at(cursor - 1, "ORDER"))) {
            suggest("BY", "IQL keyword");
            return List.copyOf(matches.values());
        }
        Root root = model == null ? null : source();
        if (root != null) {
            var expansions = expansions(root);
            int bracket = openBracket(cursor);
            if (bracket >= 0 && prefix.left() == bracket + 1 && at(bracket + 2, ".")) {
                var names = before(bracket).qualifiers();
                var owner = names.isEmpty() ? null : owner(scopesUntil(root.source(), expansions, bracket), names);
                if (owner != null) {
                    var links = model.relationships.outgoing(owner, names.getLast());
                    sourceSuggestions(prefix, links.stream().map(IqlModel.Role::association).toList());
                }
                return List.copyOf(matches.values());
            }
            int quantifier = Math.max(openCall("ALL"), openCall("EXISTS"));
            if (quantifier >= 0 && at(quantifier + 1, "FROM")) quantifier = -1;
            boolean elementCondition = bracket >= 0 || quantifier >= 0;
            if (!elementCondition) {
                bindAliases(root, expansions);
            }
            boolean rowCondition = elementCondition || openCall("COUNT_IF") >= 0;
            for (var expansion : expansions) {
                if (prefix.left() == expansion.keyword() + 1) {
                    expansionPathSuggestions(prefix, expansion);
                    return List.copyOf(matches.values());
                }
                if (bracket < 0 && completeExpansionDeclaration(expansion, prefix)) return List.copyOf(matches.values());
            }
            if (prefix.qualifiers().isEmpty() && at(cursor - 2, "GROUP") && at(cursor - 1, "BY")) {
                suggest("ALL", "Group by the selected non-aggregate expressions");
            }
            if (prefix.qualifiers().isEmpty() && cursor == root.next() && expansions.isEmpty()) {
                nextClauseSuggestions();
            }
            var visible = scopesUntil(root.source(), expansions, cursor);
            if (quantifier >= 0 && prefix.qualifiers().isEmpty()) {
                var names = new ArrayList<String>();
                int next = path(quantifier + 1, names);
                boolean alias = at(next, "AS") && wordAt(next + 1) && cursor == next + 2;
                if ((cursor == next || alias) && collection(visible, names) != null) {
                    if (!alias) suggest("AS", "Element alias");
                    suggest("WHERE", at(quantifier - 1, "ALL") ? "Condition for every selected element"
                            : "Condition for a matching element");
                    return List.copyOf(matches.values());
                }
            }
            if (bracket >= 0 && cursor == bracket + 1) {
                var names = before(bracket).qualifiers();
                var outer = scopesUntil(root.source(), expansions, bracket);
                if (!names.isEmpty()) {
                    var owner = owner(outer, names);
                    if (owner != null) for (var link : model.relationships.outgoing(owner, names.getLast())) {
                        suggest(model.relationships.qualifiedName(owner, link), "Association from " + names.getLast());
                    }
                }
                var value = attributeType(visible, before(bracket).qualifiers());
                if (value instanceof CoordinateType coord && !coord.multiCoordinate()) {
                    for (int i = 1; i <= coord.dimensions(); i++) suggest(Integer.toString(i), "Coordinate axis");
                    return List.copyOf(matches.values());
                }
                var current = visible.getLast();
                if (visible.size() < 2 || !current.alias().equals("THIS")) return List.copyOf(matches.values());
                var path = before(bracket);
                var target = collection(visible.subList(0, visible.size() - 1), path.qualifiers());
                if (target != null && target.ordered()) {
                    suggest("FIRST", "First position");
                    suggest("LAST", "Last position");
                }
                int start = path.left();
                if (start < root.from() && !at(start - 1, "(")) return List.copyOf(matches.values());
            }
            if (prefix.qualifiers().isEmpty() && predicateSuggestions(visible, rowCondition)) {
                return List.copyOf(matches.values());
            }
            if (stateSuggestions(prefix) || enumerationSuggestions(prefix, visible) || completeSpatialAnchor(prefix, visible)) {
                return List.copyOf(matches.values());
            }
            if (prefix.left() < root.from() && prefix.qualifiers().size() == 1 && word.isEmpty() && start == end
                    && (at(prefix.left() - 1, "SELECT") || at(prefix.left() - 1, ",") || at(prefix.left() - 1, "DISTINCT"))) {
                var source = alias(visible, prefix.qualifiers().getFirst());
                if (source != null && source.type() != null) suggest("*", "All transferable slots of " + source.alias());
            }
            if (bracket < 0 && openCall("ALL") < 0 && at(cursor - 1, "(") && at(cursor - 2, "EXISTS")) suggest("FROM", "Independent spatial source");
            int operator = prefix.left() - 1;
            if ((at(operator, "==") || at(operator, "<>") || at(operator, "!="))
                    && objectOperand(visible, before(operator).qualifiers())) {
                pathSuggestions(prefix, visible, Argument.OBJECT_ALIAS);
                return List.copyOf(matches.values());
            }
            var kind = fieldKind(prefix);
            if (!elementCondition && prefix.qualifiers().isEmpty()) selectAliasSuggestions(kind);
            pathSuggestions(prefix, visible, kind);
            if (rowCondition && prefix.qualifiers().isEmpty() && kind == Argument.ANY) {
                IqlSyntax.VALUE_FUNCTIONS.forEach(this::suggestFunction);
                if (!elementCondition) suggest("IS_DUPLICATE", "Duplicate key");
                for (String op : List.of("EXISTS", "ALL", "NOT", "DEFINED", "CASE", "CONTAINS", "STARTS_WITH", "INTERSECTS",
                        "WITHIN", "WITHIN_DISTANCE", "DISJOINT")) suggest(op, "Element predicate");
                return List.copyOf(matches.values());
            }
            if (kind != Argument.ANY) return List.copyOf(matches.values());
        }
        if (prefix.qualifiers().isEmpty()) {
            if (root == null || cursor < root.from()) suggest("GEOMETRY", "IQL projection");
            IqlSyntax.VALUE_FUNCTIONS.forEach(this::suggestFunction);
            suggest("ALL", "All elements satisfy a condition");
            if (root == null || cursor < root.from() || at(cursor - 1, "HAVING")) {
                suggest("COUNT_IF", "Count rows satisfying a condition");
            }
            KEYWORDS.forEach(keyword -> suggest(keyword, "IQL keyword"));
        }
        return List.copyOf(matches.values());
    }

    private void suggestFunction(String name) {
        suggest(name, switch (name) {
            case "CONVERT_UNIT" -> "Convert a quantity to the specified model unit.";
            case "ELEMENT_COUNT" -> "Count reachable occurrences, including duplicates.";
            case "STATE" -> "Inspect the transfer state of an original attribute or role.";
            case "ENUM_ORDER" -> "One-based position in the effective enumeration.";
            default -> "IQL function";
        });
    }

    private void unitSuggestions(int first) {
        var units = model.units();
        if (first < cursor) {
            var path = new StringBuilder();
            for (int i = first; i < cursor; i++) path.append(tokens.get(i).text());
            String qualifier = path.toString();
            for (var name : units.keySet()) {
                if (name.startsWith(qualifier)) {
                    String remaining = name.substring(qualifier.length());
                    int dot = remaining.indexOf('.');
                    suggest(dot < 0 ? remaining : remaining.substring(0, dot), "Unit");
                }
            }
            return;
        }

        var matchingShortNames = new LinkedHashMap<String, List<Map.Entry<String, SymbolId>>>();
        for (var unit : units.entrySet()) {
            String name = unit.getKey();
            String shortName = name.substring(name.lastIndexOf('.') + 1);
            if (startsWithWord(shortName)) {
                matchingShortNames.computeIfAbsent(shortName, ignored -> new ArrayList<>()).add(unit);
            }
            suggest(name, "Unit");
        }
        matchingShortNames.forEach((shortName, candidates) -> {
            if (model.contextUnit(units, shortName) != null
                    || candidates.stream().map(Map.Entry::getValue).distinct().limit(2).count() == 1) {
                suggest(shortName, "Unit");
            } else {
                candidates.forEach(unit -> suggestMatching(shortName, unit.getKey(), "Unit"));
            }
        });
    }

    private void enumDomainSuggestions(Prefix prefix) {
        var names = model.enumerationDomains().stream().map(IqlModel.EnumDomain::name).toList();
        var index = new IqlSpellings(model, names);
        for (var name : names) declaration(prefix, name, index, "Enumeration domain");
    }

    private void catalogSuggestions(Prefix prefix, int first, IqlSyntax.Listing listing) {
        if (model == null || prefix.left() != first) return;
        boolean profile = listing == IqlSyntax.Listing.PROFILE;
        var names = new ArrayList<IqlSyntax.Token>();
        int root = 0;
        for (int i = first; i < cursor; i += 2) {
            if (!wordAt(i) || !separator(i + 1)) return;
            names.add(tokens.get(i));
            if (at(i + 1, "->")) {
                if (root == 0) root = names.size();
            } else if (root != 0) return;
        }
        if (root == 0) {
            if (listing == IqlSyntax.Listing.ENUM) enumDomainSuggestions(prefix);
            var types = model.describable(null);
            if (profile) {
                var index = IqlSpellings.objects(model, types);
                for (var type : types) {
                    if (type.kind() == SymbolKind.CLASS) declaration(prefix, type.name().declared(), index, "Class");
                }
            } else sourceSuggestions(prefix, types);
            return;
        }
        try {
            var owner = IqlCatalogPath.resolve(model, new IqlDiagnostics(model, text),
                    new IqlSyntax.Path(names, Map.of(), root)).target(model);
            if (owner == null) return;
            for (var member : model.members(owner)) {
                if (model.member(owner, member.name()).isEmpty()) continue;
                if (profile) {
                    if (member instanceof IqlModel.Attribute attr && attr.type() instanceof EnumerationType) {
                        suggest(member.name(), "Enumeration profile");
                    }
                    continue;
                }
                if (listing == IqlSyntax.Listing.ENUM && member instanceof IqlModel.Attribute attr
                        && model.elementType(attr) instanceof EnumerationType) {
                    suggest(member.name(), "Enumeration");
                    continue;
                }
                if (listing != IqlSyntax.Listing.DESCRIBE && model.elementTarget(member).isEmpty()) continue;
                if (member instanceof IqlModel.Role) suggest(member.name(), "Role");
                else suggest(member.name(), ((IqlModel.Attribute) member).type().kind().name());
            }
        } catch (Iql.QueryException ignored) {
            // A partially typed model or topic can be a prefix of a qualified declaration.
        }
    }

    private void sourceSuggestions(Prefix prefix, List<ObjectDescriptor> sources) {
        var index = IqlSpellings.objects(model, sources);
        for (var type : sources) declaration(prefix, type.name().declared(), index, type.kind().toString());
    }

    private void suggestUnits(Prefix prefix) {
        var units = model.units();
        var names = units.keySet().stream().map(key -> new QualifiedName(List.of(key.split("[.]")))).toList();
        var index = new IqlSpellings(model, names);
        var counts = new LinkedHashMap<String, Integer>();
        var preferred = new java.util.HashSet<String>();
        for (var name : names) {
            counts.merge(name.last(), 1, Integer::sum);
            if (model.preferredUnit(name)) preferred.add(name.last());
        }
        for (var name : names) {
            if (prefix.qualifiers().isEmpty()) {
                suggest(name.toString(), "Unit");
                if (counts.get(name.last()) == 1 || preferred.contains(name.last())) suggest(name.last(), "Unit");
                else suggestMatching(name.last(), index.qualified(name), "Unit");
            } else declaration(prefix, name, index, "Unit");
        }
    }

    private void declaration(Prefix prefix, QualifiedName name, IqlSpellings index, String description) {
        var parts = name.segments();
        int length = prefix.qualifiers().size();
        if (length < parts.size() && parts.subList(0, length).equals(prefix.qualifiers())) {
            suggest(parts.get(length), length == parts.size() - 1 ? description : length == 0 ? "Model" : "Topic");
        }
        String relative = model.topicRelative(name);
        if (length == 0) {
            if (relative != null) suggest(parts.get(1), "Topic");
            if (!at(cursor + 1, ".") && model.visible(name)) {
                suggestMatching(name.last(), index.shortest(name), description);
            }
        } else if (length == 1 && relative != null && parts.get(1).equals(prefix.qualifiers().getFirst())
                && startsWithWord(name.last())) {
            if (relative.equals(index.qualified(name))) {
                suggest(name.last(), description);
            } else {
                int left = tokens.get(prefix.left()).start();
                if (!IqlDiagnostics.hasComment(text.substring(left, start))) {
                    String full = name.toString();
                    matches.putIfAbsent(full, new Iql.Completion(full, description, left, end));
                }
            }
        }
    }

    // Skip the complete preceding arguments, including calls and collection filters.
    private int argumentStart(int comma) {
        int depth = 0;
        for (int i = comma - 1; i >= 0; i--) {
            if (at(i, ")") || at(i, "]")) depth++;
            if (at(i, "(") || at(i, "[")) {
                if (depth == 0) return i;
                depth--;
            }
        }
        return -1;
    }

    private Argument fieldKind(Prefix prefix) {
        if (at(prefix.left() - 1, ",")) {
            int open = argumentStart(prefix.left() - 1);
            if (open >= 3 && at(open - 3, "INTERLIS") && at(open - 2, ".")) {
                var builtin = IqlBuiltin.find(tokens.get(open - 1).text());
                if (builtin != null && builtin.arguments.size() > 1) return builtin.arguments.getLast();
            }
        }
        if (at(prefix.left() - 1, "(")) {
            int function = prefix.left() - 2;
            if (at(function, "YEAR") || at(function, "MONTH") || at(function, "DAY") || at(function, "DATE")) {
                return Argument.CALENDAR;
            }
            if (IqlSyntax.ENUM_FUNCTIONS.stream().anyMatch(name -> at(function, name))) return Argument.ENUMERATION;
            if (at(function, "CONVERT_UNIT")) return Argument.NUMBER;
            if (at(function, "AREA")) return Argument.SURFACE;
            if (at(function, "LENGTH")) return Argument.LINE;
            if (at(function, "DISTANCE")) return Argument.GEOMETRY;
            if (at(function, "WITHIN") || at(function, "DISJOINT") || at(function, "GEOMETRY") || at(function, "INTERSECTS") || at(function, "WITHIN_DISTANCE")) {
                return Argument.GEOMETRY;
            }
            if (at(function, "ELEMENT_SUM") || at(function, "ELEMENT_AVG")
                    || at(function, "ELEMENT_MIN") || at(function, "ELEMENT_MAX")) return Argument.ELEMENT;
            if (at(function - 2, "INTERLIS") && at(function - 1, ".")) {
                var builtin = IqlBuiltin.find(tokens.get(function).text());
                if (builtin != null) return builtin.arguments.getFirst();
            }
            if (at(function, "STATE")) return Argument.ORIGINAL;
            if (at(function, "ALL") || at(function, "EXISTS") || at(function, "ELEMENT_COUNT")) return Argument.COLLECTION;
            if (at(function, "CONTAINS") || at(function, "STARTS_WITH")) return Argument.TEXT;
            if (at(function, "CLASSNAME") || at(function, "TID") || at(function, "OID") || at(function, "BID")) return Argument.OBJECT_ALIAS;
        }
        return Argument.ANY;
    }

    private void expansionPathSuggestions(Prefix prefix, Expansion expansion) {
        var previous = expansion.previous();
        if (previous != null && prefix.qualifiers().isEmpty()) {
            suggest(previous.alias(), previous.description());
        } else if (previous == null || prefix.qualifiers().getFirst().equals(previous.alias())) {
            pathSuggestions(prefix, expansion.visible(), Argument.COLLECTION);
        }
    }

    // Bind only the completed prefix of SELECT against the source. The active expression
    // and trailing clauses may still be incomplete. No SQL or catalog rows are generated.
    private void bindAliases(Root root, List<Expansion> expansions) {
        int stop = root.from();
        int depth = 0;
        boolean hasAlias = false;
        if (cursor < stop) stop = -1;
        for (int i = statement + 1; i < Math.min(cursor, root.from()); i++) {
            if (at(i, "(") || at(i, "[")) depth++;
            else if (at(i, ")") || at(i, "]")) depth--;
            else if (depth == 0 && at(i, "AS")) hasAlias = true;
            else if (depth == 0 && at(i, ",") && cursor < root.from()) stop = i;
        }
        if (!hasAlias || stop < 0) return;
        int end = expansions.isEmpty() ? root.next() : expansions.getLast().next();
        boolean visible = cursor < root.from();
        boolean resultsFirst = false;
        depth = 0;
        for (int i = end; i < cursor; i++) {
            if (at(i, "(")) depth++;
            else if (at(i, ")")) depth--;
            else if (depth == 0 && IqlSyntax.clause(tokens.get(i))) {
                visible = !at(i, "LIMIT");
                resultsFirst = at(i, "HAVING") || at(i, "ORDER");
            }
        }
        if (!visible || end > tokens.size()) return;
        String prefix = text.substring(0, tokens.get(stop).start()) + " "
                + text.substring(tokens.get(root.from()).start(), tokens.get(end - 1).end());
        try {
            var query = (IqlSyntax.Query) IqlSyntax.parse(prefix, Map.of()).body();
            var columns = new IqlBinder(model, query, prefix, null).completionColumns();
            var seen = new java.util.HashSet<String>();
            for (var column : columns) {
                if (column.selection().alias() == null) continue;
                var name = column.selection().alias().text();
                if (!seen.add(name)) {
                    aliases.remove(name);
                    continue;
                }
                if (!resultsFirst && (model.member(root.source().type(), name).isPresent()
                        || cursor > root.from() && column.value().aggregate())) continue;
                aliases.put(name, column);
            }
        } catch (Iql.QueryException incomplete) {
            // Source members are still available when an earlier column needs editing.
        }
    }

    private void selectAliasSuggestions(Argument kind) {
        aliases.forEach((name, column) -> {
            if (kind == Argument.ORIGINAL && !(column.selection().expression() instanceof IqlSyntax.Path)) return;
            if (kind.accepts(model, column.type())) suggest(name, "SELECT alias of type " + column.type().kind());
        });
    }

    private void pathSuggestions(Prefix prefix, List<Source> visible, Argument kind) {
        if (kind == Argument.CLASS) {
            if (prefix.qualifiers().isEmpty()) {
                suggest(">", "Class or structure literal");
                suggest("INTERLIS.myClass", "Actual class of an object or structure");
            }
            return;
        }
        var current = context(visible, prefix.qualifiers(), false);
        if (current != null && current.container() != null) {
            suggest("PARENT", "Containing " + current.container().row().name().declared());
        }
        ObjectDescriptor effective = current == null ? null : current.row();
        if (prefix.qualifiers().isEmpty()) {
            for (var scope : visible.reversed()) {
                if (kind == Argument.OBJECT_ALIAS) {
                    if (scope.type() != null && (scope.type().kind() == SymbolKind.CLASS || scope.type().kind() == SymbolKind.VIEW
                            || scope.type().kind() == SymbolKind.ASSOCIATION)) suggest(scope.alias(), scope.description());
                } else if (kind == Argument.ANY || scope.type() != null
                        && kind != Argument.ROLE_TARGETS && kind != Argument.STRUCTURES && kind != Argument.ORIGINAL
                        || scope.value() != null && suggestAttribute(scope.value(), kind)) {
                    suggest(scope.alias(), scope.description());
                }
            }
            if (kind == Argument.ANY || kind == Argument.INSTANCE || kind == Argument.OBJECT_ALIAS && visible.getLast().type() != null
                    && visible.getLast().type().kind() != SymbolKind.STRUCTURE) suggest("THIS", "Current object or element");
        } else {
            if (effective == null) {
                var names = prefix.qualifiers();
                var owner = owner(visible, names);
                if (owner != null && member(owner, names.getLast()) instanceof IqlModel.Role link && link.link()) {
                    for (var route : model.roles(owner)) {
                        if (route.association().equals(link.association()) && route.source().equals(link.source())) {
                            suggest(route.name(), descriptions.description(route));
                        }
                    }
                }
            }
            if (effective == null && kind == Argument.ELEMENT) {
                effective = follow(visible, prefix.qualifiers(), true);
                int function = prefix.left() - 2;
                kind = at(function, "ELEMENT_MIN") || at(function, "ELEMENT_MAX") ? Argument.EXTREMUM : Argument.NUMBER;
            }
        }
        if (effective == null) return;
        for (var attr : IqlModel.attributes(effective)) {
            var type = model.type(attr);
            if (suggestAttribute(type, kind)) {
                suggest(shortName(attr), descriptions.description(new IqlModel.Attribute(attr, type)));
            }
        }
        var roles = model.roles(effective);
        for (var role : roles) {
            String name = shortName(role.target());
            boolean navigable = (role.multiple() ? model.collectionTarget(role) : model.target(role)).isPresent()
                    && model.attribute(effective, name).isEmpty()
                    && roles.stream().filter(other -> shortName(other.target()).equals(name)).count() == 1;
            var type = new IqlBinder.Type(QueryCursor.Kind.VALUE, null, null, role, null);
            boolean intermediate = !role.multiple() && kind != Argument.STRUCTURES && kind != Argument.ROLE_TARGETS;
            if (navigable && (kind == Argument.ANY || kind.accepts(model, type) || intermediate)) {
                suggest(name, descriptions.description(role));
            }
            var link = model.relationships.linkFor(effective, role);
            if (link != null) {
                var linkType = new IqlBinder.Type(QueryCursor.Kind.VALUE, null, null, link, null);
                if (kind == Argument.ANY || kind.accepts(model, linkType)
                        || !link.multiple() && kind != Argument.STRUCTURES && kind != Argument.ROLE_TARGETS) {
                    String detail = "Association " + link.association().name().declared();
                    if (model.relationships.links(effective, name).size() == 1) suggest("\\" + name, detail);
                    suggest(model.relationships.qualifiedPath(effective, link), detail);
                }
            }
        }
    }

    private boolean suggestAttribute(TypeDescriptor type, Argument kind) {
        if (kind != Argument.STRUCTURES && kind != Argument.ROLE_TARGETS && model.target(type).isPresent()) return true;
        return kind.accepts(model, IqlBinder.Type.attribute(type));
    }

    /** Recognizes gaps for AS and optional AT within each leading EXPAND declaration. */
    private boolean completeExpansionDeclaration(Expansion expansion, Prefix prefix) {
        if (prefix.left() <= expansion.keyword() || prefix.left() > expansion.next()) return false;
        if (cursor == expansion.pathEnd() && expansion.target() != null) suggest("AS", "IQL keyword");
        if (expansion.element() != null && expansion.target().association() != null) {
            if (cursor == expansion.aliasEnd()) suggest("VIA", "Association of the role");
            if (at(prefix.left() - 1, "VIA")) {
                var type = expansion.target().association();
                declaration(prefix, type.name().declared(), IqlSpellings.objects(model, model.sources()), "Association");
                return true;
            }
            if (at(expansion.aliasEnd(), "VIA") && expansion.link() == null && cursor == expansion.next()) {
                suggest("AS", "IQL keyword");
            }
        }
        if ((cursor == expansion.aliasEnd() || expansion.link() != null && cursor == expansion.next() && !expansion.hasPosition())
                && expansion.element() != null && expansion.target().ordered()) {
            suggest("AT", "IQL keyword");
        }
        if (cursor == expansion.next() && expansion.element() != null
                && (!expansion.hasPosition() || expansion.position() != null)) {
            nextClauseSuggestions();
        }
        return true;
    }

    private void nextClauseSuggestions() {
        for (String clause : List.of("LEFT", "EXPAND", "WHERE", "GROUP", "ORDER", "LIMIT")) {
            suggest(clause, "IQL keyword");
        }
    }

    private int openCall(String name) {
        int depth = 0;
        for (int i = cursor - 1; i >= 0; i--) {
            if (at(i, ")")) depth++;
            if (at(i, "(")) {
                if (depth > 0) depth--;
                else if (at(i - 1, name)) return i;
            }
        }
        return -1;
    }

    private int openBracket(int end) {
        int depth = 0;
        for (int i = end - 1; i >= 0; i--) {
            if (at(i, "]")) depth++;
            else if (at(i, "[") && depth-- == 0) return i;
        }
        return -1;
    }

    private boolean position(int open, int close) {
        return close == open + 2 && (at(open + 1, "FIRST") || at(open + 1, "LAST")
                || tokens.get(open + 1).kind() == IqlSyntax.Kind.NUMBER);
    }

    private Prefix prefix() {
        return separator(cursor - 1) ? before(cursor - 1) : new Prefix(List.of(), cursor);
    }

    // Read a path ending just before a dot, selector or operator, skipping nested filters.
    private Prefix before(int end) {
        var qualifiers = new ArrayList<String>();
        int left = end;
        while (true) {
            int field = left - 1;
            boolean indexed = false;
            String qualification = "";
            while (at(field, "]")) {
                int open = openBracket(field);
                if (open < 0) break;
                if (position(open, field)) indexed = true;
                else qualification = qualifier(open, field);
                field = open - 1;
            }
            if (!wordAt(field)) break;
            qualifiers.addFirst(tokens.get(field).text() + qualification + (indexed ? "[]" : ""));
            left = field;
            if (!separator(left - 1)) break;
            left--;
        }
        return new Prefix(List.copyOf(qualifiers), left);
    }

    private Root source() {
        int depth = 0;
        int incomplete = -1;
        for (int i = statement; i < tokens.size(); i++) {
            var token = tokens.get(i);
            if (token.is("(")) depth++;
            if (token.is(")")) depth--;
            if (depth == 0 && token.is("FROM")) return sourceAt(i);
            if (i >= cursor && token.is("FROM") && !at(i - 2, "EXISTS")) incomplete = i;
        }
        return incomplete < 0 ? null : sourceAt(incomplete);
    }

    private Root sourceAt(int i) {
        var path = new ArrayList<String>();
        int stop = path(at(i + 1, "ONLY") ? i + 2 : i + 1, path);
        if (path.isEmpty()) return null;
        var name = String.join(".", path);
        var sources = model.matchingSources(name);
        if (sources.size() != 1) return null;
        boolean explicit = at(stop, "AS");
        if (explicit) stop++;
        String alias = path.getLast();
        if (wordAt(stop) && (explicit || !IqlSyntax.clause(tokens.get(stop)) && !isExpansionStart(stop))) {
            alias = tokens.get(stop).text();
            if (explicit || cursor != stop) stop++;
        }
        return new Root(new Source(sources.getFirst(), alias), i, stop);
    }

    private boolean isExpansionStart(int index) {
        if (at(index, "LEFT") && at(index + 1, "EXPAND")) index++;
        return at(index, "EXPAND") && (cursor == index + 1 || IqlSyntax.startsExpansion(tokens, index));
    }

    private List<Expansion> expansions(Root root) {
        var expanded = new ArrayList<Expansion>();
        var visible = new ArrayList<>(List.of(root.source()));
        int next = root.next();
        while (at(next, "EXPAND") || at(next, "LEFT") && at(next + 1, "EXPAND")) {
            if (at(next, "LEFT")) next++;
            Source previous = expanded.isEmpty() ? null : expanded.getLast().element();
            var expansion = expansion(visible, previous, next);
            expanded.add(expansion);
            if (expansion.element() == null || expansion.hasPosition() && expansion.position() == null) break;
            visible.addFirst(expansion.element());
            if (expansion.position() != null) visible.addFirst(expansion.position());
            if (expansion.link() != null) visible.addFirst(expansion.link());
            next = expansion.next();
        }
        return List.copyOf(expanded);
    }

    private Expansion expansion(List<Source> visible, Source previous, int keyword) {
        var names = new ArrayList<String>();
        int pathEnd = path(keyword + 1, names);
        CollectionTarget target = previous == null || !names.isEmpty() && names.getFirst().equals(previous.alias())
                ? collection(visible, names) : null;
        boolean hasAlias = at(pathEnd, "AS");
        int aliasIndex = hasAlias ? pathEnd + 1 : pathEnd;
        int aliasEnd = hasAlias && wordAt(aliasIndex) ? aliasIndex + 1 : aliasIndex;
        String alias = aliasEnd > aliasIndex ? tokens.get(aliasIndex).text() : null;
        Source element = target != null && alias != null && alias(visible, alias) == null
                ? target.as(alias) : null;
        Source link = null;
        int next = aliasEnd;
        if (at(next, "VIA") && target != null && target.association() != null) {
            var namesOfLink = new ArrayList<String>();
            next = path(next + 1, namesOfLink);
            if (at(next, "AS") && wordAt(next + 1)
                    && model.matchingSources(String.join(".", namesOfLink)).equals(List.of(target.association()))) {
                link = new Source(target.association(), tokens.get(next + 1).text());
                next += 2;
            }
        }
        boolean hasPosition = at(next, "AT");
        if (hasPosition) next++;
        Source position = null;
        if (hasPosition && wordAt(next) && !IqlSyntax.clause(tokens.get(next)) && !isExpansionStart(next)) {
            String name = tokens.get(next++).text();
            if (element != null && target.ordered() && !name.equals(alias) && alias(visible, name) == null) {
                position = new Source(null, null, name, "LIST position", null);
            }
        }
        return new Expansion(List.copyOf(visible), previous, keyword, pathEnd, target, element, aliasEnd, position,
                hasPosition, next, link);
    }

    private String qualifier(int open, int close) {
        if (open + 1 >= close || (close - open) % 2 != 0) return "";
        var name = new StringBuilder("[");
        for (int i = open + 1; i < close; i++) {
            if ((i - open) % 2 == 1 ? !wordAt(i) : !at(i, ".")) return "";
            name.append(tokens.get(i).text());
        }
        return name.append(']').toString();
    }

    private IqlModel.Member member(ObjectDescriptor owner, String name) {
        int bracket = name.indexOf('[');
        if (bracket < 0) return model.member(owner, name).orElse(null);
        var source = name.substring(0, bracket);
        String association = name.substring(bracket + 1, name.length() - 1);
        var fallback = model.member(owner, source).orElse(null);
        var links = model.relationships.qualified(owner, source, association);
        return links.size() == 1 && !model.booleanFilter(fallback, association) ? links.getFirst() : fallback;
    }

    private ObjectDescriptor owner(List<Source> visible, List<String> names) {
        return names.size() == 1 ? visible.getLast().type() : follow(visible, names.subList(0, names.size() - 1));
    }

    private CollectionTarget collection(List<Source> visible, List<String> names) {
        if (names.isEmpty() || names.size() == 1 && alias(visible, names.getFirst()) != null) return null;
        var context = context(visible, names.subList(0, names.size() - 1), false);
        var owner = context == null ? null : context.row();
        String name = names.getLast();
        IqlModel.Member member = null;
        if (owner != null) member = member(owner, name);
        else if (names.size() >= 2) {
            var prior = names.subList(0, names.size() - 1);
            var participant = owner(visible, prior);
            if (participant != null && member(participant, prior.getLast()) instanceof IqlModel.Role link && link.link()) {
                member = model.relationships.participant(participant, link, name);
            }
        }
        if (member instanceof IqlModel.Attribute attribute && attribute.type() instanceof CollectionType collection) {
            TypeDescriptor element = model.type(collection.elementType());
            return new CollectionTarget(model.target(element).orElse(null), element,
                    collection.collectionKind().name() + " element", collection.collectionKind() == CollectionKind.LIST, null,
                    element instanceof StructureValueType ? context.ownerOf(model, member) : null);
        }
        if (member instanceof IqlModel.Role role) {
            return model.collectionTarget(role)
                    .map(target -> new CollectionTarget(target, null, role.link() ? "Association" : "Role target",
                            role.ordered(), role.link() ? null : role.association(), null)).orElse(null);
        }
        return null;
    }

    private boolean separator(int index) { return at(index, ".") || at(index, "->"); }

    private boolean at(int index, String text) {
        return index >= 0 && index < tokens.size() && tokens.get(index).is(text);
    }

    private boolean wordAt(int index) {
        return index >= 0 && index < tokens.size() && tokens.get(index).kind() == IqlSyntax.Kind.WORD;
    }

    private int path(int start, List<String> path) {
        int next = start;
        while (next < tokens.size() && tokens.get(next).kind() == IqlSyntax.Kind.WORD) {
            String name = tokens.get(next++).text();
            while (at(next, "[")) {
                int open = next++;
                int depth = 1;
                while (next < tokens.size() && depth > 0) {
                    if (at(next, "[")) depth++;
                    if (at(next, "]")) depth--;
                    next++;
                }
                if (depth == 0 && position(open, next - 1)) name += "[]";
                else if (depth == 0 && !name.contains("[")) name += qualifier(open, next - 1);
            }
            path.add(name);
            if (next >= tokens.size() || !separator(next)) break;
            next++;
        }
        return next;
    }

    private List<Source> scopesUntil(Source root, List<Expansion> expansions, int stop) {
        var visible = new ArrayList<>(List.of(root));
        var stack = new ArrayDeque<Integer>();
        for (var expansion : expansions) {
            if (cursor > expansion.keyword() && cursor <= expansion.pathEnd()) break;
            if (expansion.element() != null) visible.addFirst(expansion.element());
            if (expansion.position() != null) visible.addFirst(expansion.position());
            if (expansion.link() != null) visible.addFirst(expansion.link());
        }
        for (int i = 0; i < stop; i++) {
            if (at(i, "[")) {
                stack.push(visible.size());
                var target = collection(visible, before(i).qualifiers());
                if (target != null) visible.add(target.as("THIS"));
            } else if (tokens.get(i).is("(")) {
                Source binding = at(i - 1, "ALL") || at(i - 1, "EXISTS") || at(i - 1, "ELEMENT_COUNT")
                        ? elementScope(visible, i + 1) : null;
                stack.push(visible.size());
                if (at(i - 1, "EXISTS") && at(i + 1, "FROM")) {
                    var inner = sourceAt(i + 1);
                    if (inner != null) {
                        for (var expansion : expansions(inner)) {
                            if (expansion.element() != null) visible.add(expansion.element());
                            if (expansion.position() != null) visible.add(expansion.position());
                            if (expansion.link() != null) visible.add(expansion.link());
                        }
                        visible.add(inner.source());
                    }
                } else if (binding != null) visible.add(binding);
            } else if ((at(i, ")") || at(i, "]")) && !stack.isEmpty()) {
                int previous = stack.pop();
                while (visible.size() > previous) visible.removeLast();
            }
        }
        return visible;
    }

    private Source elementScope(List<Source> visible, int start) {
        var names = new ArrayList<String>();
        int next = path(start, names);
        if (names.isEmpty()) return null;
        boolean explicit = at(next, "AS") && wordAt(next + 1);
        int where = explicit ? next + 2 : next;
        if (!explicit && !at(start - 2, "ALL") && !at(start - 2, "EXISTS") || where >= cursor || !at(where, "WHERE")) return null;
        var collection = collection(visible, names);
        return collection == null ? null : collection.as(explicit ? tokens.get(next + 1).text() : "THIS");
    }

    private static Source alias(List<Source> visible, String name) {
        if (name.equalsIgnoreCase("THIS") && !visible.isEmpty()) return visible.getLast();
        for (var source : visible.reversed()) {
            if (source.alias().equals(name)) return source;
        }
        return null;
    }

    private ObjectDescriptor follow(List<Source> visible, List<String> path) {
        return follow(visible, path, false);
    }

    private ObjectDescriptor follow(List<Source> visible, List<String> path, boolean allowCollection) {
        var current = context(visible, path, allowCollection);
        return current == null ? null : current.row();
    }

    private IqlBinder.Type context(List<Source> visible, List<String> path, boolean allowCollection) {
        Source binding = path.isEmpty() ? null : alias(visible, path.getFirst());
        var current = (binding == null ? visible.getLast() : binding).context();
        for (int i = binding == null ? 0 : 1; i < path.size() && current != null; i++) {
            String field = path.get(i);
            if (field.equals("PARENT")) {
                current = current.container();
                continue;
            }
            boolean indexed = field.endsWith("[]");
            var member = member(current.row(), indexed ? field.substring(0, field.length() - 2) : field);
            if (member == null) return null;
            ObjectDescriptor target;
            if ((indexed || allowCollection) && member instanceof IqlModel.Role r && r.multiple()) {
                if (indexed && !r.ordered()) return null;
                target = model.collectionTarget(r).orElse(null);
                if (!indexed) allowCollection = false;
            } else if ((indexed || allowCollection) && member instanceof IqlModel.Attribute a
                    && a.type() instanceof CollectionType list) {
                if (indexed && list.collectionKind() != CollectionKind.LIST) return null;
                target = model.target(model.type(list.elementType())).orElse(null);
                if (!indexed) allowCollection = false;
            } else {
                if (indexed) return null;
                target = model.target(member).orElse(null);
            }
            if (target == null) return null;
            current = IqlBinder.Type.object(target).inside(target.kind() == SymbolKind.STRUCTURE ? current.ownerOf(model, member) : null);
        }
        return current;
    }

    private boolean completeSpatialAnchor(Prefix prefix, List<Source> visible) {
        if (!at(prefix.left() - 1, ",")) return false;
        int argument = prefix.left() - 2;
        while (separator(argument - 1) && wordAt(argument - 2)) argument -= 2;
        if (!wordAt(argument) || !at(argument - 1, "(")) return false;
        if (at(argument - 2, "WITHIN_DISTANCE") || at(argument - 2, "DISTANCE")) {
            if (prefix.qualifiers().isEmpty()) suggest("POINT", "IQL spatial anchor");
        } else if (at(argument - 2, "INTERSECTS") || at(argument - 2, "WITHIN") || at(argument - 2, "DISJOINT")) {
            if (prefix.qualifiers().isEmpty()) suggest("BOX", "IQL spatial anchor");
            pathSuggestions(prefix, visible, Argument.GEOMETRY);
        } else return false;
        return true;
    }

    private boolean objectOperand(List<Source> visible, List<String> path) {
        if (path.isEmpty()) return false;
        var type = follow(visible, path);
        return type != null && type.kind() != SymbolKind.STRUCTURE
                || attributeType(visible, path) instanceof ReferenceType;
    }

    private boolean predicateSuggestions(List<Source> visible, boolean inFilter) {
        int is = cursor - (at(cursor - 1, "NOT") ? 2 : 1);
        if (at(is, "IS")) {
            var names = before(is).qualifiers();
            var column = names.size() == 1 ? aliases.get(names.getFirst()) : null;
            if (column != null && !(column.selection().expression() instanceof IqlSyntax.Path)) {
                if (column.type().kind() == QueryCursor.Kind.BOOLEAN) {
                    if (is == cursor - 1) suggest("NOT", "Negation");
                    for (String value : List.of("TRUE", "FALSE", "UNKNOWN")) suggest(value, "Boolean test");
                }
                return true;
            }
            if (names.isEmpty() || attributeType(visible, names) == null
                    || IqlBinder.kindOf(attributeType(visible, names)) == QueryCursor.Kind.BOOLEAN) {
                for (String value : List.of("TRUE", "FALSE", "UNKNOWN")) suggest(value, "Boolean test");
            }
            boolean multiple = collection(visible, names) != null;
            if (!multiple && !inFilter && (names.isEmpty() || attributeType(visible, names) == null)) return false;
            if (is == cursor - 1) suggest("NOT", "Negation");
            if (multiple) suggest("EMPTY", "No matching element");
            if (!multiple || !at(is - 1, "]")) {
                for (String state : List.of("MISSING", "UNDEFINED", "INVALID")) suggest(state, "Value state");
            }
            if (!multiple && !names.isEmpty() && attributeType(visible, names) instanceof ReferenceType) {
                suggest("INCOMPATIBLE", "Reference state");
                suggest("UNRESOLVED", "Reference state");
            }
            return true;
        }
        if (!inFilter || !wordAt(cursor - 1)) return false;
        var names = before(cursor).qualifiers();
        if (objectOperand(visible, names)) {
            suggest("==", "Same object");
            suggest("<>", "Different object");
            suggest("IS", "Object or reference test");
            return true;
        }
        var value = attributeType(visible, names);
        if (value == null) return false;
        suggest("IS", "Value state");
        var kind = IqlBinder.kindOf(value);
        if (kind == QueryCursor.Kind.VALUE || kind == QueryCursor.Kind.GEOMETRY) return true;
        for (String op : List.of("==", "<>", "IN")) suggest(op, "Comparison");
        if (kind == QueryCursor.Kind.NUMBER || IqlBinder.temporal(kind)
                || value instanceof EnumerationType enumeration && enumeration.ordered() && !enumeration.circular()) {
            for (String op : List.of("<", "<=", ">", ">=", "BETWEEN")) suggest(op, "Comparison");
        }
        return true;
    }

    private boolean stateSuggestions(Prefix prefix) {
        int operator = prefix.left() - 1;
        if (at(operator, "(") || at(operator, ",")) operator = listOperator(operator);
        if (!at(operator, "==") && !at(operator, "!=") && !at(operator, "<>") && !at(operator, "IN")) return false;
        int close = at(operator - 1, "NOT") ? operator - 2 : operator - 1;
        if (!at(close, ")")) return false;
        int open = close - 1;
        while (wordAt(open) || separator(open)) open--;
        if (!at(open, "(") || !at(open - 1, "STATE")) return false;
        for (var state : QueryCursor.State.values()) {
            if (state != QueryCursor.State.NULL) suggestMatching(state.name(), "\"" + state.name() + "\"", "IQL value state");
        }
        return true;
    }

    private boolean enumerationSuggestions(Prefix prefix, List<Source> visible) {
        boolean hash = at(prefix.left() - 1, "#");
        if (!hash && !prefix.qualifiers().isEmpty()) return false;
        int right = prefix.left() - (hash ? 1 : 0);
        int operator = right - 1;
        if (at(operator, "(") || at(operator, ",")) {
            int open = at(operator, ",") ? argumentStart(operator) : -1;
            if (open >= 3 && at(open - 3, "INTERLIS")
                    && (at(open - 1, "isEnumSubVal") || at(open - 1, "inEnumRange"))) {
                var names = new ArrayList<String>();
                path(open + 1, names);
                if (attributeType(visible, names) instanceof EnumerationType enumeration) {
                    enumNodes(prefix, hash, enumeration);
                }
                return hash;
            }
            operator = listOperator(operator);
        } else if (at(operator, "AND")) {
            int first = operator - 1;
            while ((wordAt(first) && !at(first, "BETWEEN")) || at(first, ".") || at(first, "#")) first--;
            if (!at(first, "BETWEEN")) return hash;
            operator = first;
        } else if (!at(operator, "IN") && !at(operator, "==") && !at(operator, "!=") && !at(operator, "<>")
                && !at(operator, "<") && !at(operator, "<=") && !at(operator, ">") && !at(operator, ">=")
                && !at(operator, "BETWEEN")) {
            return hash;
        }
        if (operator < 1) return hash;
        int pathEnd = at(operator - 1, "NOT") ? operator - 1 : operator;
        int pathStart = pathEnd - 1;
        if (!wordAt(pathStart)) return hash;
        while (separator(pathStart - 1) && wordAt(pathStart - 2)) pathStart -= 2;
        var names = new ArrayList<String>();
        path(pathStart, names);
        var expected = attributeType(visible, names);
        if (expected != null && IqlBinder.kindOf(expected) == QueryCursor.Kind.BOOLEAN) {
            for (var value : List.of("true", "false")) suggest(hash ? value : "#" + value, "Boolean literal");
            return hash;
        }
        if (!(expected instanceof EnumerationType enumeration)) return hash;
        enumNodes(prefix, hash, enumeration);
        return hash || at(operator, "IN");
    }

    private void enumNodes(Prefix prefix, boolean hash, EnumerationType enumeration) {
        int length = prefix.qualifiers().size();
        for (var option : enumeration.values()) {
            List<String> segments = List.of(option.path().split("[.]"));
            if (length >= segments.size() || !segments.subList(0, length).equals(prefix.qualifiers())) continue;
            String name = segments.get(length);
            String insert = hash ? name : "#" + name;
            if (!startsWithWord(name) || matches.containsKey(insert)) continue;
            String qualified = String.join(".", segments.subList(0, length + 1));
            String description = IqlModel.validEnumerationValue(enumeration, qualified)
                    ? "Enumeration value" : "Enumeration branch";
            matches.put(insert, new Iql.Completion(insert, description, start, end));
        }
    }

    private int listOperator(int index) {
        int nested = 0;
        for (int i = index; i >= 0; i--) {
            if (at(i, ")")) nested++;
            if (at(i, "(")) {
                if (nested == 0) return at(i - 1, "IN") ? i - 1 : -1;
                nested--;
            }
        }
        return -1;
    }

    private TypeDescriptor attributeType(List<Source> visible, List<String> path) {
        if (path.size() == 1 && aliases.containsKey(path.getFirst())) return aliases.get(path.getFirst()).type().value();
        Source binding = alias(visible, path.getFirst());
        if (path.size() == 1 && binding != null) {
            return binding.value();
        }
        var owner = path.size() == 1 ? visible.getLast().type() : follow(visible, path.subList(0, path.size() - 1));
        if (owner == null || model.roles(owner).stream().anyMatch(role -> shortName(role.target()).equals(path.getLast()))) {
            return null;
        }
        return model.attribute(owner, path.getLast()).map(model::type).orElse(null);
    }

    private void suggest(String name, String description) {
        suggestMatching(name, name, description);
    }

    private void suggestMatching(String name, String insertion, String description) {
        if (startsWithWord(name)) {
            matches.putIfAbsent(insertion, new Iql.Completion(insertion, description, start, end));
        }
    }

    private boolean startsWithWord(String name) {
        return name.regionMatches(true, 0, word, 0, word.length());
    }
}
