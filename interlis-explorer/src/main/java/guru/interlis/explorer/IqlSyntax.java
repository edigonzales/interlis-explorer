package guru.interlis.explorer;

import guru.interlis.model.PathIndex;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class IqlSyntax {
    enum Kind { WORD, STRING, NUMBER, SYMBOL, COMMENT, END }

    record Token(Kind kind, String text, int start, int end, boolean closed) {
        Token(Kind kind, String text, int start, int end) {
            this(kind, text, start, end, true);
        }
        Iql.QueryException limit(String message) {
            return new Iql.QueryException(Iql.Code.LIMIT, message, start, end);
        }

        boolean is(String value) {
            return kind != Kind.STRING && text.equalsIgnoreCase(value);
        }

        Iql.QueryException error(String message) {
            return new Iql.QueryException(message, start, end);
        }
    }

    sealed interface Expression permits Path, Call, Function, AggregateCall, Literal, Arithmetic, Measurement, Predicate {}
    sealed interface Predicate extends Expression permits Defined, Test, ClassTest, Duplicate, Not, Truth, Comparison, In, Branch, Between,
            SpatialRelation, TextSearch, Junction, Exists, All, SpatialExists, Intersects, WithinDistance {}

    enum LiteralKind { CLASS, TEXT, NUMBER, BOOLEAN, ENUMERATION, TIME, DATETIME }
    enum State { EMPTY, MISSING, UNDEFINED, UNRESOLVED, INCOMPATIBLE, INVALID }

    sealed interface Selector permits PositionSelector, ElementFilter, Qualification {}
    // A short name can also be a Boolean element filter. Only the model can decide.
    record Qualification(Path name, ElementFilter fallback, Selector selection) implements Selector {}
    record PositionSelector(PathIndex index) implements Selector {}
    record ElementFilter(Token alias, Expression condition, boolean implicit) implements Selector {}

    record Path(List<Token> segments, Map<Integer, Selector> selectors, int qualification) implements Expression {
        Path(List<Token> segments, Map<Integer, Selector> selectors) { this(segments, selectors, 0); }
        Path { segments = List.copyOf(segments); selectors = Map.copyOf(selectors); }
        Path(List<Token> segments) { this(segments, Map.of()); }
        boolean indexed() {
            var last = selectors.get(segments.size() - 1);
            return last instanceof PositionSelector || last instanceof Qualification q && q.selection() instanceof PositionSelector;
        }
        Token first() { return segments.getFirst(); }
        Token last() { return segments.getLast(); }
        String name() { return String.join(".", segments.stream().map(Token::text).toList()); }
    }

    record Call(Token name, List<Expression> arguments, int level, Path unit) implements Expression {
        Call(Token name, List<Expression> arguments, int level) { this(name, arguments, level, null); }
        Call(Token name, List<Expression> arguments) { this(name, arguments, 0); }
        boolean enumeration() { return ENUM_FUNCTIONS.stream().anyMatch(name::is); }
        Call { arguments = List.copyOf(arguments); }

        // Searched CASE alternates condition/result, followed by an optional fallback.
        boolean conditionAt(int index) {
            return name.is("CASE") && index % 2 == 0 && index + 1 < arguments.size();
        }
    }

    record Function(Token name, Path path) implements Expression {
        boolean count() {
            return name.is("ELEMENT_COUNT") || name.is("INTERLIS.elementCount") || name.is("INTERLIS.objectCount");
        }

        Aggregate elementAggregate() {
            if (name.is("ELEMENT_COUNT DISTINCT")) return Aggregate.COUNT;
            if (name.is("ELEMENT_SUM")) return Aggregate.SUM;
            if (name.is("ELEMENT_AVG")) return Aggregate.AVG;
            if (name.is("ELEMENT_MIN")) return Aggregate.MIN;
            if (name.is("ELEMENT_MAX")) return Aggregate.MAX;
            return null;
        }
    }
    record Literal(Token token, LiteralKind kind, Object value, Path unit) implements Expression {
        Literal(Token token, LiteralKind kind, Object value) { this(token, kind, value, null); }
    }
    record Defined(Expression value) implements Predicate {}
    record Test(Path path, State state, boolean negated) implements Predicate {}
    record ClassTest(Path object, Path type, boolean only, boolean negated) implements Predicate {}
    record Duplicate(List<Path> fields) implements Predicate {}
    record Not(Expression operand) implements Predicate {}
    record Truth(Expression operand, String value, boolean negated) implements Predicate {}
    record Comparison(Expression left, Token operator, Expression right) implements Predicate {}
    record In(Expression value, List<Literal> options, boolean negated) implements Predicate {}
    record Branch(Expression value, Literal node, boolean negated) implements Predicate {}
    record Between(Expression value, Literal lower, Literal upper, boolean negated) implements Predicate {}
    record TextSearch(Expression value, Literal text, boolean prefix) implements Predicate {}
    record Junction(Expression left, String operator, Expression right) implements Predicate {}
    record Exists(Path path, ElementFilter test) implements Predicate {}
    record All(Path path, ElementFilter test) implements Predicate {}
    record SpatialExists(Path source, boolean only, Token alias, List<Expansion> expansions,
                         Expression filter) implements Predicate {}
    record Intersects(Path path, List<Double> box, String operation) implements Predicate {}
    record SpatialRelation(Path path, Path other, String operation) implements Predicate {}
    record Point(double x, double y) {}
    record Measurement(Token name, Path path, Point point) implements Expression {}
    record WithinDistance(Path path, Token anchor, double x, double y, double radius, Path unit) implements Predicate {}
    enum Aggregate { COUNT, COUNT_IF, MIN, MAX, SUM, AVG }
    record Arithmetic(Token operator, Expression left, Expression right, int scale) implements Expression {}

    // Only these nodes can contain group aggregates. Collection predicates start a new row scope.
    static List<Expression> operands(Expression expression) {
        return switch (expression) {
            case Call c -> c.arguments();
            case Arithmetic a -> a.right() == null ? List.of(a.left()) : List.of(a.left(), a.right());
            case Comparison c -> List.of(c.left(), c.right());
            case Junction j -> List.of(j.left(), j.right());
            case Not n -> List.of(n.operand());
            case Truth t -> List.of(t.operand());
            case Defined d -> List.of(d.value());
            case Test t -> List.of(t.path());
            case TextSearch t -> List.of(t.value());
            case Between b -> List.of(b.value());
            case In i -> List.of(i.value());
            case Branch b -> List.of(b.value());
            default -> List.of();
        };
    }

    static boolean containsAggregate(Expression value) {
        if (value instanceof AggregateCall) return true;
        for (var operand : operands(value)) if (containsAggregate(operand)) return true;
        return false;
    }

    /** A null argument denotes COUNT(*). */
    record AggregateCall(Token name, Aggregate operation, Expression argument, boolean distinct) implements Expression {}
    record Selection(Expression expression, Token alias, boolean geometry, boolean wildcard) {
        Aggregate aggregate() { return expression instanceof AggregateCall call ? call.operation() : null; }
    }
    record Having(Token keyword, Expression condition) {}
    record Expansion(Path path, Token alias, Token position, boolean optional, Path via, Token link) {}
    record Order(Expression expression, boolean descending) {}
    sealed interface Body permits Query, Catalog {}
    record Statement(Path context, Body body) {}
    enum Listing { MODELS, TOPICS, CLASSES, STRUCTURES, ASSOCIATIONS, VIEWS, DOMAINS, RELATIONSHIPS, ENUM, DESCRIBE, PROFILE;
        static final List<String> KEYWORDS = java.util.Arrays.stream(values()).map(Listing::name).toList();
    }
    record Catalog(Listing listing, Path path, boolean counts) implements Body {
        Catalog(Listing listing, Path path) { this(listing, path, false); }
    }
    record Query(List<Selection> selections, Path source, Token alias, List<Expansion> expansions, Expression filter,
                 int groupOffset, List<Expression> group, Token groupAll, Having having, List<Order> order, int limit, boolean distinct, boolean only, Catalog catalog) implements Body {}

    static final List<String> ENUM_FUNCTIONS = List.of("ENUM_ROOT", "ENUM_PARENT", "ENUM_NAME", "ENUM_DEPTH", "ENUM_LEVEL", "ENUM_ORDER");
    static final List<String> VALUE_FUNCTIONS = java.util.stream.Stream.concat(ENUM_FUNCTIONS.stream(), java.util.stream.Stream.of("CONVERT_UNIT", "COALESCE", "YEAR", "MONTH", "DAY", "DATE", "ABS", "ROUND", "TID", "OID", "BID", "ELEMENT_COUNT",
            "ELEMENT_SUM", "ELEMENT_AVG", "ELEMENT_MIN", "ELEMENT_MAX", "CLASSNAME", "STATE", "AREA", "LENGTH", "DISTANCE")).toList();

    private static final Pattern NUMBER = Pattern.compile("(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");
    private static final int MAX_TOKENS = 1024;
    private static final int MAX_DEPTH = 16;
    private final List<Token> tokens;
    private int index;
    private int depth;
    private boolean inElementFilter;
    private boolean inHaving;

    private final Map<String, ?> parameters;
    private final Set<String> used = new HashSet<>();

    private final String input;

    private IqlSyntax(String input, Map<String, ?> parameters) {
        this.parameters = Map.copyOf(parameters);
        this.input = input;
        tokens = scan(input, true);
    }

    static Statement parse(String input, Map<String, ?> parameters) {
        var parser = new IqlSyntax(input, parameters);
        Path context = parser.take("USING") ? parser.qualifiedName() : null;
        if (context != null && context.segments().size() > 2) {
            throw context.segments().get(2).error("Expected USING model or USING model.topic");
        }
        Body body;
        if (parser.take("SHOW")) body = parser.listing();
        else if (parser.take("PROFILE")) body = new Catalog(Listing.PROFILE, parser.catalogPath());
        else if (parser.take("DESCRIBE")) body = new Catalog(Listing.DESCRIBE, parser.catalogPath());
        else body = parser.query();
        parser.finish();
        return new Statement(context, body);
    }

    private Catalog listing() {
        for (var kind : Listing.values()) {
            if (kind != Listing.DESCRIBE && kind != Listing.PROFILE && take(kind.name())) {
                if (kind == Listing.CLASSES && take("WITH")) {
                    require("COUNTS");
                    return new Catalog(kind, null, true);
                }
                boolean named = kind == Listing.RELATIONSHIPS || kind == Listing.ENUM;
                return new Catalog(kind, named ? catalogPath() : null);
            }
        }
        throw peek().error("Expected a model listing after SHOW");
    }

    private static Iql.QueryException replace(int start, int end, String replacement) {
        String hint = "Use " + replacement + " in IQL 2";
        var edit = new Iql.TextEdit(start, end, replacement);
        return new Iql.QueryException(Iql.Code.SYNTAX, hint, start, end,
                List.of(new Iql.Correction(hint, List.of(edit))));
    }

    static List<Token> scan(String input, boolean strict) {
        return scan(input, strict, false);
    }

    static List<Token> scan(String input, boolean strict, boolean includeComments) {
        var tokens = new ArrayList<Token>();
        var matcher = NUMBER.matcher(input);
        int i = 0;
        int syntaxTokens = 0;
        while (i < input.length()) {
            char c = input.charAt(i);
            int start = i;
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (strict && input.startsWith("--", i)) throw replace(i, i + 2, "!!");
            if (input.startsWith("!!", i)) {
                i += 2;
                while (i < input.length() && input.charAt(i) != '\n' && input.charAt(i) != '\r') i++;
                if (includeComments) tokens.add(new Token(Kind.COMMENT, "", start, i, false));
                continue;
            }
            if (input.startsWith("/*", i)) {
                int end = input.indexOf("*/", i + 2);
                if (end < 0 && strict) throw new Iql.QueryException("Unterminated comment", start, input.length());
                i = end < 0 ? input.length() : end + 2;
                if (includeComments) tokens.add(new Token(Kind.COMMENT, "", start, i, end >= 0));
                continue;
            }
            if (syntaxTokens == MAX_TOKENS) {
                if (strict) throw new Iql.QueryException(Iql.Code.LIMIT, "Query contains too many tokens", start, input.length());
                break;
            }
            syntaxTokens++;
            if (c == '"' || c == '\'') {
                var text = new StringBuilder();
                boolean closed = false;
                i++;
                while (i < input.length()) {
                    char value = input.charAt(i++);
                    if (value == c) {
                        if (c == '\'' && i < input.length() && input.charAt(i) == c) i++;
                        else {
                            closed = true;
                            break;
                        }
                    } else if (c == '"' && value == '\\') {
                        int escape = i - 1;
                        if (i == input.length()) break;
                        value = input.charAt(i++);
                        if (value == 'u') {
                            int end = Math.min(i + 4, input.length());
                            String hex = input.substring(i, end);
                            if (hex.matches("[0-9a-fA-F]{4}")) {
                                value = (char) Integer.parseInt(hex, 16);
                                i = end;
                            } else if (strict) throw new Iql.QueryException("Expected four hexadecimal digits", escape, end);
                        } else if (strict && value != '\\' && value != '"') {
                            throw new Iql.QueryException("Invalid escape in text literal", escape, i);
                        }
                    } else if (strict && (value == '\r' || value == '\n')) {
                        throw new Iql.QueryException("Line break in text literal", start, i);
                    }
                    text.append(value);
                }
                if (!closed && strict) throw new Iql.QueryException("Unterminated string", start, i);
                if (strict && c == '\'') throw replace(start, i, "\"" + text.toString()
                        .replace("\\", "\\\\").replace("\"", "\\\"") + "\"");
                tokens.add(new Token(Kind.STRING, text.toString(), start, i, closed));
            } else if (Character.isLetter(c) || c == '_') {
                do { i++; } while (i < input.length()
                        && (Character.isLetterOrDigit(input.charAt(i)) || input.charAt(i) == '_'));
                tokens.add(new Token(Kind.WORD, input.substring(start, i), start, i));
            } else if ((Character.isDigit(c) || c == '.')
                    && matcher.region(i, input.length()).lookingAt()) {
                i = matcher.end();
                tokens.add(new Token(Kind.NUMBER, input.substring(start, i), start, i));
            } else {
                i++;
                if (i < input.length() && ("<>=!".indexOf(c) >= 0 && input.charAt(i) == '='
                        || (c == '<' || c == '-' || c == '=') && input.charAt(i) == '>')) i++;
                if (strict && c == '=' && i == start + 1) throw replace(start, i, "==");
                tokens.add(new Token(Kind.SYMBOL, input.substring(start, i), start, i));
            }
        }
        tokens.add(new Token(Kind.END, "", input.length(), input.length()));
        return List.copyOf(tokens);
    }

    private Query query() {
        require("SELECT");
        boolean distinct = take("DISTINCT");
        var selections = new ArrayList<Selection>();
        if (!take("*")) {
            do {
                if (peek().kind() == Kind.WORD && tokens.get(index + 1).is("->") && tokens.get(index + 2).is("*")) {
                    selections.add(new Selection(new Path(List.of(word())), null, false, true));
                    index += 2;
                    continue;
                }
                boolean geometry = takeCall("GEOMETRY");
                Expression expression = geometry ? path() : condition(true);
                if (geometry) require(")");
                selections.add(new Selection(expression, take("AS") ? alias() : null, geometry, false));
            } while (take(","));
        }
        require("FROM");
        boolean only = peek().is("ONLY") && tokens.get(index + 1).kind() == Kind.WORD && take("ONLY");
        Catalog catalog = null;
        Path source;
        if (take("(")) {
            source = new Path(List.of(peek()));
            if (take("SHOW")) catalog = listing();
            else if (take("PROFILE")) catalog = new Catalog(Listing.PROFILE, catalogPath());
            else if (take("DESCRIBE")) catalog = new Catalog(Listing.DESCRIBE, catalogPath());
            else throw peek().error("Expected a catalog command");
            require(")");
        } else source = qualifiedName();
        Token alias = take("AS") || hasImplicitSourceAlias() ? alias() : null;
        var expansions = new ArrayList<Expansion>();
        while (peek().is("EXPAND") || peek().is("LEFT")) {
            boolean optional = take("LEFT");
            require("EXPAND");
            expansions.add(expansion(optional));
        }
        Expression filter = take("WHERE") ? condition() : null;
        int groupOffset = tokens.get(index - 1).end();
        var group = new ArrayList<Expression>();
        Token groupAll = null;
        if (take("GROUP")) {
            require("BY");
            do {
                if (peek().is("ALL") && !tokens.get(index + 1).is("->") && !tokens.get(index + 1).is("(")) {
                    groupAll = word();
                    if (!group.isEmpty() || peek().is(",")) {
                        throw groupAll.error("GROUP BY ALL cannot be combined with explicit keys");
                    }
                    break;
                }
                group.add(condition(false));
            } while (take(","));
        }
        Having having = null;
        if (peek().is("HAVING")) {
            Token keyword = word();
            inHaving = true;
            having = new Having(keyword, condition(true));
            inHaving = false;
        }
        var ordering = new ArrayList<Order>();
        if (take("ORDER")) {
            require("BY");
            do {
                Expression expression = condition(false);
                boolean descending = take("DESC");
                if (!descending) take("ASC");
                ordering.add(new Order(expression, descending));
            } while (take(","));
        }
        int limit = Integer.MAX_VALUE;
        if (take("LIMIT")) {
            take("+");
            Token token = peek();
            try {
                limit = Integer.parseInt(token.text());
                if (token.kind() != Kind.NUMBER || limit < 0) throw new NumberFormatException();
            } catch (NumberFormatException ex) {
                throw token.error("Expected a non-negative whole number for LIMIT");
            }
            index++;
        }
        return new Query(List.copyOf(selections), source, alias, List.copyOf(expansions), filter,
                groupOffset, List.copyOf(group), groupAll, having, List.copyOf(ordering), limit, distinct, only, catalog);
    }

    private void finish() {
        take(";");
        if (peek().kind() != Kind.END) throw peek().error("Expected the end of the query");
        for (String name : parameters.keySet()) {
            if (!used.contains(name)) throw new Iql.QueryException(Iql.Code.PARAMETER, "Unused parameter " + name, 0, 0);
        }
    }

    private boolean hasImplicitSourceAlias() {
        Token current = peek();
        if (current.kind() != Kind.WORD || clause(current)) return false;
        if (current.is("LEFT") && startsExpansion(tokens, index + 1)) return false;
        if (!current.is("EXPAND")) return true;
        return !startsExpansion(tokens, index);
    }

    private Expansion expansion(boolean optional) {
        Path path = path();
        require("AS");
        Token alias = alias();
        Path via = take("VIA") ? qualifiedName() : null;
        if (via != null) require("AS");
        Token link = via == null ? null : alias();
        return new Expansion(path, alias, take("AT") ? alias() : null, optional, via, link);
    }

    static boolean startsExpansion(List<Token> tokens, int index) {
        if (index < 0 || index + 1 >= tokens.size() || !tokens.get(index).is("EXPAND")) return false;
        Token path = tokens.get(index + 1);
        return path.is("\\") || path.kind() == Kind.WORD && (!clause(path)
                || index + 2 < tokens.size() && (tokens.get(index + 2).is("->") || tokens.get(index + 2).is("AS")));
    }

    static boolean clause(Token token) {
        return token.is("WHERE") || token.is("HAVING") || token.is("GROUP") || token.is("ORDER") || token.is("LIMIT");
    }

    private Expression condition() { return condition(false); }

    private Expression condition(boolean aggregates) {
        var left = disjunction(aggregates);
        if (!take("=>")) return left;
        var right = disjunction(aggregates);
        if (peek().is("=>")) throw peek().error("Parenthesize nested implications");
        return new Junction(new Not(left), "OR", right);
    }

    private Expression disjunction(boolean aggregates) {
        Expression value = conjunction(aggregates);
        while (take("OR")) value = new Junction(value, "OR", conjunction(aggregates));
        return value;
    }

    private Expression conjunction(boolean aggregates) {
        Expression value = predicate(aggregates);
        while (take("AND")) value = new Junction(value, "AND", predicate(aggregates));
        return value;
    }

    private Expression predicate(boolean aggregates) {
        Expression value = comparison(aggregates);
        if (!truthTest()) return value;
        require("IS");
        boolean negate = take("NOT");
        return new Truth(value, word().text().toUpperCase(java.util.Locale.ROOT), negate);
    }

    private boolean truthTest() {
        if (!peek().is("IS")) return false;
        Token token = tokens.get(index + (tokens.get(index + 1).is("NOT") ? 2 : 1));
        return token.is("TRUE") || token.is("FALSE") || token.is("UNKNOWN");
    }

    private Expression comparison(boolean aggregates) {
        if (++depth > MAX_DEPTH) throw peek().limit("Query is nested too deeply");
        try {
            Expression left = arithmetic(aggregates);
            if (!truthTest() && take("IS")) return stateTest(left);
            boolean negated = take("NOT");
            if (take("IN")) return in(left, negated);
            if (take("BETWEEN")) {
                Literal lower = requireLiteral();
                require("AND");
                return new Between(left, lower, requireLiteral(), negated);
            }
            if (negated) throw peek().error("Expected IN or BETWEEN");
            Token operator = peek();
            if (operator.kind() == Kind.SYMBOL && List.of("==", "!=", "<>", "<", "<=", ">", ">=").contains(operator.text())) {
                index++;
                if (operator.is("==")) operator = new Token(Kind.SYMBOL, "=", operator.start(), operator.end());
                if (peek().is("UNDEFINED")) {
                    if (!List.of("=", "!=", "<>").contains(operator.text())) {
                        throw peek().error("Compare a value to UNDEFINED with ==, != or <>");
                    }
                    index++;
                    return operator.is("=") ? new Not(new Defined(left)) : new Defined(left);
                }
                return new Comparison(left, operator, arithmetic(aggregates));
            }
            return left;
        } finally {
            depth--;
        }
    }

    private Expression stateTest(Expression left) {
        int pathEnd = tokens.get(index - 2).end();
        if (!(left instanceof Path path)) throw peek().error("IS requires an attribute or role path");
        boolean negate = take("NOT");
        if (take("OF")) {
            if (inHaving) throw peek().error("Use class tests in WHERE before grouping");
            boolean only = peek().is("ONLY") && tokens.get(index + 1).kind() == Kind.WORD && take("ONLY");
            return new ClassTest(path, qualifiedName(), only, negate);
        }
        if (peek().is("EMPTY") && inHaving) throw peek().error("Use collection tests in WHERE before grouping");
        if (take("EMPTY")) return new Test(path, State.EMPTY, negate);
        if (take("MISSING")) return new Test(path, State.MISSING, negate);
        if (take("DEFINED")) {
            var start = path.first().start();
            var end = pathEnd;
            throw replace(start, tokens.get(index - 1).end(), (negate ? "NOT(" : "")
                    + "DEFINED(" + input.substring(start, end) + ")" + (negate ? ")" : ""));
        }
        if (take("UNDEFINED")) return new Test(path, State.UNDEFINED, negate);
        if (take("UNRESOLVED")) return new Test(path, State.UNRESOLVED, negate);
        if (take("INCOMPATIBLE")) return new Test(path, State.INCOMPATIBLE, negate);
        if (take("INVALID")) return new Test(path, State.INVALID, negate);
        throw peek().error("Expected OF, EMPTY, MISSING, UNDEFINED, INVALID, UNRESOLVED or INCOMPATIBLE");
    }

    private Expression in(Expression value, boolean negated) {
        if (peek().is("#") || peek().is(":")) return new Branch(value, requireLiteral(), negated);
        require("(");
        var options = new ArrayList<Literal>();
        do { options.add(requireLiteral()); } while (take(","));
        require(")");
        return new In(value, List.copyOf(options), negated);
    }

    private TextSearch textSearch(boolean prefix) {
        Expression value = condition(false);
        require(",");
        var text = requireLiteral();
        if (text.kind() != LiteralKind.TEXT) throw text.token().error("Expected a text literal");
        require(")");
        return new TextSearch(value, text, prefix);
    }

    private Expression exists() {
        if (peek().is("FROM") && tokens.get(index + 1).kind() == Kind.WORD && !tokens.get(index + 1).is("AS")) {
            if (inElementFilter) throw peek().error("An element filter cannot introduce a FROM source");
            index++;
            boolean only = take("ONLY");
            Path source = qualifiedName();
            take("AS");
            Token alias = alias();
            var expansions = new ArrayList<Expansion>();
            while (take("EXPAND")) expansions.add(expansion(false));
            require("WHERE");
            inElementFilter = true;
            Expression condition = condition();
            inElementFilter = false;
            require(")");
            return new SpatialExists(source, only, alias, List.copyOf(expansions), condition);
        }
        Path path = path();
        var test = peek().is("AS") || peek().is("WHERE") ? elementTest("EXISTS") : null;
        require(")");
        return new Exists(path, test);
    }

    private All all() {
        var collection = path();
        var test = elementTest("ALL");
        require(")");
        return new All(collection, test);
    }

    private ElementFilter elementTest(String quantifier) {
        boolean implicit = !take("AS");
        var alias = implicit ? new Token(Kind.WORD, "THIS", peek().start(), peek().end()) : alias();
        if (!take("WHERE")) throw peek().error(quantifier + " requires WHERE followed by an element condition");
        return elementFilter(alias, implicit);
    }

    private Path filteredPath(Path path) {
        if (!peek().is("AS")) return path;
        int step = path.segments().size() - 1;
        var previous = path.selectors().get(step);
        if (previous != null && !(previous instanceof Qualification q && q.selection() == null)) {
            throw peek().error("Use either a selector or AS ... WHERE");
        }
        index++;
        Token alias = alias();
        require("WHERE");
        var selectors = new java.util.HashMap<>(path.selectors());
        var filter = elementFilter(alias, false);
        selectors.put(step, previous instanceof Qualification q ? new Qualification(q.name(), q.fallback(), filter) : filter);
        return new Path(path.segments(), selectors);
    }

    private ElementFilter elementFilter(Token alias, boolean implicit) {
        boolean outerHaving = inHaving;
        boolean outerFilter = inElementFilter;
        inElementFilter = true;
        inHaving = false;
        Expression filter = condition();
        inHaving = outerHaving;
        inElementFilter = outerFilter;
        return new ElementFilter(alias, filter, implicit);
    }

    private Expression intersects(String operation) {
        Path path = path();
        require(",");
        if (!takeCall("BOX")) {
            Path other = path();
            require(")");
            return new SpatialRelation(path, other, operation);
        }
        var coordinates = new ArrayList<Double>(4);
        Token start = peek();
        for (int i = 0; i < 4; i++) {
            if (i > 0) require(",");
            coordinates.add(finiteNumber("BOX coordinates must be finite"));
        }
        if (coordinates.get(0) >= coordinates.get(2) || coordinates.get(1) >= coordinates.get(3)) {
            throw start.error("BOX minimums must be smaller than its maximums");
        }
        require(")");
        require(")");
        return new Intersects(path, List.copyOf(coordinates), operation);
    }

    private WithinDistance withinDistance() {
        Path path = path();
        require(",");
        Token anchor = peek();
        Point point = point();
        require(",");
        var literal = requireLiteral();
        if (literal.kind() != LiteralKind.NUMBER) throw literal.token().error("Expected a number");
        Token radiusToken = literal.token();
        var exact = (BigDecimal) literal.value();
        double radius = exact.doubleValue();
        if (!Double.isFinite(radius)) throw radiusToken.error("Radius must be finite");
        if (exact.signum() < 0) throw radiusToken.error("Radius must be non-negative");
        require(")");
        return new WithinDistance(path, anchor, point.x(), point.y(), radius, literal.unit());
    }

    private Point point() {
        require("POINT");
        require("(");
        double x = finiteNumber("POINT coordinates must be finite");
        require(",");
        double y = finiteNumber("POINT coordinates must be finite");
        require(")");
        return new Point(x, y);
    }

    private double finiteNumber(String message) {
        var literal = numericLiteral();
        double value = ((BigDecimal) literal.value()).doubleValue();
        if (!Double.isFinite(value)) throw literal.token().error(message);
        return value;
    }

    private Literal numericLiteral() {
        var value = requireLiteral();
        if (value.unit() != null) throw value.unit().first().error("A unit is not allowed here");
        if (value.kind() != LiteralKind.NUMBER) throw value.token().error("Expected a number");
        return value;
    }

    private Expression arithmetic(boolean aggregates) {
        Expression result = product(aggregates);
        int operations = 0;
        while (peek().is("+") || peek().is("-")) {
            var operator = tokens.get(index++);
            if (++operations > MAX_DEPTH) throw operator.limit("Arithmetic expression is too long");
            result = new Arithmetic(operator, result, product(aggregates), 0);
        }
        return result;
    }

    private Expression product(boolean aggregates) {
        Expression result = primary(aggregates);
        int operations = 0;
        while (peek().is("*") || peek().is("/")) {
            var operator = tokens.get(index++);
            if (++operations > MAX_DEPTH) throw operator.limit("Arithmetic expression is too long");
            result = new Arithmetic(operator, result, primary(aggregates), 0);
        }
        return result;
    }

    private Expression primary(boolean aggregates) {
        if (take("NOT")) {
            if (!take("(")) {
                Token not = tokens.get(index - 1);
                int start = peek().start();
                predicate(aggregates);
                int end = tokens.get(index - 1).end();
                throw new Iql.QueryException(Iql.Code.SYNTAX, "Use NOT(condition)", not.start(), not.end(),
                        List.of(new Iql.Correction("Enclose the condition in parentheses", List.of(
                                new Iql.TextEdit(start, start, "("), new Iql.TextEdit(end, end, ")")))));
            }
            var operand = condition(aggregates);
            require(")");
            return new Not(operand);
        }
        var literal = literal();
        if (literal != null) return literal;
        Token name = peek();
        if (inHaving && (peek().is("ALL") || peek().is("EXISTS") || peek().is("INTERSECTS") || peek().is("DISJOINT")
                || peek().is("WITHIN") || peek().is("WITHIN_DISTANCE")) && tokens.get(index + 1).is("(")) {
            throw peek().error("Use row predicates in WHERE before grouping");
        }
        if (takeCall("DEFINED")) {
            var value = condition(aggregates);
            require(")");
            return new Defined(value);
        }
        if (takeCall("IS_DUPLICATE")) {
            if (inHaving || inElementFilter) throw tokens.get(index - 2).error("Use IS_DUPLICATE on the outer source");
            var fields = new ArrayList<Path>();
            do { fields.add(path()); } while (take(","));
            require(")");
            return new Duplicate(List.copyOf(fields));
        }
        if (takeCall("ALL")) return all();
        if (takeCall("EXISTS")) return exists();
        for (String operation : List.of("INTERSECTS", "WITHIN", "DISJOINT")) {
            if (takeCall(operation)) return intersects(operation);
        }
        if (takeCall("WITHIN_DISTANCE")) return withinDistance();
        if (takeCall("CONTAINS")) return textSearch(false);
        if (takeCall("STARTS_WITH")) return textSearch(true);
        if (take("(")) {
            Expression nested = condition(aggregates);
            require(")");
            return nested;
        }
        if (peek().is("CASE") && tokens.get(index + 1).is("WHEN")) {
            index++;
            var arguments = new ArrayList<Expression>();
            while (take("WHEN")) {
                arguments.add(condition(aggregates));
                require("THEN");
                arguments.add(condition(aggregates));
            }
            if (take("ELSE")) arguments.add(condition(aggregates));
            require("END");
            return new Call(name, arguments);
        }
        if (takeCall("COALESCE") || takeCall("YEAR") || takeCall("MONTH") || takeCall("DAY") || takeCall("DATE")) {
            var arguments = new ArrayList<Expression>();
            do { arguments.add(condition(aggregates)); } while (take(","));
            require(")");
            return new Call(name, arguments);
        }
        if (takeCall("CONVERT_UNIT")) {
            var input = condition(aggregates);
            require(",");
            var unit = qualifiedName();
            require(")");
            return new Call(name, List.of(input), 0, unit);
        }
        if (takeCall("ABS") || takeCall("ROUND")) {
            if (++depth > MAX_DEPTH) throw name.limit("Query is nested too deeply");
            Expression argument = arithmetic(aggregates);
            int scale = 0;
            if (name.is("ROUND") && take(",")) {
                var digits = numericLiteral();
                try {
                    scale = ((BigDecimal) digits.value()).intValueExact();
                    if (scale < -19 || scale > 18) throw new ArithmeticException();
                } catch (ArithmeticException ex) {
                    throw digits.token().error("ROUND requires an integer from -19 to 18");
                }
            }
            require(")");
            depth--;
            return new Arithmetic(name, argument, null, scale);
        }
        if (name.kind() == Kind.WORD && tokens.get(index + 1).is("(")) {
            for (var operation : Aggregate.values()) {
                if (!takeCall(operation.name())) continue;
                if (!aggregates) throw name.error("Group aggregates are unavailable in this expression. Use HAVING to filter groups");
                if (operation == Aggregate.COUNT_IF) {
                    boolean outerHaving = inHaving;
                    inHaving = false;
                    Expression test = condition(false);
                    inHaving = outerHaving;
                    require(")");
                    return new AggregateCall(name, operation, test, false);
                }
                boolean count = operation == Aggregate.COUNT;
                boolean distinct = count && peek().is("DISTINCT") && tokens.get(index + 1).kind() == Kind.WORD
                        && take("DISTINCT");
                Expression argument = count && !distinct && take("*") ? null : condition(false);
                require(")");
                return new AggregateCall(name, operation, argument, distinct);
            }
        }
        return pathOrFunction(aggregates);
    }

    private Literal requireLiteral() {
        Literal literal = literal();
        if (literal == null) throw peek().error("Expected a literal");
        return literal;
    }

    private Literal literal() {
        var value = unqualifiedLiteral();
        if (value == null || value.kind() != LiteralKind.NUMBER || !take("[")) return value;
        var unit = qualifiedName();
        require("]");
        return new Literal(value.token(), value.kind(), value.value(), unit);
    }

    private Literal unqualifiedLiteral() {
        Token token = peek();
        if (take(">")) {
            var name = qualifiedName();
            return new Literal(new Token(Kind.WORD, ">" + name.name(), token.start(), name.last().end()),
                    LiteralKind.CLASS, name);
        }
        if (take(":")) {
            var name = word();
            var range = new Token(Kind.WORD, name.text(), token.start(), name.end());
            var value = parameters.get(name.text());
            used.add(name.text());
            return switch (value) {
                case String s -> new Literal(range, LiteralKind.TEXT, s);
                case java.time.LocalDate day -> new Literal(range, LiteralKind.TEXT, day.toString());
                case java.time.LocalTime time -> new Literal(range, LiteralKind.TIME, time.toString());
                case java.time.LocalDateTime stamp -> new Literal(range, LiteralKind.DATETIME, stamp.toString());
                case Boolean b -> new Literal(range, LiteralKind.BOOLEAN, b);
                case Iql.EnumValue e -> new Literal(range, LiteralKind.ENUMERATION, e.path());
                case BigDecimal n -> new Literal(range, LiteralKind.NUMBER, n);
                case Number n when n instanceof Integer || n instanceof Long || n instanceof Short
                        || n instanceof Byte || n instanceof java.math.BigInteger ->
                        new Literal(range, LiteralKind.NUMBER, new BigDecimal(n.toString()));
                case null, default -> throw new Iql.QueryException(Iql.Code.PARAMETER,
                        "Missing or unsupported parameter " + name.text(), range.start(), range.end());
            };
        }
        if (token.kind() == Kind.STRING) {
            index++;
            return new Literal(token, LiteralKind.TEXT, token.text());
        }
        if ((token.is("+") || token.is("-")) && tokens.get(index + 1).kind() == Kind.NUMBER) {
            var magnitude = tokens.get(++index);
            token = new Token(Kind.NUMBER, token.text() + magnitude.text(), token.start(), magnitude.end());
        }
        if (token.kind() == Kind.NUMBER) {
            index++;
            return new Literal(token, LiteralKind.NUMBER, number(token));
        }
        if ((token.is("TRUE") || token.is("FALSE")) && !tokens.get(index + 1).is("->")) {
            throw replace(token.start(), token.end(), token.is("TRUE") ? "#true" : "#false");
        }
        if (take("#")) {
            Path path = qualifiedName();
            if (path.name().equals("true") || path.name().equals("false")) {
                return new Literal(new Token(Kind.SYMBOL, "#" + path.name(), token.start(), path.last().end()),
                        LiteralKind.BOOLEAN, Boolean.valueOf(path.name()));
            }
            return new Literal(new Token(token.kind(), token.text(), token.start(), path.last().end()),
                    LiteralKind.ENUMERATION, path.name());
        }
        return null;
    }

    private Expression pathOrFunction(boolean aggregates) {
        Token name = peek();
        if (name.is("INTERLIS") && tokens.get(index + 1).is(".")) {
            index += 2;
            Token function = word();
            var builtin = IqlBuiltin.find(function.text());
            if (builtin == null) throw function.error("Unknown INTERLIS function " + function.text());
            var token = new Token(Kind.WORD, "INTERLIS." + builtin.spelling, name.start(), function.end());
            require("(");
            if (builtin == IqlBuiltin.ELEMENT_COUNT || builtin == IqlBuiltin.OBJECT_COUNT) {
                Path path = filteredPath(path());
                require(")");
                return new Function(token, path);
            }
            var arguments = new ArrayList<Expression>();
            for (int i = 0; i < builtin.arguments.size(); i++) {
                if (i > 0) require(",");
                arguments.add(condition(aggregates));
            }
            require(")");
            return new Call(token, arguments);
        }
        for (String function : VALUE_FUNCTIONS) {
            if (takeCall(function)) {
                if (name.is("ELEMENT_COUNT") && take("DISTINCT")) {
                    name = new Token(Kind.WORD, "ELEMENT_COUNT DISTINCT", name.start(), tokens.get(index - 1).end());
                }
                if (ENUM_FUNCTIONS.contains(function)) {
                    Expression argument = condition(false);
                    int level = 0;
                    if (name.is("ENUM_LEVEL")) {
                        require(",");
                        var number = numericLiteral();
                        try {
                            level = ((BigDecimal) number.value()).intValueExact();
                        } catch (ArithmeticException ex) {
                            throw number.token().error("Expected a positive integer level up to 2147483647");
                        }
                        if (level < 1) throw number.token().error("Expected a positive enumeration level");
                    }
                    require(")");
                    return new Call(name, List.of(argument), level);
                }
                Path path = path();
                if (name.is("AREA") || name.is("LENGTH") || name.is("DISTANCE")) {
                    Point point = null;
                    if (name.is("DISTANCE")) {
                        require(",");
                        point = point();
                    }
                    require(")");
                    return new Measurement(name, path, point);
                }
                if (name.is("ELEMENT_COUNT")) path = filteredPath(path);
                require(")");
                return new Function(name, path);
            }
        }
        return path();
    }

    private static BigDecimal number(Token token) {
        if (token.kind() != Kind.NUMBER) throw token.error("Expected a numeric literal");
        try {
            return new BigDecimal(token.text());
        } catch (NumberFormatException ex) {
            throw new Iql.QueryException(Iql.Code.PRECISION, "Numeric literal cannot be represented", token.start(), token.end());
        }
    }

    private Path qualifiedName() {
        var names = new ArrayList<Token>();
        do {
            if (names.size() == MAX_DEPTH) throw peek().limit("Name is too long");
            names.add(word());
        } while (take("."));
        return new Path(names);
    }

    private Path catalogPath() {
        var names = new ArrayList<>(qualifiedName().segments());
        int root = names.size();
        while (take("->")) {
            if (names.size() == MAX_DEPTH) throw peek().limit("Path is too long");
            names.add(word());
        }
        return new Path(names, Map.of(), root);
    }

    private Path path() {
        var segments = new ArrayList<Token>();
        var selectors = new java.util.HashMap<Integer, Selector>();
        do {
            if (segments.size() == MAX_DEPTH) throw peek().limit("Path is too long");
            if (take("\\")) {
                var slash = tokens.get(index - 1);
                var role = word();
                segments.add(new Token(Kind.WORD, "\\" + role.text(), slash.start(), role.end()));
            } else segments.add(word());
            if (take("[")) {
                Selector selected;
                if (!segments.getLast().text().startsWith("\\") && peek().kind() == Kind.WORD
                        && !peek().is("FIRST") && !peek().is("LAST") && qualifierAhead()) {
                    var name = qualifiedName();
                    var first = name.first();
                    var fallback = name.segments().size() > 1 ? null : new ElementFilter(
                            new Token(Kind.WORD, "THIS", first.start(), first.end()), name, true);
                    require("]");
                    Selector selection = null;
                    if (take("[")) {
                        selection = selector();
                        require("]");
                    }
                    selected = new Qualification(name, fallback, selection);
                } else {
                    selected = selector();
                    require("]");
                }
                selectors.put(segments.size() - 1, selected);
                if (peek().is("[")) throw peek().error("Use only one position or filter per collection step");
            }
        } while (take("->"));
        if (peek().is(".") && index + 2 < tokens.size() && tokens.get(index + 2).is("(")) {
            throw tokens.get(index + 1).error("External INTERLIS functions are not supported in IQL");
        }
        if (peek().is(".")) throw replace(peek().start(), peek().end(), "->");
        return new Path(segments, selectors);
    }

    private boolean qualifierAhead() {
        int i = index + 1;
        while (tokens.get(i).is(".") && tokens.get(i + 1).kind() == Kind.WORD) i += 2;
        return tokens.get(i).is("]");
    }

    private Selector selector() {
        var token = peek();
        if (token.is("]")) throw token.error("Expected a position or element predicate");
        if (token.kind() != Kind.END && tokens.get(index + 1).is("]")) {
            if (take("FIRST") || take("LAST")) {
                return new PositionSelector(new PathIndex(token.is("FIRST") ? PathIndex.Kind.FIRST : PathIndex.Kind.LAST,
                        java.util.Optional.empty()));
            }
            if (token.kind() == Kind.NUMBER) {
                if (!token.text().matches("[0-9]+")) throw token.error("Expected a positive index");
                if (token.text().length() > 1024) throw token.limit("Index too long");
                var number = new java.math.BigInteger(token.text());
                if (number.signum() == 0) throw token.error("Positions start at 1");
                index++;
                return new PositionSelector(new PathIndex(PathIndex.Kind.POSITION, java.util.Optional.of(number)));
            }
        }
        return elementFilter(new Token(Kind.WORD, "THIS", token.start(), token.end()), true);
    }

    private Token alias() {
        if (peek().is("THIS")) throw peek().error("THIS denotes the current object or element");
        return word();
    }

    private Token word() {
        Token token = peek();
        if (token.kind() != Kind.WORD) throw token.error("Expected an INTERLIS name");
        index++;
        return token;
    }

    private boolean take(String text) {
        if (!peek().is(text)) return false;
        index++;
        return true;
    }

    private boolean takeCall(String name) {
        if (!peek().is(name) || !tokens.get(index + 1).is("(")) return false;
        index += 2;
        return true;
    }

    private void require(String text) {
        if (!take(text)) throw peek().error("Expected " + text);
    }

    private Token peek() { return tokens.get(index); }
}
