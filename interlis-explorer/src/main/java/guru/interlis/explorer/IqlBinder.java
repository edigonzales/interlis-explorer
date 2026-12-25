package guru.interlis.explorer;

import guru.interlis.explorer.QueryCursor.Kind;
import guru.interlis.model.*;
import guru.interlis.transfer.AttributeSlot;
import guru.interlis.transfer.ObjectDescriptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static guru.interlis.explorer.IqlModel.shortName;
import static guru.interlis.explorer.IqlSyntax.*;

/** Resolves lexical scopes against one transfer plan. None of these records contains physical SQL names. */
final class IqlBinder {
    enum Metric { METRES, SQUARE_METRES }

    record Type(Kind kind, TypeDescriptor value, ObjectDescriptor row, IqlModel.Role role, Metric metric, SymbolId literalUnit,
                String coordinateSystem, Type container) {
        Type(Kind kind, TypeDescriptor value, ObjectDescriptor row, IqlModel.Role role, Metric metric,
             SymbolId literalUnit, String coordinateSystem) {
            this(kind, value, row, role, metric, literalUnit, coordinateSystem, null);
        }
        Type inside(Type owner) {
            return new Type(kind, value, row, role, metric, literalUnit, coordinateSystem, owner);
        }
        Type(Kind kind, TypeDescriptor value, ObjectDescriptor row, IqlModel.Role role, Metric metric) {
            this(kind, value, row, role, metric, null, null);
        }
        // A projected structure belongs to the original slot, potentially
        // several steps below the base object of a projection view.
        Type ownerOf(IqlModel model, IqlModel.Member member) {
            if (row.kind() != SymbolKind.VIEW) return this;
            var view = model.view(row);
            Type owner = object(view.base());
            var path = view.columns().get(member.name());
            for (var step : path.subList(0, path.size() - 1)) {
                var target = model.target(step).orElseThrow();
                owner = object(target).inside(target.kind() == SymbolKind.STRUCTURE ? owner : null);
            }
            return owner;
        }

        SymbolId unit() {
            return value instanceof NumericType number ? number.range().unit().orElse(null) : literalUnit;
        }
        static Type object(ObjectDescriptor type) { return new Type(Kind.OBJECT, null, type, null, null); }
        static Type computed(Kind kind) { return new Type(kind, null, null, null, null); }
        static Type attribute(TypeDescriptor type) { return new Type(kindOf(type), type, null, null, null); }
        boolean quantity() {
            return unit() != null || metric != null || value instanceof NumericType number
                    && (number.range().referenceSystem().isPresent() || number.range().circular()
                        || number.range().direction() != NumericDirection.NONE);
        }
        boolean scalar() { return kind != Kind.GEOMETRY && kind != Kind.OBJECT && kind != Kind.VALUE; }
    }

    /** Shared checks for bound arguments and unfinished argument lists in completion. */
    enum Argument {
        ANY, COLLECTION, STRUCTURES, ROLE_TARGETS, ELEMENT, NUMBER, EXTREMUM, CALENDAR,
        GEOMETRY, SURFACE, LINE, INSTANCE, CLASS, OBJECT_ALIAS, TEXT, SINGLE_TEXT, ENUM_VALUE, ENUMERATION, ORIGINAL;

        boolean accepts(IqlModel model, Type type) {
            return switch (this) {
                case ANY -> true;
                case ORIGINAL -> type.row() == null;
                case STRUCTURES -> type.value() instanceof CollectionType list
                        && model.type(list.elementType()) instanceof StructureValueType;
                case ROLE_TARGETS -> type.role() != null && model.collectionTarget(type.role()).isPresent();
                case COLLECTION, ELEMENT -> type.value() instanceof CollectionType || ROLE_TARGETS.accepts(model, type);
                case NUMBER -> type.kind() == Kind.NUMBER;
                case EXTREMUM -> type.kind() == Kind.NUMBER || temporal(type.kind());
                case CALENDAR -> type.kind() == Kind.DATE || type.kind() == Kind.DATETIME;
                case GEOMETRY -> type.kind() == Kind.GEOMETRY;
                case SURFACE -> type.value() != null && IqlModel.isSurface(type.value());
                case LINE -> type.value() instanceof GeometryType && !IqlModel.isSurface(type.value());
                case OBJECT_ALIAS -> type.row() != null && type.row().kind() != SymbolKind.STRUCTURE
                        || type.role() != null && !type.role().multiple() || type.value() instanceof ReferenceType;
                case INSTANCE -> type.value() instanceof StructureValueType || type.row() != null
                        && type.row().kind() != SymbolKind.ASSOCIATION || type.row() == null && OBJECT_ALIAS.accepts(model, type);
                case CLASS -> type.value() instanceof ClassValueType;
                case TEXT -> type.kind() == Kind.TEXT && !(type.value() instanceof ClassValueType);
                case SINGLE_TEXT -> TEXT.accepts(model, type)
                        && (!(type.value() instanceof TextType t) || t.textKind() != TextKind.MTEXT);
                case ENUM_VALUE -> type.value() instanceof EnumerationType e && !e.treeValues();
                case ENUMERATION -> type.value() instanceof EnumerationType;
            };
        }
    }

    record BoundFilter(int step, Type element, ElementFilter syntax, List<?> identity) {
        @Override public boolean equals(Object other) {
            return other instanceof BoundFilter f && step == f.step && element.equals(f.element)
                    && identity.equals(f.identity);
        }

        @Override public int hashCode() { return java.util.Objects.hash(step, element, identity); }
    }

    record BoundPath(String root, List<IqlModel.Step> steps, Type type, int expansionIndex,
                     Map<Integer, PathIndex> indices, BoundFilter filter, List<Integer> segments) {
        BoundPath {
            steps = List.copyOf(steps);
            segments = List.copyOf(segments);
        }

        boolean endsAtParent() {
            return !steps.isEmpty() && steps.getLast() == IqlModel.Parent.INSTANCE;
        }

        BoundPath semantic() {
            return segments.isEmpty() ? this : new BoundPath(root, steps, type, expansionIndex, indices, filter, List.of());
        }
    }

    record LiteralValue(Kind kind, Object value) {}
    record Key(String function, BoundPath path, List<?> arguments) {
        Key { if (path != null) path = path.semantic(); }
    }
    record Ordering(Expression expression, int projection, boolean descending, EnumerationType enumeration) {}
    record BoundExpression(Expression expression, Type type, Token anchor, boolean aggregate, int weight) {}
    record Projection(Selection selection, BoundExpression value, boolean geometry) {
        Type type() { return value.type(); }
    }

    // References point to the original expression. Never duplicate text, parameter
    // positions or attribution. Bound the cost before structural hashing or SQL rendering.
    private final Map<Expression, BoundExpression> selected = new java.util.IdentityHashMap<>();

    private int weight(Expression expression) {
        var prior = selected.get(expression);
        if (prior != null) return prior.weight();
        int result = 1;
        if (expression instanceof AggregateCall a && a.argument() != null) result += weight(a.argument());
        for (var operand : operands(expression)) {
            result += weight(operand);
            if (result > 4096) throw anchor(expression).limit("SELECT alias expression is too large");
        }
        return result;
    }
    record Correlation(ObjectDescriptor source, Path outer, Path inner, boolean reverse,
                       String operation, Expression local) {}
    record Bound(Query query, IqlCatalogSql.Relation catalog, ObjectDescriptor source, Token alias, List<Projection> columns,
                 IqlKeys keys, Map<Literal, LiteralValue> literals,
                 Map<Expression, EnumerationType> orderings, Map<Call, IqlConversion> conversions,
                 Map<Literal, List<String>> branches,
                 Map<ClassTest, List<ObjectDescriptor>> classes, Set<Comparison> objectComparisons,
                 Map<SpatialExists, Correlation> correlations,
                 List<Expression> groups, Expression having, List<Ordering> order, boolean aggregate, boolean navigable) {
        Map<Path, BoundPath> paths() { return keys.paths(); }

        Bound {
            columns = List.copyOf(columns);
            keys = new IqlKeys(Map.copyOf(keys.paths()), Map.copyOf(keys.declarations()));
            literals = Map.copyOf(literals);
            orderings = Map.copyOf(orderings);
            conversions = Map.copyOf(conversions);
            branches = Map.copyOf(branches);
            classes = Map.copyOf(classes);
            objectComparisons = Set.copyOf(objectComparisons);
            correlations = Map.copyOf(correlations);
            groups = List.copyOf(groups);
            order = List.copyOf(order);
        }
    }

    private record Scope(Map<String, Type> aliases, String implicit) {
        Scope with(Token alias, Type type, boolean makeImplicit) {
            var copy = new HashMap<>(aliases);
            copy.put(alias.text(), type);
            return new Scope(copy, makeImplicit ? alias.text() : implicit);
        }
    }

    private final Map<SpatialExists, Correlation> correlations = new HashMap<>();
    private final Set<Comparison> objectComparisons = new java.util.HashSet<>();
    private final Map<ClassTest, List<ObjectDescriptor>> classes = new HashMap<>();
    private final Map<Call, IqlConversion> conversions = new HashMap<>();
    private final Map<Expression, EnumerationType> orderings = new HashMap<>();
    private final Map<Literal, List<String>> branches = new HashMap<>();
    private final Map<Literal, LiteralValue> literals = new HashMap<>();
    private final IqlModel model;
    private final Map<Path, BoundPath> paths = new HashMap<>();
    private final Map<Path, SymbolRef> declarations = new HashMap<>();
    private final IqlKeys keys = new IqlKeys(paths, declarations);

    private final IqlDiagnostics diagnostics;
    private final Query syntax;

    private final IqlCatalogSql.Relation catalog;

    IqlBinder(IqlModel model, Query syntax, String text, IqlCatalogSql.Relation catalog) {
        this.catalog = catalog;
        this.model = model;
        this.syntax = syntax;
        diagnostics = new IqlDiagnostics(model, text);
    }

    private ObjectDescriptor source(Path path) {
        var matches = model.matchingSources(path.name());
        if (matches.isEmpty() && model.unsupportedView(path.name())) {
            throw path.first().error("Unsupported INTERLIS view " + path.name());
        }
        if (matches.isEmpty()) throw diagnostics.source(path, matches, null);
        if (matches.size() > 1) throw diagnostics.ambiguousSource(path, matches);
        return matches.getFirst();
    }

    private record Input(Scope scope, boolean navigable) {}

    private Input input(ObjectDescriptor source, Token root, List<Expansion> expansions) {
        var scope = new Scope(Map.of(root.text(), Type.object(source)), root.text());
        boolean navigable = source.kind() != SymbolKind.ASSOCIATION;
        Token previous = null;
        for (var expansion : expansions) {
            if (previous != null && !expansion.path().first().text().equals(previous.text())) {
                throw expansion.path().first().error("A following EXPAND must start at " + previous.text());
            }
            var field = path(scope, expansion.path(), PathUse.COLLECTION);
            var element = element(field, expansion.path().last(), false);
            var name = expansion.alias();
            if (scope.aliases().containsKey(name.text())) throw name.error("Duplicate EXPAND alias");
            scope = scope.with(name, element, false);
            if (expansion.via() != null) {
                var via = expansion.via();
                if (field.role() == null || field.role().link() || !model.matchingSources(via.name()).equals(List.of(field.role().association()))) {
                    throw via.last().error("VIA requires the association of the expanded role");
                }
                var link = expansion.link();
                if (scope.aliases().containsKey(link.text())) throw link.error("Duplicate VIA alias");
                scope = scope.with(link, Type.object(field.role().association()), false);
            }
            if (field.role() != null) navigable = field.role().link() || element.row().kind() == SymbolKind.CLASS;
            if (expansion.position() != null) {
                var pos = expansion.position();
                boolean ordered = field.role() == null
                        ? ((CollectionType) field.value()).collectionKind() == CollectionKind.LIST
                        : field.role().ordered();
                if (!ordered) throw pos.error("AT requires a LIST or ORDERED role");
                if (scope.aliases().containsKey(pos.text())) throw pos.error("Duplicate AT alias");
                scope = scope.with(pos, Type.computed(Kind.NUMBER), false);
            }
            previous = name;
        }
        return new Input(scope, navigable);
    }

    /** Bind only complete earlier columns. Completion must work before WHERE or GROUP BY is complete. */
    List<Projection> completionColumns() {
        var root = syntax.alias() == null ? syntax.source().last() : syntax.alias();
        var scope = input(source(syntax.source()), root, syntax.expansions()).scope();
        return projections(scope, syntax.selections().stream().filter(s -> !s.wildcard()).toList());
    }

    private List<Projection> projections(Scope scope, List<Selection> selections) {
        var columns = new ArrayList<Projection>();
        for (var selection : selections) {
            var value = selection.expression();
            if (!columns.isEmpty() && !selection.wildcard()) {
                value = aliases(scope, value, columns, Clause.SELECT);
                selection = new Selection(value, selection.alias(), selection.geometry(), false);
            }
            var token = anchor(value);
            int weight = weight(value);
            var type = expression(scope, value);
            boolean geometry = selection.geometry() || !selection.wildcard() && type.kind() == Kind.GEOMETRY;
            if (geometry && type.kind() != Kind.GEOMETRY) throw token.error("GEOMETRY requires a geometry attribute");
            var bound = new BoundExpression(value, type, token, containsAggregate(value), weight);
            selected.put(value, bound);
            columns.add(new Projection(selection, bound, geometry));
        }
        return columns;
    }

    Bound bind() {
        var query = syntax;
        var source = catalog == null ? source(query.source()) : null;
        var root = query.alias() == null ? query.source().last() : query.alias();
        if (catalog != null && !query.expansions().isEmpty()) {
            throw query.expansions().getFirst().path().first().error("Cannot expand a catalog");
        }
        var input = catalog == null ? input(source, root, query.expansions())
                : new Input(new Scope(Map.of(), root.text()), false);
        var scope = input.scope();
        boolean navigable = input.navigable();
        var grouping = query.group();
        if (query.groupAll() != null) {
            if (query.selections().isEmpty() || query.selections().stream().anyMatch(Selection::wildcard)) {
                throw query.groupAll().error("GROUP BY ALL requires explicit SELECT columns");
            }
        }
        var selections = new ArrayList<Selection>();
        if (query.selections().isEmpty()) {
            if (catalog == null) selections.addAll(star(source, query.source().last(), root));
            else selections.addAll(catalogStar(root));
        }
        for (var selection : query.selections()) {
            if (selection.wildcard()) {
                var alias = anchor(selection.expression());
                if (catalog != null) {
                    if (query.alias() == null || !alias.text().equals(root.text())) throw alias.error("Unknown catalog alias");
                    selections.addAll(catalogStar(alias));
                    continue;
                }
                var type = scope.aliases().get(alias.is("THIS") ? scope.implicit() : alias.text());
                if (type == null || type.row() == null) throw alias.error("Expected an object or structure alias before ->*");
                selections.addAll(star(type.row(), alias, alias));
            } else selections.add(selection);
        }
        var columns = projections(scope, selections);
        if (query.groupAll() != null) grouping = columns.stream().map(Projection::value)
                .filter(value -> !value.aggregate()).map(BoundExpression::expression).toList();
        boolean grouped = !grouping.isEmpty();
        boolean aggregate = grouped || columns.stream().anyMatch(c -> c.value().aggregate());
        if (grouped && selections.stream().anyMatch(Selection::wildcard)) throw root.error("GROUP BY requires explicit SELECT columns");
        for (var column : columns) {
            var token = column.value().anchor();
            if ((aggregate || query.distinct()) && !column.type().scalar()) throw token.error("Expected a scalar projection");
            if (aggregate && !grouped && !column.value().aggregate()) throw diagnostics.grouping(syntax, token);
        }
        if (query.filter() != null) {
            var filter = aliases(scope, query.filter(), columns, Clause.WHERE);
            predicate(scope, filter);
            query = new Query(query.selections(), query.source(), query.alias(), query.expansions(), filter,
                    query.groupOffset(), query.group(), query.groupAll(), query.having(), query.order(), query.limit(), query.distinct(), query.only(), query.catalog());
        }
        var groups = new LinkedHashMap<Key, Expression>();
        for (var group : grouping) {
            if (query.groupAll() != null) {
                // Selected expressions are already bound and scalar. Do not reinterpret them as aliases.
                groups.putIfAbsent(key(group), group);
                continue;
            }
            group = aliases(scope, group, columns, Clause.GROUP);
            checkScalar(scope, group);
            groups.putIfAbsent(key(group), group);
        }
        for (var projection : columns) {
            var expression = projection.selection().expression();
            if (aggregate) requireGrouped(expression, groups);
            if (query.distinct() && !aggregate) groups.putIfAbsent(key(expression), expression);
        }
        Expression having = null;
        if (query.having() != null) {
            if (!aggregate) throw query.having().keyword().error("HAVING requires a group or aggregate");
            having = aliases(scope, query.having().condition(), columns, Clause.HAVING);
            predicate(scope, having);
            requireGrouped(having, groups);
        }
        if (aggregate && !grouped && !query.order().isEmpty()) {
            throw anchor(query.order().getFirst().expression()).error("ORDER BY is unavailable for a single aggregate row");
        }
        var order = new ArrayList<Ordering>();
        for (var sort : query.order()) {
            var expression = sort.expression();
            int match = aliasIndex(columns, expression);
            if (match < 0) expression = aliases(scope, expression, columns, Clause.ORDER);
            Type type = match >= 0 ? columns.get(match).type() : checkScalar(scope, expression);
            if (!type.scalar()) throw anchor(expression).error("ORDER BY requires a scalar value");
            if (match < 0 && !groups.isEmpty() && !groupedSort(expression, groups)) {
                throw anchor(expression).error("ORDER BY requires a grouping key or SELECT alias");
            }
            order.add(new Ordering(expression, match, sort.descending(),
                    type.value() instanceof EnumerationType enumeration ? enumeration : null));
        }
        return new Bound(query, catalog, source, root, columns, keys, literals, orderings, conversions, branches, classes, objectComparisons, correlations, List.copyOf(groups.values()), having, order,
                aggregate, navigable && !aggregate && !query.distinct());
    }

    // Substitute once. Aggregates, collection filters and independent sources bind their own input.
    private enum Clause { SELECT, WHERE, HAVING, GROUP, ORDER }

    private Expression aliases(Scope scope, Expression e, List<Projection> columns, Clause clause) {
        boolean having = clause == Clause.HAVING || clause == Clause.ORDER;
        java.util.function.UnaryOperator<Expression> resolve = child -> aliases(scope, child, columns, clause);
        return switch (e) {
            case AggregateCall call when call.argument() != null -> {
                var argument = resolve.apply(call.argument());
                if (containsAggregate(argument)) throw call.name().error("Cannot nest group aggregates");
                yield new AggregateCall(call.name(), call.operation(), argument, call.distinct());
            }
            case Junction j -> new Junction(resolve.apply(j.left()), j.operator(), resolve.apply(j.right()));
            case Not n -> new Not(resolve.apply(n.operand()));
            case Truth n -> new Truth(resolve.apply(n.operand()), n.value(), n.negated());
            case Comparison c -> new Comparison(resolve.apply(c.left()), c.operator(), resolve.apply(c.right()));
            case In i -> new In(resolve.apply(i.value()), i.options(), i.negated());
            case Branch i -> new Branch(resolve.apply(i.value()), i.node(), i.negated());
            case Between b -> new Between(resolve.apply(b.value()), b.lower(), b.upper(), b.negated());
            case Arithmetic a -> new Arithmetic(a.operator(), resolve.apply(a.left()),
                    a.right() == null ? null : resolve.apply(a.right()), a.scale());
            case Call c -> {
                var arguments = c.arguments().stream().map(resolve).toList();
                if (c.enumeration()) {
                    var alias = selected.get(arguments.getFirst());
                    if (alias != null && !Argument.ENUMERATION.accepts(model, alias.type())) {
                        throw anchor(c.arguments().getFirst()).error(c.name().text() + " requires an enumeration value");
                    }
                }
                yield new Call(c.name(), arguments, c.level(), c.unit());
            }
            case TextSearch t -> new TextSearch(resolve.apply(t.value()), t.text(), t.prefix());
            case Defined d -> new Defined(resolve.apply(d.value()));
            case Test t -> new Test(pathArgument(t.path(), resolve, t.state().name()), t.state(), t.negated());
            case Function f -> new Function(f.name(), pathArgument(f.path(), resolve, f.name().text()));
            case Measurement m -> new Measurement(m.name(), pathArgument(m.path(), resolve, m.name().text()), m.point());
            case ClassTest t -> new ClassTest(pathArgument(t.object(), resolve, "IS OF"), t.type(), t.only(), t.negated());
            case Duplicate d -> new Duplicate(d.fields().stream().map(p -> pathArgument(p, resolve, "IS_DUPLICATE")).toList());
            case Intersects i -> new Intersects(pathArgument(i.path(), resolve, i.operation()), i.box(), i.operation());
            case SpatialRelation r -> new SpatialRelation(pathArgument(r.path(), resolve, r.operation()),
                    pathArgument(r.other(), resolve, r.operation()), r.operation());
            case WithinDistance w -> new WithinDistance(pathArgument(w.path(), resolve, "WITHIN_DISTANCE"),
                    w.anchor(), w.x(), w.y(), w.radius(), w.unit());
            case Exists x -> new Exists(pathArgument(x.path(), resolve, "EXISTS"), x.test());
            case All a -> new All(pathArgument(a.path(), resolve, "ALL"), a.test());
            case Path p -> {
                if (!having && (p.segments().size() != 1 || scope.aliases().containsKey(p.name())
                        && (syntax.alias() != null || !scope.implicit().equals(p.name()))
                        || hasMember(scope, p.name()))) yield p;
                int index = aliasIndex(columns, p);
                if (index < 0) {
                    if (catalog == null && p.segments().size() == 1 && p.selectors().isEmpty()
                            && !p.first().is("THIS") && !p.name().equals("PARENT") && !scope.aliases().containsKey(p.name()) && !hasMember(scope, p.name())
                            && columns.stream().anyMatch(c -> c.selection().alias() != null)) {
                        var names = new ArrayList<>(scope.aliases().keySet());
                        for (var c : columns) if (c.selection().alias() != null) names.add(c.selection().alias().text());
                        throw diagnostics.member(scope.aliases().get(scope.implicit()).row(), p.first(), names, true);
                    }
                    yield p;
                }
                var column = columns.get(index);
                var value = column.selection().expression();
                if ((clause == Clause.WHERE || clause == Clause.GROUP) && column.value().aggregate()) {
                    throw p.last().error("Use aggregate aliases in HAVING");
                }
                yield value;
            }
            default -> e;
        };
    }

    private static Path pathArgument(Path path, java.util.function.UnaryOperator<Expression> resolve, String operation) {
        if (!(resolve.apply(path) instanceof Path original)) {
            throw path.last().error(operation + " requires an original attribute or role path. "
                    + "Use DEFINED to inspect a calculated value");
        }
        if (original == path) return original;
        // Keep the member identity. Diagnostics and use-specific binding (e.g. element
        // aggregation) belong to this occurrence of the alias, not the declaring column.
        var parts = new ArrayList<>(original.segments());
        var member = parts.removeLast();
        parts.add(new Token(member.kind(), member.text(), path.last().start(), path.last().end()));
        return new Path(parts, original.selectors(), original.qualification());
    }

    // Derive a sort key only from values already constant within the group.
    // Identity and state functions can depend on occurrences beyond the grouped scalar.
    private boolean groupedSort(Expression expression, Map<Key, Expression> groups) {
        if (groups.containsKey(key(expression)) || expression instanceof Literal) return true;
        if (expression instanceof Call || expression instanceof Arithmetic) {
            return operands(expression).stream().allMatch(arg -> groupedSort(arg, groups));
        }
        return false;
    }

    private void requireGrouped(Expression expression, Map<Key, Expression> groups) {
        if (expression instanceof AggregateCall || expression instanceof Literal) return;
        if (!containsAggregate(expression) && groups.containsKey(key(expression))) return;
        var operands = operands(expression);
        if (!operands.isEmpty()) {
            operands.forEach(arg -> requireGrouped(arg, groups));
            return;
        }
        throw anchor(expression).error("Selected values must appear in GROUP BY. Include the missing key or use GROUP BY ALL");
    }

    private static int aliasIndex(List<Projection> columns, Expression expression) {
        if (!(expression instanceof Path p) || !p.selectors().isEmpty() || p.segments().size() != 1) return -1;
        int match = -1;
        for (int i = 0; i < columns.size(); i++) {
            var alias = columns.get(i).selection().alias();
            if (alias == null || !alias.text().equals(p.name())) continue;
            if (match >= 0) throw p.last().error("Ambiguous SELECT alias " + p.name());
            match = i;
        }
        return match;
    }

    // Compare bound members, independent of source offsets and optional root qualification.
    private Key key(Expression expression) {
        return keys.key(expression);
    }

    private boolean hasMember(Scope scope, String name) {
        if (catalog != null) return catalog.columns().stream().anyMatch(c -> c.name().equals(name));
        return model.member(scope.aliases().get(scope.implicit()).row(), name).isPresent();
    }

    private List<Selection> catalogStar(Token star) {
        return catalog.columns().stream().map(column -> {
            var name = new Token(IqlSyntax.Kind.WORD, column.name(), star.start(), star.end());
            return new Selection(new Path(List.of(name)), null, false, true);
        }).toList();
    }

    private Type catalogField(Path path) {
        if (!path.selectors().isEmpty() || path.segments().size() > 1 && (path.segments().size() != 2
                || syntax.alias() == null || !path.first().text().equals(syntax.alias().text()))) {
            throw path.first().error("Expected a catalog column or a qualified catalog column");
        }
        String name = path.last().text();
        var field = catalog.columns().stream().filter(c -> c.name().equals(name)).findFirst()
                .orElseThrow(() -> path.last().error("Unknown catalog column " + name));
        var type = Type.computed(field.kind());
        paths.put(path, new BoundPath(name, List.of(), type, -1, Map.of(), null, List.of()));
        return type;
    }

    private enum PathUse { VALUE, COLLECTION, ELEMENT_AGGREGATE, EXISTS }

    private Type path(Scope scope, Path path) {
        return path(scope, path, PathUse.VALUE);
    }

    private Type path(Scope scope, Path path, PathUse use) {
        if (catalog != null) {
            if (use != PathUse.VALUE) throw path.last().error("Catalog columns are scalar");
            return catalogField(path);
        }
        int expansionIndex = -1;
        BoundFilter filter = null;
        boolean current = path.first().is("THIS");
        // A source role can have the same name as its class (e.g. DMAV Grundstueck).
        // A qualified source cannot be an index on the single implicit root object.
        boolean qualifiedRoot = syntax.alias() == null && scope.implicit().equals(path.first().text())
                && path.selectors().get(0) instanceof Qualification;
        boolean explicit = current || !qualifiedRoot && scope.aliases().containsKey(path.first().text());
        if (explicit && path.selectors().containsKey(0)) throw path.first().error("Cannot select elements of an alias");
        var indices = new HashMap<Integer, PathIndex>();
        String root = explicit && !current ? path.first().text() : scope.implicit();
        Type type = scope.aliases().get(root);
        var steps = new ArrayList<IqlModel.Step>();
        var segments = new ArrayList<Integer>();
        for (int i = explicit ? 1 : 0; i < path.segments().size(); i++) {
            Token token = path.segments().get(i);
            if (token.text().equals("PARENT")) {
                if (type.container() == null || type.value() instanceof CollectionType) {
                    throw token.error("PARENT requires an embedded structure. Use an outer alias across a role or reference");
                }
                if (path.selectors().containsKey(i)) throw token.error("PARENT does not accept a selector");
                type = type.container();
                segments.add(i);
                steps.add(IqlModel.Parent.INSTANCE);
                continue;
            }
            var owner = type.row();
            if (owner == null) {
                if (i == 0) throw diagnostics.scalarElement(token, scope.aliases().keySet());
                var previous = path.segments().get(i - 1);
                if (type.role() != null && type.role().multiple() || type.value() instanceof CollectionType) {
                    throw diagnostics.collection(syntax, path, i - 1, type);
                }
                if (type.role() == null && type.value() == null) throw previous.error("This value has no members");
                owner = (type.role() == null ? model.target(type.value()) : model.target(type.role()))
                        .orElseThrow(() -> previous.error("No common model type is known for this path"));
            }
            var member = model.member(owner, token.text()).orElse(null);
            var selection = path.selectors().get(i);
            if (selection instanceof Qualification qualifier) {
                var name = qualifier.name();
                var candidates = model.relationships.qualified(owner, token.text(), name.name());
                if (qualifier.fallback() != null && (model.booleanFilter(member, name.name())
                        || candidates.isEmpty() && member != null && model.relationships.outgoing(owner, token.text()).isEmpty())) {
                    if (qualifier.selection() != null) throw name.last().error("Use only one position or filter per collection step");
                    selection = qualifier.fallback();
                } else {
                    if (candidates.size() != 1) {
                        throw diagnostics.source(name, candidates.stream().map(IqlModel.Role::association).toList(),
                                model.relationships.outgoing(owner, token.text()).stream().map(IqlModel.Role::association).toList(),
                                "association for source role " + token.text());
                    }
                    member = candidates.getFirst();
                    selection = qualifier.selection();
                }
            }
            if (member == null) {
                if (token.text().startsWith("\\")) {
                    var links = model.relationships.links(owner, token.text().substring(1));
                    throw diagnostics.association(owner, token, links);
                }
                var name = token.text();
                boolean ambiguous = model.roles(owner).stream().anyMatch(role -> shortName(role.target()).equals(name));
                if (ambiguous) throw token.error("Ambiguous member " + token.text() + " on " + owner.name().declared());
                throw diagnostics.member(owner, token, i == 0 ? scope.aliases().keySet() : List.of());
            }
            // Bind an explicitly selected participant route as one navigation. A
            // selector on the link itself instead keeps the association as the element.
            if (member instanceof IqlModel.Role link && link.link() && link.multiple()
                    && selection == null && i + 1 < path.segments().size()) {
                var next = path.segments().get(i + 1);
                var route = model.relationships.participant(owner, link, next.text());
                if (route != null) {
                    token = next;
                    member = route;
                    selection = path.selectors().get(++i);
                    if (selection instanceof Qualification q) {
                        if (q.fallback() == null || q.selection() != null) throw token.error("Expected an element filter");
                        selection = q.fallback();
                    }
                }
            }
            segments.add(i);
            steps.add(member);
            type = switch (member) {
                case IqlModel.Attribute a -> {
                    var field = Type.attribute(a.type());
                    if (!(a.type() instanceof StructureValueType || a.type() instanceof CollectionType)) yield field;
                    // Materialise the immediate owner type, retaining only containment edges.
                    var container = type.row() != null ? type : Type.object(owner).inside(type.container());
                    yield field.inside(container.ownerOf(model, a));
                }
                case IqlModel.Role role -> new Type(Kind.VALUE, null, null, role, null);
            };
            if (selection instanceof PositionSelector position) {
                if (type.value() instanceof CoordinateType coordinate) {
                    type = new Type(Kind.NUMBER, IqlModel.axis(coordinate, position.index(), token),
                            null, null, null, null, model.coordinateSystem((IqlModel.Attribute) member, coordinate));
                    indices.put(steps.size() - 1, position.index());
                    continue;
                }
                boolean ordered = type.role() == null ? type.value() instanceof CollectionType collection
                        && collection.collectionKind() == CollectionKind.LIST
                        : type.role().multiple() && type.role().ordered();
                if (!ordered) throw token.error("An index requires a LIST or ORDERED multi-valued role. Use EXPAND or a collection filter instead");
                indices.put(steps.size() - 1, position.index());
                type = element(type, token, false);
            } else if (selection instanceof ElementFilter selector) {
                if (use == PathUse.VALUE || use != PathUse.ELEMENT_AGGREGATE && i != path.segments().size() - 1) {
                    throw token.error("Use a filtered collection in EXISTS, EXPAND, IS EMPTY or an element aggregate");
                }
                var item = element(type, token, use == PathUse.EXISTS && !selector.implicit());
                predicate(scope.with(selector.alias(), item, true), selector.condition());
                filter = new BoundFilter(steps.size() - 1, item, selector, keys.filter(selector));
            }
            if (use == PathUse.ELEMENT_AGGREGATE && (type.value() instanceof CollectionType
                    || type.role() != null && type.role().multiple())) {
                if (expansionIndex >= 0) throw token.error("An element aggregate requires exactly one collection step");
                expansionIndex = steps.size() - 1;
                type = element(type, token, false);
            }
        }
        if (use == PathUse.ELEMENT_AGGREGATE && expansionIndex < 0) throw path.last().error("Expected a LIST, BAG or multi-valued role");
        paths.put(path, new BoundPath(root, steps, type, expansionIndex, Map.copyOf(indices), filter, segments));
        return type;
    }

    private Type numeric(Scope scope, Expression expression) {
        if (expression instanceof Literal l) {
            if (bindLiteral(l, null) != Kind.NUMBER) throw l.token().error("Arithmetic requires numbers");
            return literalType(l);
        }
        var type = checkScalar(scope, expression);
        if (type.kind() != Kind.NUMBER) throw anchor(expression).error("Arithmetic requires numbers");
        return type;
    }

    private Type enumPredicate(Scope scope, Call call, IqlBuiltin builtin) {
        EnumerationType domain = null;
        for (int i = 0; i < call.arguments().size(); i++) {
            var argument = call.arguments().get(i);
            if (argument instanceof Literal) continue;
            var type = checkScalar(scope, argument);
            if (!builtin.arguments.get(i).accepts(model, type)) {
                throw anchor(argument).error(i == 0 && builtin == IqlBuiltin.IN_RANGE
                        ? "Expected an enumeration value, not ALL OF" : "Expected an enumeration");
            }
            var enumeration = (EnumerationType) type.value();
            if (domain != null && !model.relatedEnumTrees(domain, enumeration)) {
                throw anchor(argument).error("Unrelated enumeration domains");
            }
            orderings.put(argument, enumeration);
            if (domain == null) domain = enumeration;
        }
        if (domain == null) throw call.name().error("An enumeration argument must provide the model domain");
        orderings.put(call, domain);
        for (var argument : call.arguments()) {
            if (!(argument instanceof Literal literal)) continue;
            bindLiteral(literal, Type.computed(Kind.ENUMERATION));
            String node = literal.value().toString();
            if (IqlModel.branchValues(domain, node).isEmpty() || builtin == IqlBuiltin.IN_RANGE
                    && argument == call.arguments().getFirst() && !IqlModel.validEnumerationValue(domain, node)) {
                throw diagnostics.enumeration(domain, literal, true, null);
            }
        }
        return Type.computed(Kind.BOOLEAN);
    }

    private static final Type CLASS_TYPE = new Type(Kind.TEXT,
            new ClassValueType(new TypeId("IQL.CLASS"),
                    new Origin.SyntheticOrigin(SyntheticReason.IMPLICIT_ELEMENT, java.util.Optional.empty()),
                    false, List.of()), null, null, null);

    private Type classFunction(Scope scope, Call call, IqlBuiltin builtin) {
        for (int i = 0; i < call.arguments().size(); i++) {
            var argument = call.arguments().get(i);
            if (builtin.arguments.get(i) == Argument.INSTANCE) {
                if (catalog != null || !(argument instanceof Path p) || !Argument.INSTANCE.accepts(model, path(scope, p))) {
                    throw anchor(argument).error("Expected a single object or structure");
                }
            } else if (argument instanceof Literal l) {
                bindLiteral(l, CLASS_TYPE);
            } else if (!Argument.CLASS.accepts(model, checkScalar(scope, argument))) {
                throw anchor(argument).error("Expected a class value such as >Class or INTERLIS.myClass(THIS)");
            }
        }
        return builtin == IqlBuiltin.MY_CLASS ? CLASS_TYPE : Type.computed(Kind.BOOLEAN);
    }

    private static boolean contextual(Expression expression) {
        return expression instanceof Call c && IqlBuiltin.qualified(c.name()) == IqlBuiltin.CONVERT_UNIT;
    }

    private Type convert(Scope scope, Call call, Type target) {
        var input = numeric(scope, call.arguments().getFirst());
        if (target == null) target = input;
        if (target.kind() != Kind.NUMBER) throw call.name().error("Expected a numeric comparison operand");
        conversions.put(call, IqlConversion.bind(model, input, target, call.unit() == null ? call.name() : call.unit().last()));
        return target.unit() == null ? target : IqlConversion.target(target.unit());
    }

    private Type comparisonOperand(Scope scope, Expression operand) {
        if (contextual(operand) || operand instanceof Literal l && l.kind() != IqlSyntax.LiteralKind.CLASS) return null;
        if (operand instanceof Path path) {
            var type = expression(scope, path);
            if (type.scalar() || Argument.OBJECT_ALIAS.accepts(model, type)) return type;
            if (type.role() != null && type.role().multiple() || type.value() instanceof CollectionType) {
                throw path.last().error("Compare a single element using EXISTS, EXPAND or a position");
            }
            throw path.last().error("Expected a scalar or an individual object");
        }
        return checkScalar(scope, operand);
    }

    private boolean bindObjectComparison(Comparison comparison, Type left, Type right) {
        boolean a = left != null && Argument.OBJECT_ALIAS.accepts(model, left);
        boolean b = right != null && Argument.OBJECT_ALIAS.accepts(model, right);
        if (!a && !b) return false;
        if (!a || !b) throw anchor(a ? comparison.right() : comparison.left()).error(
                "Compare two objects or use TID or OID to compare an identifier");
        if (!List.of("=", "!=", "<>").contains(comparison.operator().text())) {
            throw comparison.operator().error("Objects support only ==, <> and !=");
        }
        objectComparisons.add(comparison);
        return true;
    }

    private Type conversionTarget(Expression operand, Type bound) {
        if (contextual(operand)) throw anchor(operand).error("Specify a target unit with CONVERT_UNIT");
        if (!(operand instanceof Literal l)) return bound;
        if (l.kind() != IqlSyntax.LiteralKind.NUMBER) throw l.token().error("Expected a number");
        return l.unit() == null ? null : literalType(l);
    }

    private Type builtin(Scope scope, Call call, IqlBuiltin builtin) {
        if (builtin == IqlBuiltin.CONVERT_UNIT) {
            throw call.name().error("INTERLIS.convertUnit needs a comparison. Use CONVERT_UNIT(value, unit) here");
        }
        if (builtin == IqlBuiltin.MY_CLASS || builtin == IqlBuiltin.IS_OF_CLASS || builtin == IqlBuiltin.IS_SUB_CLASS) {
            return classFunction(scope, call, builtin);
        }
        if (builtin == IqlBuiltin.SUB_VALUE || builtin == IqlBuiltin.IN_RANGE) {
            return enumPredicate(scope, call, builtin);
        }
        var argument = call.arguments().getFirst();
        var type = argument instanceof Literal literal && literal.kind() != IqlSyntax.LiteralKind.CLASS
                ? Type.computed(bindLiteral(literal, null)) : checkScalar(scope, argument);
        if (!builtin.arguments.getFirst().accepts(model, type)) {
            throw anchor(argument).error(call.name().text() + " requires "
                    + (builtin.arguments.getFirst() == Argument.SINGLE_TEXT ? "TEXT" : "MTEXT or TEXT"));
        }
        if (builtin.result == Kind.TEXT) {
            var kind = builtin == IqlBuiltin.TRIM_M ? TextKind.MTEXT : TextKind.TEXT;
            return Type.attribute(new TextType(new TypeId("IQL." + kind),
                    new Origin.SyntheticOrigin(SyntheticReason.IMPLICIT_ELEMENT, java.util.Optional.empty()),
                    kind, java.util.OptionalInt.empty()));
        }
        return Type.computed(builtin.result);
    }

    private Type expression(Scope scope, Expression expression) {
        var prior = selected.get(expression);
        if (prior != null) return prior.type();
        if (expression instanceof Predicate || expression instanceof Literal l && l.kind() == IqlSyntax.LiteralKind.BOOLEAN) {
            predicate(scope, expression);
            return Type.computed(Kind.BOOLEAN);
        }
        if (expression instanceof Call c) {
            if (c.unit() != null) return convert(scope, c, IqlConversion.target(unit(c.unit())));
            var builtin = IqlBuiltin.qualified(c.name());
            if (builtin != null) return builtin(scope, c, builtin);
            if (c.enumeration()) {
                var argument = c.arguments().getFirst();
                var type = checkScalar(scope, argument);
                if (!(type.value() instanceof EnumerationType enumeration)) {
                    throw anchor(argument).error(c.name().text() + " requires an enumeration value");
                }
                orderings.put(c, enumeration);
                return Type.computed(c.name().is("ENUM_DEPTH") || c.name().is("ENUM_ORDER") ? Kind.NUMBER : Kind.TEXT);
            }
            if (!c.name().is("COALESCE") && !c.name().is("CASE")) {
                if (c.arguments().size() != 1) throw c.name().error("Expected one temporal argument");
                var type = checkScalar(scope, c.arguments().getFirst());
                if (!Argument.CALENDAR.accepts(model, type)) throw c.name().error("Expected a date or datetime");
                return Type.computed(c.name().is("DATE") ? Kind.DATE : Kind.NUMBER);
            }
            if (c.arguments().size() < 2) throw c.name().error("COALESCE requires at least two arguments");
            Type result = null;
            var results = new ArrayList<Expression>();
            for (int i = 0; i < c.arguments().size(); i++) {
                var arg = c.arguments().get(i);
                if (c.conditionAt(i)) {
                    predicate(scope, arg);
                    continue;
                }
                results.add(arg);
                if (arg instanceof Literal l && l.unit() == null && l.kind() != IqlSyntax.LiteralKind.CLASS) continue;
                var type = arg instanceof Literal l && l.kind() == IqlSyntax.LiteralKind.NUMBER ? literalType(l) : checkScalar(scope, arg);
                if (result == null) result = type;
                else {
                    if (result.kind() != type.kind()) throw anchor(arg).error("Incompatible " + c.name().text() + " types");
                    validateComparison(result, type, anchor(arg));
                }
            }
            if (result == null) {
                var first = (Literal) results.getFirst();
                if (first.kind() == IqlSyntax.LiteralKind.ENUMERATION) throw first.token().error("Expected a model enumeration");
                result = Type.computed(bindLiteral(first, null));
            }
            for (var arg : results) if (arg instanceof Literal l) bindLiteral(l, result);
            return result;
        }
        if (expression instanceof Literal l && l.kind() == IqlSyntax.LiteralKind.CLASS) {
            bindLiteral(l, CLASS_TYPE);
            return CLASS_TYPE;
        }
        if (expression instanceof Literal l) throw l.token().error("Expected an attribute or function");
        if (expression instanceof Arithmetic a) {
            var left = numeric(scope, a.left());
            if (a.right() == null) return left;
            var right = numeric(scope, a.right());
            if (a.operator().is("*")) {
                if (left.quantity() && right.quantity()) throw a.operator().error("Cannot multiply two quantities");
                return left.quantity() ? left : right;
            }
            if (a.operator().is("/")) {
                if (!right.quantity()) return left;
                if (!left.quantity()) throw a.operator().error("Cannot divide a unitless number by a quantity");
                validateComparison(left, right, a.operator());
                return Type.computed(Kind.NUMBER);
            }
            if (a.left() instanceof Literal l && l.unit() == null) return right;
            if (!(a.right() instanceof Literal l) || l.unit() != null) validateComparison(left, right, a.operator());
            return left;
        }
        if (expression instanceof Path p) return path(scope, p);
        if (expression instanceof AggregateCall call) {
            if (call.argument() == null) return Type.computed(Kind.NUMBER);
            if (call.operation() == Aggregate.COUNT_IF) {
                predicate(scope, call.argument());
                return Type.computed(Kind.NUMBER);
            }
            Type input = checkScalar(scope, call.argument());
            if (call.operation() == Aggregate.COUNT) return Type.computed(Kind.NUMBER);
            return aggregateType(call.operation(), input, anchor(call.argument()));
        }
        if (expression instanceof Measurement m) {
            var type = geometry(scope, m.path());
            if (m.name().is("AREA") && !Argument.SURFACE.accepts(model, type)) {
                throw m.path().last().error("AREA requires a surface or area geometry");
            }
            if (m.name().is("LENGTH") && !Argument.LINE.accepts(model, type)) {
                throw m.path().last().error("LENGTH requires a polyline geometry");
            }
            return new Type(Kind.NUMBER, null, null, null, m.name().is("AREA") ? Metric.SQUARE_METRES : Metric.METRES);
        }
        var fn = (Function) expression;
        if (catalog != null) throw fn.name().error("Object functions require an object source");
        var operation = fn.elementAggregate();
        if (operation != null) {
            return aggregateType(operation, path(scope, fn.path(), PathUse.ELEMENT_AGGREGATE), fn.path().last());
        }
        var type = path(scope, fn.path(), fn.count() ? PathUse.COLLECTION : PathUse.VALUE);
        if (fn.name().is("STATE")) {
            if (!Argument.ORIGINAL.accepts(model, type) && !fn.path().indexed()) throw fn.path().last().error("STATE requires an attribute, role or position");
            return Type.computed(Kind.TEXT);
        }
        if (fn.count()) {
            if (fn.name().is("INTERLIS.elementCount") && !Argument.STRUCTURES.accepts(model, type)) {
                throw fn.path().last().error("INTERLIS.elementCount requires a LIST or BAG of structures");
            }
            if (fn.name().is("INTERLIS.objectCount") && !Argument.ROLE_TARGETS.accepts(model, type)) {
                throw fn.path().last().error("INTERLIS.objectCount requires a navigable multi-valued role");
            }
            if (!Argument.COLLECTION.accepts(model, type)) {
                throw fn.path().last().error("ELEMENT_COUNT requires a LIST, BAG or navigable multi-valued role");
            }
            return Type.computed(Kind.NUMBER);
        }
        requireObject(type, fn.path());
        return Type.computed(Kind.TEXT);
    }

    private void requireObject(Type type, Path path) {
        if (Argument.OBJECT_ALIAS.accepts(model, type)) return;
        throw path.last().error("Expected an object alias, single role or reference");
    }

    private static Type aggregateType(Aggregate operation, Type input, Token token) {
        if (operation == Aggregate.COUNT) {
            if (!input.scalar()) throw token.error("Expected a scalar element value after DISTINCT");
            return Type.computed(Kind.NUMBER);
        }
        boolean extrema = operation == Aggregate.MIN || operation == Aggregate.MAX;
        if (input.kind() != Kind.NUMBER && !(extrema && temporal(input.kind()))) {
            throw token.error(extrema ? "Expected a number or date" : "Expected a numeric aggregate operand");
        }
        return input;
    }

    private Type element(Type field, Token token, boolean exists) {
        if (field.role() != null && (field.role().multiple() || exists && field.role().many())) {
            return Type.object(model.roleTarget(field.role())
                    .orElseThrow(() -> token.error("No common role target")));
        }
        if (!(field.value() instanceof CollectionType collection)) {
            throw token.error("Expected a LIST, BAG or multi-valued role");
        }
        var type = model.type(collection.elementType());
        return type instanceof StructureValueType
                ? Type.object(model.target(type).orElseThrow(() -> token.error("No common element type"))).inside(field.container())
                : Type.attribute(type);
    }

    private void correlate(Scope outer, SpatialExists exists) {
        var source = source(exists.source());
        declarations.put(exists.source(), source.symbol());
        if (source.kind() == SymbolKind.ASSOCIATION) throw exists.source().last().error("Expected a class or projection view");
        var inner = input(source, exists.alias(), exists.expansions()).scope();
        for (String name : inner.aliases().keySet()) {
            if (outer.aliases().containsKey(name)) throw exists.alias().error("Outer and inner aliases must differ");
        }
        var terms = new ArrayList<Expression>();
        conjuncts(exists.filter(), terms);
        Expression local = null;
        SpatialRelation relation = null;
        for (var term : terms) {
            if (term instanceof SpatialRelation r) {
                if (relation != null || r.operation().equals("DISJOINT")) {
                    throw r.path().last().error("Expected one correlated INTERSECTS or WITHIN");
                }
                relation = r;
            } else {
                predicate(inner, term);
                local = local == null ? term : new Junction(local, "AND", term);
            }
        }
        if (relation == null) throw exists.alias().error("Expected a correlated INTERSECTS or WITHIN joined by AND");
        boolean reverse = outer.aliases().containsKey(relation.other().first().text());
        var left = reverse ? relation.other() : relation.path();
        var right = reverse ? relation.path() : relation.other();
        if (!outer.aliases().containsKey(left.first().text()) || !right.first().is("THIS") && !inner.aliases().containsKey(right.first().text())) {
            throw left.first().error("Qualify one geometry with an outer alias and one with an inner alias");
        }
        geometry(outer, left);
        geometry(inner, right);
        correlations.put(exists, new Correlation(source, left, right, reverse, relation.operation(), local));
    }

    private static void conjuncts(Expression expr, List<Expression> terms) {
        if (expr instanceof Junction j && j.operator().equals("AND")) {
            conjuncts(j.left(), terms);
            conjuncts(j.right(), terms);
        } else terms.add(expr);
    }

    private void predicate(Scope scope, Expression filter) {
        if (catalog != null && (filter instanceof Test || filter instanceof Duplicate || filter instanceof ClassTest
                || filter instanceof SpatialExists)) throw anchor(filter).error("Expected an object source");
        switch (filter) {
            case Junction j -> { predicate(scope, j.left()); predicate(scope, j.right()); }
            case Not n -> predicate(scope, n.operand());
            case Truth n -> predicate(scope, n.operand());
            case Duplicate duplicate -> {
                for (var field : duplicate.fields()) {
                    checkScalar(scope, field);
                    if (!paths.get(field).root().equals(scope.implicit())) {
                        throw field.first().error("IS_DUPLICATE requires fields of the FROM source");
                    }
                }
            }
            case ClassTest test -> {
                var object = path(scope, test.object());
                requireObject(object, test.object());
                var owner = object.row() != null ? object.row() : (object.role() != null
                        ? model.target(object.role()) : model.target(object.value())).orElse(null);
                var candidates = model.matchingSources(test.type().name());
                var related = model.relatedSources(owner);
                var matches = candidates.stream().filter(related::contains).toList();
                if (matches.size() != 1) {
                    if (matches.isEmpty() && !candidates.isEmpty()) {
                        throw test.type().last().error("Unrelated class or association " + test.type().name());
                    }
                    throw diagnostics.source(test.type(), matches, related);
                }
                declarations.put(test.type(), matches.getFirst().symbol());
                classes.put(test, test.only() ? matches : model.descendants(matches.getFirst()));
            }
            case Defined d -> {
                if (d.value() instanceof Path p && catalog == null) {
                    if (path(scope, p).row() != null && !p.indexed() && !paths.get(p).endsAtParent()) {
                        throw p.last().error("Expected an attribute, role or position");
                    }
                } else if (d.value() instanceof Literal literal) {
                    if (literal.kind() == IqlSyntax.LiteralKind.ENUMERATION) throw literal.token().error("Expected a model enumeration");
                    bindLiteral(literal, null);
                } else checkScalar(scope, d.value());
            }
            case Test t -> {
                if (t.state() == State.EMPTY) {
                    element(path(scope, t.path(), PathUse.COLLECTION), t.path().last(), false);
                    break;
                }
                var field = path(scope, t.path());
                if (field.row() != null && !t.path().indexed()) {
                    throw t.path().last().error("Expected an attribute, role or position");
                }
                if ((t.state() == State.UNRESOLVED || t.state() == State.INCOMPATIBLE)
                        && !(field.value() instanceof ReferenceType) && (field.role() == null || field.role().link() || field.role().multiple())) {
                    throw t.path().last().error("Expected a single reference or role endpoint");
                }
            }
            case Comparison c -> {
                if (c.left() instanceof Literal x && c.right() instanceof Literal y && x.unit() != null && y.unit() != null) {
                    validateComparison(literalType(x), literalType(y), c.operator());
                }
                Type left = comparisonOperand(scope, c.left());
                Type right = comparisonOperand(scope, c.right());
                if (bindObjectComparison(c, left, right)) return;
                if (contextual(c.left())) left = convert(scope, (Call) c.left(), conversionTarget(c.right(), right));
                if (contextual(c.right())) right = convert(scope, (Call) c.right(), conversionTarget(c.left(), left));
                if (left != null && right != null) validateComparison(left, right, c.operator());
                var a = c.left() instanceof Literal l ? bindLiteral(l, right) : left.kind();
                var b = c.right() instanceof Literal l ? bindLiteral(l, left, c.operator()) : right.kind();
                if (a != b) throw c.operator().error("Values have incompatible comparison types");
                if (!List.of("=", "!=", "<>").contains(c.operator().text())) {
                    if (a == Kind.BOOLEAN || left == CLASS_TYPE || right == CLASS_TYPE) throw c.operator().error("This value type supports equality comparisons only");
                    if (a == Kind.ENUMERATION) {
                        if (left == null && right == null) throw c.operator().error("Expected a model enumeration");
                        orderings.put(c, model.ordering((EnumerationType) (left == null ? right : left).value(),
                                (EnumerationType) (right == null ? left : right).value(), c.operator()));
                    }
                }
            }
            case In in -> {
                var type = checkScalar(scope, in.value());
                in.options().forEach(option -> bindLiteral(option, type));
            }
            case Branch branch -> {
                var type = checkScalar(scope, branch.value());
                if (!(type.value() instanceof EnumerationType enumeration)) {
                    throw anchor(branch.value()).error("A branch filter requires an enumeration");
                }
                var node = branch.node();
                if (node.kind() != IqlSyntax.LiteralKind.ENUMERATION) throw node.token().error("Expected an enumeration node");
                var options = IqlModel.branchValues(enumeration, node.value().toString());
                if (options.isEmpty()) throw diagnostics.enumeration(enumeration, node, true, null);
                branches.put(node, options);
            }
            case Between between -> {
                var type = checkScalar(scope, between.value());
                if (type.value() instanceof EnumerationType enumeration) {
                    orderings.put(between, model.ordering(enumeration, enumeration, anchor(between.value())));
                } else if (type.kind() != Kind.NUMBER && !temporal(type.kind())) {
                    throw anchor(between.value()).error("BETWEEN requires a number or ISO date");
                }
                bindLiteral(between.lower(), type);
                bindLiteral(between.upper(), type);
            }
            case TextSearch search -> {
                if (!Argument.TEXT.accepts(model, checkScalar(scope, search.value()))) throw anchor(search.value()).error("Expected text");
            }
            case SpatialExists exists -> correlate(scope, exists);
            case All all -> {
                var item = element(path(scope, all.path(), PathUse.COLLECTION), all.path().last(), false);
                predicate(scope.with(all.test().alias(), item, true), all.test().condition());
            }
            case Exists exists -> {
                var item = element(path(scope, exists.path(), PathUse.EXISTS), exists.path().last(), true);
                var test = exists.test();
                if (test != null) predicate(scope.with(test.alias(), item, true), test.condition());
            }
            case Intersects spatial -> geometry(scope, spatial.path());
            case SpatialRelation relation -> {
                geometry(scope, relation.path());
                geometry(scope, relation.other());
            }
            case Measurement m -> throw m.name().error("Expected a comparison with the measurement");
            case WithinDistance distance -> {
                geometry(scope, distance.path());
                if (distance.unit() != null && !model.metricUnit(unit(distance.unit()), false)) {
                    throw distance.unit().last().error("WITHIN_DISTANCE requires metres");
                }
            }
            case Path p -> {
                if (path(scope, p).kind() != Kind.BOOLEAN) throw p.last().error("Expected a Boolean expression");
            }
            case Literal l -> {
                if (l.kind() != IqlSyntax.LiteralKind.BOOLEAN) throw l.token().error("Expected a Boolean expression");
            }
            case Arithmetic a -> throw a.operator().error("Expected a comparison with the arithmetic expression");
            case Call call -> {
                if (expression(scope, call).kind() != Kind.BOOLEAN) throw call.name().error("Expected a Boolean expression");
            }
            case Function fn -> throw fn.name().error("Expected a Boolean expression");
            case AggregateCall call -> throw call.name().error("Expected a comparison with the aggregate");
        }
    }

    private Type checkScalar(Scope scope, Expression expression) {
        if (expression instanceof Literal l && l.kind() != IqlSyntax.LiteralKind.BOOLEAN && l.kind() != IqlSyntax.LiteralKind.CLASS) throw anchor(expression).error("Expected a scalar attribute or function");
        var type = expression(scope, expression);
        if (!type.scalar()) throw anchor(expression).error("Expected a scalar attribute or function");
        return type;
    }

    private SymbolId unit(Path path) {
        var id = model.unit(path);
        declarations.put(path, new SymbolRef(model.plan().snapshotId(), id));
        return id;
    }

    private Type literalType(Literal literal) {
        return new Type(Kind.NUMBER, null, null, null, null, literal.unit() == null ? null : unit(literal.unit()), null);
    }

    private Kind bindLiteral(Literal literal, Type expected) {
        return bindLiteral(literal, expected, null);
    }

    private Kind bindLiteral(Literal literal, Type expected, Token operator) {
        var token = literal.token();
        if (expected != null && (expected.value() instanceof ClassValueType) != (literal.kind() == IqlSyntax.LiteralKind.CLASS)) {
            throw token.error("Class values require >Class or INTERLIS.myClass(object)");
        }
        Kind kind = switch (literal.kind()) {
            case CLASS -> Kind.TEXT;
            case TEXT -> expected != null && temporal(expected.kind()) ? expected.kind() : Kind.TEXT;
            case TIME -> Kind.TIME;
            case DATETIME -> Kind.DATETIME;
            case NUMBER -> Kind.NUMBER;
            case BOOLEAN -> token.text().startsWith("#") && expected != null && expected.kind() == Kind.ENUMERATION
                    ? Kind.ENUMERATION : Kind.BOOLEAN;
            case ENUMERATION -> Kind.ENUMERATION;
        };
        if (expected != null && kind != expected.kind()) throw token.error("Literal has an incompatible type");
        if (literal.unit() != null) {
            var quantity = literalType(literal);
            if (expected != null) validateComparison(expected, quantity, literal.unit().last());
        }
        if (literal.kind() == IqlSyntax.LiteralKind.CLASS) {
            var path = (Path) literal.value();
            var matches = model.classValues(path.name());
            if (matches.size() != 1) throw diagnostics.source(path, matches, model.classValues(null), "class or structure");
            declarations.put(path, matches.getFirst().symbol());
            literals.put(literal, new LiteralValue(kind, matches.getFirst().name().declared().toString()));
            return kind;
        }
        Object value = kind == Kind.ENUMERATION ? literal.value().toString() : literal.value();
        try {
            if (kind == Kind.NUMBER) value = IqlNumbers.plain((java.math.BigDecimal) value);
            if (kind == Kind.DATE) java.time.LocalDate.parse(value.toString());
            if (kind == Kind.TIME || kind == Kind.DATETIME) {
                var time = kind == Kind.TIME ? java.time.LocalTime.parse(value.toString())
                        : java.time.LocalDateTime.parse(value.toString()).toLocalTime();
                if (time.getNano() % 1_000_000 != 0) throw token.error("Temporal precision exceeds milliseconds");
            }
        } catch (java.time.format.DateTimeParseException ex) {
            if (kind != Kind.DATE) throw token.error("Expected a local ISO time or datetime without zone");
            throw token.error("Expected an ISO date such as \"2026-01-15\"");
        } catch (ArithmeticException ex) {
            throw new Iql.QueryException(Iql.Code.PRECISION, ex.getMessage(), token.start(), token.end());
        }
        if (expected != null && expected.value() instanceof EnumerationType enumeration
                && !IqlModel.validEnumerationValue(enumeration, value.toString())) {
            throw diagnostics.enumeration(enumeration, literal, false, operator);
        }
        literals.put(literal, new LiteralValue(kind, value));
        return kind;
    }

    private Type geometry(Scope scope, Path path) {
        var type = path(scope, path);
        if (!Argument.GEOMETRY.accepts(model, type)) throw path.last().error("Spatial search requires a geometry attribute");
        return type;
    }

    static IqlSyntax.Token anchor(IqlSyntax.Expression expression) {
        return switch (expression) {
            case IqlSyntax.Path path -> path.last();
            case Call c -> c.name();
            case IqlSyntax.Function function -> function.name();
            case Arithmetic a -> a.operator();
            case Measurement m -> m.name();
            case AggregateCall call -> call.argument() == null ? call.name() : anchor(call.argument());
            case IqlSyntax.Literal literal -> literal.token();
            case Defined d -> anchor(d.value());
            case Test t -> t.path().last();
            case ClassTest t -> t.object().last();
            case Duplicate d -> d.fields().getFirst().last();
            case All all -> all.path().last();
            case Exists e -> e.path().last();
            case SpatialExists e -> e.source().last();
            case TextSearch t -> anchor(t.value());
            case SpatialRelation r -> r.path().last();
            case Intersects i -> i.path().last();
            case WithinDistance w -> w.anchor();
            case Comparison c -> c.operator();
            case Not n -> anchor(n.operand());
            case Truth n -> anchor(n.operand());
            case Junction j -> anchor(j.left());
            case In i -> anchor(i.value());
            case Branch b -> anchor(b.value());
            case Between b -> anchor(b.value());
        };
    }

    private List<IqlSyntax.Selection> star(ObjectDescriptor owner, IqlSyntax.Token anchor, IqlSyntax.Token rootAlias) {
        var columns = owner.slots().stream().filter(slot -> !(slot instanceof AttributeSlot attr)
                || !attr.attribute().transientAttribute()).map(slot -> {
                    var field = new IqlSyntax.Token(IqlSyntax.Kind.WORD, shortName(slot), anchor.start(), anchor.end());
                    return new IqlSyntax.Selection(new IqlSyntax.Path(List.of(rootAlias, field)), null, false, true);
                }).toList();
        if (columns.isEmpty()) throw anchor.error("This source has no selectable fields");
        return columns;
    }

    private void validateComparison(Type leftBinding, Type rightBinding, Token operator) {
        if ((leftBinding.value() instanceof ClassValueType) != (rightBinding.value() instanceof ClassValueType)) {
            throw operator.error("Class values require >Class or INTERLIS.myClass(object)");
        }
        if (leftBinding.coordinateSystem() != null && rightBinding.coordinateSystem() != null
                && !leftBinding.coordinateSystem().equals(rightBinding.coordinateSystem())) {
            throw operator.error("Coordinate axes require matching reference systems");
        }
        if (leftBinding.literalUnit() != null || rightBinding.literalUnit() != null) {
            var quantity = leftBinding.literalUnit() != null ? leftBinding : rightBinding;
            var other = quantity == leftBinding ? rightBinding : leftBinding;
            if (quantity.unit().equals(other.unit()) || other.metric() != null
                    && model.metricUnit(quantity.unit(), other.metric() == Metric.SQUARE_METRES)) return;
            if (other.unit() != null && model.hasDeclaredUnitConversion(quantity.unit(), other.unit())) {
                throw operator.error("Comparing these quantities requires unit conversion");
            }
            throw operator.error("Expected matching units");
        }
        if (leftBinding.metric() != null || rightBinding.metric() != null) {
            if (leftBinding.metric() == rightBinding.metric()) return;
            var measurement = leftBinding.metric() != null ? leftBinding : rightBinding;
            var other = measurement == leftBinding ? rightBinding : leftBinding;
            if (other.value() instanceof NumericType numeric && numeric.range().unit().isPresent()
                    && numeric.range().referenceSystem().isEmpty() && numeric.range().direction() == NumericDirection.NONE
                    && !numeric.range().circular()
                    && model.metricUnit(numeric.range().unit().orElseThrow(), measurement.metric() == Metric.SQUARE_METRES)) {
                return;
            }
            throw diagnostics.quantities(operator, leftBinding, rightBinding,
                    "Spatial measurements require matching units (m or m²)");
        }
        TypeDescriptor left = leftBinding.value();
        TypeDescriptor right = rightBinding.value();
        if (left == null || right == null) {
            TypeDescriptor other = left == null ? right : left;
            if (other instanceof NumericType numeric && (numeric.range().unit().isPresent()
                    || numeric.range().referenceSystem().isPresent() || numeric.range().direction() != NumericDirection.NONE
                    || numeric.range().circular())) {
                throw diagnostics.quantities(operator, leftBinding, rightBinding,
                    "A LIST position or element count can only be compared with a unitless number");
            }
        }
        if (left instanceof NumericType a && right instanceof NumericType b) {
            var leftUnit = a.range().unit();
            var rightUnit = b.range().unit();
            if (!leftUnit.equals(rightUnit)) {
                if (leftUnit.isPresent() && rightUnit.isPresent()
                        && model.hasDeclaredUnitConversion(leftUnit.orElseThrow(), rightUnit.orElseThrow())) {
                    throw diagnostics.quantities(operator, leftBinding, rightBinding,
                            "Comparing these attributes requires unit conversion. IQL comparisons require the same unit");
                }
                throw diagnostics.quantities(operator, leftBinding, rightBinding,
                    "Comparing these attributes requires matching units");
            }
            if (!a.range().referenceSystem().equals(b.range().referenceSystem())) {
                throw diagnostics.quantities(operator, leftBinding, rightBinding,
                    "Comparing these attributes requires matching reference systems and axes");
            }
            if (a.range().direction() != b.range().direction() || a.range().circular() != b.range().circular()) {
                throw diagnostics.quantities(operator, leftBinding, rightBinding,
                    "Comparing these attributes requires matching numeric directions and circularity");
            }
        } else if (left instanceof EnumerationType a && right instanceof EnumerationType b
                && !model.relatedEnumerations(a, b)) {
            throw operator.error("Comparing these attributes requires related enumeration types");
        }
    }

    static boolean temporal(Kind kind) {
        return kind == Kind.DATE || kind == Kind.TIME || kind == Kind.DATETIME;
    }

    static Kind kindOf(TypeDescriptor type) {
        return switch (type) {
            case TextType ignored -> Kind.TEXT;
            case OidType ignored -> Kind.TEXT;
            case AlignmentType ignored -> Kind.TEXT;
            case FormattedType format -> switch (format.predefined().orElse(null)) {
                case DATE -> Kind.DATE;
                case TIMEOFDAY -> Kind.TIME;
                case DATETIME -> Kind.DATETIME;
                case null -> Kind.TEXT;
            };
            case BooleanType ignored -> Kind.BOOLEAN;
            case EnumerationType ignored -> Kind.ENUMERATION;
            case NumericType ignored -> Kind.NUMBER;
            case GeometryType ignored -> Kind.GEOMETRY;
            case CoordinateType ignored -> Kind.GEOMETRY;
            case null, default -> Kind.VALUE;
        };
    }

}
