package guru.interlis.explorer;

import guru.interlis.explorer.QueryCursor.Kind;
import guru.interlis.model.CoordinateType;
import guru.interlis.model.GeometryType;
import guru.interlis.model.ReferenceType;
import guru.interlis.model.SymbolKind;
import guru.interlis.model.TypeDescriptor;
import guru.interlis.transfer.ObjectDescriptor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static guru.interlis.explorer.IqlBinder.anchor;

/** Physical DuckDB rendering of an already bound query. All join caches belong to one lexical scope. */
final class IqlSql {
    record Program(Iql.Compiled compiled, String cursorSql, List<CursorColumn> columns, Source occurrence,
                   List<IqlSyntax.Token> decimalOperands) {
        Program {
            columns = List.copyOf(columns);
            decimalOperands = List.copyOf(decimalOperands);
        }
    }

    // JDBC indices start at one. Zero means that the value is known at compile time.
    record Source(int positionColumn, int pathColumn, String constantPath) {}
    record Geometry(int crsColumn, int errorColumn) {}
    record CursorColumn(Kind kind, TypeDescriptor modelType, int stateColumn, Source source, Geometry geometry) {}

    /** Keep the literal alongside its SQL representation until a slot or collection index varies by row. */
    record SqlText(String sql, String constant) {
        static SqlText literal(String text) { return new SqlText(quote(text), text); }
        static SqlText dynamic(String sql) { return new SqlText(sql, null); }

        SqlText child(SqlText slot) {
            return new SqlText(sql + " || '/' || " + slot.sql,
                    constant == null || slot.constant == null ? null : constant + "/" + slot.constant);
        }
    }

    sealed interface Binding permits Row, Value, Position, Computed {}

    record Row(ObjectDescriptor type, String fields, String typeName, String position,
                       SqlText valuePath, String associationId, String identity, String objectTable,
                       boolean inspectable, Row container) implements Binding {
        Row(ObjectDescriptor type, String fields, String typeName, String position, SqlText valuePath,
            String associationId, String identity, String objectTable, boolean inspectable) {
            this(type, fields, typeName, position, valuePath, associationId, identity, objectTable, inspectable, null);
        }
    }

    record Identity(String typeName, String objectTable, String associationPath) {}

    record Value(TypeDescriptor type, String raw, String position, SqlText path, IqlSyntax.Token token,
                         IqlModel.Role role, Row owner, String ordinate) implements Binding {
        Value(TypeDescriptor type, String raw, String position, SqlText path, IqlSyntax.Token token,
              IqlModel.Role role, Row owner) {
            this(type, raw, position, path, token, role, owner, null);
        }
    }

    record Position(String sql, String state) implements Binding {
        Position(String sql) { this(sql, "NULL"); }
    }
    record Computed(Kind kind, String sql) implements Binding {}
    record CollectionRows(String from, String restriction, Binding element, Position position) {}
    record RoleKey(String owner, IqlModel.Role role) {}
    record RoleRows(String from, String restriction, Row target, String endpoint) {}
    record ExpandedScope(Scope scope, String order, Occurrence occurrence) {}

    record Scalar(Kind kind, String sql) {}
    record Occurrence(String position, SqlText path) {}

    record Guard(Scope scope, String sql) {}
    static final String LV95 = "EPSG:2056";

    record SpatialCheck(Scope scope, Value value, IqlSyntax.Path path, Value other,
                        String metricFunction, List<Guard> guards, String candidates) {
        SpatialCheck(Scope scope, Value value, IqlSyntax.Path path, Value other, String metricFunction, List<Guard> guards) {
            this(scope, value, path, other, metricFunction, guards, null);
        }
    }

    static final class Scope {
        final Scope parent;
        final String from;
        final String restriction;
        boolean optional;
        final Map<String, Binding> bindings = new HashMap<>();
        final Map<Binding, String> indexedStates = new HashMap<>();
        final Map<Row, Value> predecessors = new HashMap<>();
        final Map<IqlPaths.IndexKey, Binding> indexed = new HashMap<>();
        final List<String> joins = new ArrayList<>();
        final List<String> pathJoins = new ArrayList<>();
        final Map<Occurrence, String> projectedScalars = new HashMap<>();
        final Map<Occurrence, String> projectedGeometries = new HashMap<>();
        final Map<String, Map<guru.interlis.model.TypeId, String>> enumerationOrders = new HashMap<>();
        final Map<IqlSyntax.Expression, Computed> calculations = new java.util.IdentityHashMap<>();
        final Map<IqlBinder.Key, Computed> measurements = new HashMap<>();
        final Map<List<IqlBinder.BoundPath>, String> duplicates = new HashMap<>();
        final Map<Object, String> groupConstants = new LinkedHashMap<>();
        final Map<IqlBinder.Key, Computed> groupedCalls = new HashMap<>();
        final Map<IqlBinder.Key, String> booleanKeys = new HashMap<>();
        final Map<IqlBinder.Key, String> allResults = new HashMap<>();
        boolean filtering;
        final Map<String, IqlSyntax.Token> decimalInputs = new HashMap<>();
        final Map<Occurrence, String> projectedStates = new HashMap<>();
        final Map<Occurrence, String> collectionCounts = new HashMap<>();
        final Map<IqlBinder.Key, Computed> elementAggregates = new HashMap<>();
        final Map<IqlBinder.Key, String> filteredCounts = new HashMap<>();
        final Map<RoleKey, String> roleCounts = new HashMap<>();
        final Map<RoleKey, String> linkSummaries = new HashMap<>();
        final Map<String, String> endpoints = new HashMap<>();
        final Map<String, Row> navigations = new HashMap<>();
        final Map<Occurrence, String> references = new HashMap<>();
        final Map<String, String> identityObjects = new HashMap<>();
        final Map<String, String> identityLinks = new HashMap<>();
        final Map<String, String> identityBaskets = new HashMap<>();

        Scope(Scope parent, String from, String restriction, String alias, Binding binding) {
            this.parent = parent;
            this.from = from;
            this.restriction = restriction;
            bindings.put(alias, binding);
        }

        Binding alias(String name) {
            var binding = bindings.get(name);
            return binding != null || parent == null ? binding : parent.alias(name);
        }

        String sourceSql() { return from + String.join("", joins); }

        String layer(boolean includeProjections) {
            String join = parent == null ? "" : optional ? " LEFT JOIN " : " CROSS JOIN ";
            return join + (includeProjections ? sourceSql() : from + String.join("", pathJoins));
        }

        void pathJoin(String join) {
            joins.add(join);
            pathJoins.add(join);
        }
        List<Scope> lineage() {
            var result = new ArrayList<Scope>();
            for (Scope scope = this; scope != null; scope = scope.parent) result.add(scope);
            return result.reversed();
        }
    }

    final IqlModel model;
    final IqlBinder.Bound bound;
    final List<Object> parameters = new ArrayList<>();
    final List<IqlSyntax.Token> decimalOperands = new ArrayList<>();
    final List<SpatialCheck> checks = new ArrayList<>();
    private int aliasNumber;

    final IqlPaths paths = new IqlPaths(this);
    final IqlScalars scalars = new IqlScalars(this);
    final IqlSpatial spatial = new IqlSpatial(this);
    final IqlResults results = new IqlResults(this);

    IqlSql(IqlModel model, IqlBinder.Bound bound) {
        this.model = model;
        this.bound = bound;
    }

    String from(ObjectDescriptor source, String table) {
        if (source.kind() == SymbolKind.ASSOCIATION) return "association " + table;
        var view = model.view(source);
        if (view == null || view.selections().isEmpty()) return "object " + table;
        String input = alias();
        var row = objectRow(view.base(), input);
        var scan = new Scope(null, "object " + input, input + ".type_name IN " + typeNames(model.descendants(view.base())), input, row);
        String filter = view.selections().stream().map(c -> selection(scan, row, c)).collect(Collectors.joining(" AND "));
        return "(SELECT " + input + ".* FROM " + scan.sourceSql() + " WHERE " + scan.restriction + " AND " + filter + ") " + table;
    }

    private String selection(Scope scope, Row row, IqlView.Condition condition) {
        return switch (condition) {
            case IqlView.Defined d -> defined(scope, paths.follow(scope, row, bound.alias(), d.path()));
            case IqlView.Negation n -> "(NOT " + selection(scope, row, n.operand()) + ")";
            case IqlView.Junction j -> "(" + selection(scope, row, j.left()) + " " + j.operator().name()
                    + " " + selection(scope, row, j.right()) + ")";
        };
    }

    String defined(Scope scope, Binding binding) {
        String state = state(scope, binding);
        String present = binding instanceof Value v && v.type() instanceof guru.interlis.model.TextType
                ? scalar(scope, v).sql() + " <> ''" : "TRUE";
        // DEFINED follows the entire path. A missing intermediate member is
        // undefined, while a broken link cannot tell us anything about its target.
        var missing = new ArrayList<String>();
        missing.add("(" + state + ") IN ('MISSING','UNDEFINED')");
        while (binding instanceof Value v && v.owner() != null) {
            var owner = v.owner();
            if (scope.indexedStates.containsKey(owner)) {
                missing.add("(" + state(scope, owner) + ") IN ('MISSING','UNDEFINED')");
            }
            binding = scope.predecessors.get(owner);
            if (binding != null) missing.add("(" + state(scope, binding) + ") IN ('MISSING','UNDEFINED')");
        }
        return "(CASE WHEN (" + state + ") IS NULL THEN " + present
                + " WHEN " + String.join(" OR ", missing) + " THEN FALSE END)";
    }

    Program compile(int previewLimit) {
        var query = bound.query();
        var source = bound.source();
        boolean association = source != null && source.kind() == SymbolKind.ASSOCIATION;
        String table = alias();
        var row = source == null ? null : association ? associationRow(source, table) : objectRow(source, table);
        var rootAlias = bound.alias();
        long limit = Math.min(query.limit(), previewLimit + 1L);
        String root = source == null ? bound.catalog().source(this) + " " + table : from(source, table);
        String types = source == null ? "TRUE" : table + ".type_name IN " + typeNames(query.only() ? List.of(model.base(source)) : model.descendants(model.base(source)));
        // Only one row per source in transfer order. Keep the final ORDER BY after the joins
        // and include the extra row used to detect truncation at the host limit.
        if (source != null && limit < Integer.MAX_VALUE && !association && query.filter() == null
                && query.expansions().isEmpty() && bound.order().isEmpty() && !bound.aggregate() && !query.distinct()) {
            root = "(SELECT * FROM " + root + " WHERE " + types + " ORDER BY " + row.position()
                    + " LIMIT " + limit + ") " + table;
            types = "TRUE";
        }
        var scope = new Scope(null, root, types, rootAlias.text(), row);
        if (source == null) {
            for (var column : bound.catalog().columns()) {
                String value = table + "." + identifier(column.name());
                scope.bindings.put(column.name(), new Computed(column.kind(), value));
            }
        }
        var occurrence = association || source == null ? null : new Occurrence(row.position(), row.valuePath());
        int firstExpansionCheck = checks.size();
        var expansionOrder = new ArrayList<String>();
        for (var expansion : query.expansions()) {
            var expanded = paths.expand(scope, expansion);
            scope = expanded.scope();
            var child = expanded.occurrence();
            if (expansion.optional() && occurrence != null && child != null) {
                // Keep the owner inspectable when no element was found.
                occurrence = new Occurrence("coalesce(" + child.position() + ", " + occurrence.position() + ")",
                        SqlText.dynamic("CASE WHEN " + child.position() + " IS NULL THEN " + occurrence.path().sql()
                                + " ELSE " + child.path().sql() + " END"));
            } else occurrence = child;
            expansionOrder.add(expanded.order());
        }
        boolean aggregate = bound.aggregate();
        int afterExpansionChecks = checks.size();
        boolean navigable = bound.navigable() && occurrence != null;
        // Lift grouped predicates once. DuckDB cannot group by correlated subqueries and
        // repeated JDBC placeholders are distinct expressions even for identical values.
        for (var key : bound.groups()) {
            // Conversions embed source offsets in precision errors. Render them once
            // so equivalent expressions are also the same physical grouping column.
            if (key instanceof IqlSyntax.Call call && (call.name().is("CASE") || call.unit() != null)) {
                var result = scalars.call(scope, call);
                String groupTable = alias();
                scope.joins.add(" CROSS JOIN LATERAL (SELECT " + result.sql() + " AS v) " + groupTable);
                scope.groupedCalls.put(bound.keys().key(call), new Computed(result.kind(), groupTable + ".v"));
            }
            if (key instanceof IqlSyntax.Predicate
                    || key instanceof IqlSyntax.Literal l && l.kind() == IqlSyntax.LiteralKind.BOOLEAN) {
                String expression = predicate(scope, key, true);
                var identity = bound.keys().key(key);
                if (scope.allResults.containsKey(identity)) continue;
                String tableName = alias();
                scope.joins.add(" CROSS JOIN LATERAL (SELECT " + expression + " AS flag) " + tableName);
                scope.booleanKeys.put(identity, tableName + ".flag");
            }
        }
        var output = results.render(scope, occurrence, navigable);
        int firstFilterCheck = checks.size();
        // WHERE needs its own spatial guards even if it uses a projected grouping key.
        scope.filtering = true;
        String filter = query.filter() == null ? null : predicate(scope, query.filter());
        scope.filtering = false;
        String where = filter == null ? "" : " AND (" + filter + ")";
        int lastFilterCheck = checks.size();
        var ordering = new ArrayList<String>();
        for (var order : bound.order()) {
            String sort;
            if (order.enumeration() != null) {
                var key = order.projection() >= 0 ? bound.columns().get(order.projection()).selection().expression()
                        : order.expression();
                var input = order.projection() >= 0 ? output.projected().get(order.projection())
                        : scalar(scope, resolve(scope, key), anchor(key)).sql();
                sort = "(" + scalars.enumerationOrder(scope, order.enumeration(), input, key).sql() + ")::INTEGER";
            } else if (order.projection() >= 0) {
                int index = order.projection();
                var selected = bound.columns().get(index);
                var operation = selected.selection().aggregate();
                boolean exact = selected.type().kind() == Kind.NUMBER && (operation == null
                        || operation == IqlSyntax.Aggregate.MIN || operation == IqlSyntax.Aggregate.MAX);
                sort = exact ? IqlNumbers.key(output.projected().get(index)) : Integer.toString(index + 1);
            } else {
                var expression = order.expression();
                sort = IqlScalars.ordered(scalar(scope, resolve(scope, expression), anchor(expression)));
            }
            ordering.add(sort + (order.descending() ? " DESC NULLS LAST" : " ASC NULLS LAST"));
        }
        if (!aggregate && !query.distinct()) {
            ordering.add(source == null ? table + "._row" : association ? row.associationId() : row.position());
            ordering.addAll(expansionOrder);
        }
        String having = bound.having() == null ? "" : " HAVING " + predicate(scope, bound.having());
        var groupExpressions = new ArrayList<String>();
        for (var key : bound.groups()) {
            var field = resolve(scope, key);
            var value = scalar(scope, field, anchor(key));
            groupExpressions.add(value.sql());
            // A joined ordinal is uniquely determined by this path, including the unmatched NULL case.
            groupExpressions.addAll(scope.enumerationOrders.getOrDefault(value.sql(), Map.of()).values());
            ordering.add(IqlScalars.ordered(value) + " ASC NULLS LAST");
            String state = state(scope, field);
            if (!state.equals("NULL")) {
                groupExpressions.add(state);
                ordering.add(state + " ASC NULLS LAST");
            }
        }
        // A calculation on a grouped column may add a bound constant. It has
        // one value for the entire query and never divides a group.
        if (!groupExpressions.isEmpty()) groupExpressions.addAll(scope.groupConstants.values());
        // Only rows surviving WHERE contribute to the projection, groups and ordering.
        // Checks inside WHERE already have their own boolean guards.
        if (filter != null) {
            var guard = new Guard(scope, filter);
            // Expansion predicates run before the resulting alias is visible to WHERE.
            for (int i = 0; i < checks.size(); i++) {
                if (i >= firstExpansionCheck && i < afterExpansionChecks) continue;
                if (i < firstFilterCheck || i >= lastFilterCheck) checks.get(i).guards().add(guard);
            }
        }
        var lineage = scope.lineage();
        String from = lineage.stream().map(layer -> layer.layer(true)).collect(Collectors.joining());
        String restriction = lineage.stream().map(layer -> layer.restriction).collect(Collectors.joining(" AND "));
        // Plain DISTINCT is bound as grouping by value and state. After aggregation, keep
        // the same identity for callers of Compiled.sql() that do not select hidden output.states().
        String distinct = "";
        if (query.distinct() && aggregate) {
            var keys = new ArrayList<>(output.projected());
            keys.addAll(output.states());
            distinct = "DISTINCT ON (" + String.join(", ", keys) + ") ";
        }
        String select = "SELECT " + distinct + String.join(", ", output.columns());
        String group = groupExpressions.isEmpty() ? "" : " GROUP BY " + String.join(", ", groupExpressions);
        String queryBody = " FROM " + from
                + " WHERE " + restriction + where + group + having
                + (ordering.isEmpty() ? "" : " ORDER BY " + String.join(", ", ordering))
                + " LIMIT " + limit;
        if (navigable) {
            output.previewMetadata().add(occurrence.position());
            output.previewMetadata().add(occurrence.path().sql());
        }
        String metadata = output.previewMetadata().isEmpty() ? "" : ", " + String.join(", ", output.previewMetadata());
        var args = new ArrayList<Object>();
        select = jdbc(select, args);
        queryBody = jdbc(queryBody, args);
        var compiled = new Iql.Compiled(select + queryBody, args, spatial.preflightChecks(),
                select + metadata + queryBody, output.geometryColumns(), navigable);
        return new Program(compiled, select + output.cursor().sql() + queryBody, output.cursorColumns(), output.rowSource(), decimalOperands);
    }

    Binding resolve(Scope scope, IqlSyntax.Path path) { return paths.resolve(scope, path); }

    Binding resolve(Scope scope, IqlSyntax.Expression expression) {
        return switch (expression) {
            case IqlSyntax.Path path -> paths.resolve(scope, path);
            case IqlSyntax.Call call -> scalars.call(scope, call);
            case IqlSyntax.Function function -> scalars.function(scope, function);
            case IqlSyntax.Measurement measurement -> spatial.measurement(scope, measurement);
            case IqlSyntax.Arithmetic a -> calculation(scope, a);
            case IqlSyntax.AggregateCall call -> scalars.aggregate(scope, call);
            case IqlSyntax.Predicate p -> new Computed(Kind.BOOLEAN, predicate(scope, p, true));
            case IqlSyntax.Literal l -> l.kind() == IqlSyntax.LiteralKind.CLASS
                    ? new Computed(Kind.TEXT, scalars.literal(l)) : new Computed(Kind.BOOLEAN, predicate(scope, l, true));
        };
    }

    private Computed calculation(Scope scope, IqlSyntax.Arithmetic expression) {
        var existing = scope.calculations.get(expression);
        if (existing != null) return existing;
        var decimal = scalars.arithmetic(scope, expression, IqlSyntax.containsAggregate(expression));
        var result = new Computed(Kind.NUMBER, IqlNumbers.canonical(decimal));
        if (!bound.aggregate() && !bound.query().distinct() && bound.columns().stream()
                .anyMatch(column -> column.value().expression() == expression && column.selection().alias() != null)) {
            var table = alias();
            scope.joins.add(" CROSS JOIN LATERAL (SELECT " + result.sql() + " AS result) " + table);
            result = new Computed(Kind.NUMBER, table + ".result");
            scope.calculations.put(expression, result);
        }
        return result;
    }

    static String structureName(Value value) {
        return "CASE WHEN " + tag(value.raw()) + " = 'structure' THEN " + text(value.raw(), "$[1]") + " END";
    }

    String geometryTable(Scope scope, Value field) {
        return projectionTable(scope, field, scope.projectedGeometries, "geometry");
    }

    String predicate(Scope scope, IqlSyntax.Expression expression) {
        return predicate(scope, expression, false);
    }

    String predicate(Scope scope, IqlSyntax.Expression expression, boolean distinguishUnknown) {
        if (!scope.filtering && !scope.booleanKeys.isEmpty() && (expression instanceof IqlSyntax.Predicate || expression instanceof IqlSyntax.Literal)
                && !IqlSyntax.containsAggregate(expression)) {
            var grouped = scope.booleanKeys.get(bound.keys().key(expression));
            if (grouped != null) return grouped;
        }
        return switch (expression) {
            case IqlSyntax.Junction junction -> junction(scope, junction, distinguishUnknown);
            case IqlSyntax.Truth t -> "(" + predicate(scope, t.operand(), true)
                    + (t.negated() ? " IS NOT " : " IS ") + (t.value().equals("UNKNOWN") ? "NULL" : t.value()) + ")";
            case IqlSyntax.Not not -> "(NOT " + predicate(scope, not.operand(), true) + ")";
            case IqlSyntax.Duplicate duplicate -> duplicate(scope, duplicate);
            case IqlSyntax.ClassTest test -> paths.identity(scope, test.object()).typeName()
                    + (test.negated() ? " NOT IN " : " IN ") + typeNames(bound.classes().get(test));
            case IqlSyntax.Defined d -> definedValue(scope, d.value());
            case IqlSyntax.Test test -> test(scope, test);
            case IqlSyntax.Comparison comparison -> scalars.compare(scope, comparison);
            case IqlSyntax.In in -> scalars.in(scope, in);
            case IqlSyntax.Branch branch -> scalars.membership(scope, branch.value(), branch.negated(),
                    bound.branches().get(branch.node()).stream().map(this::parameter).toList());
            case IqlSyntax.Between between -> scalars.between(scope, between);
            case IqlSyntax.TextSearch search -> scalars.textSearch(scope, search);
            case IqlSyntax.SpatialExists exists -> spatial.exists(scope, exists);
            case IqlSyntax.All all -> all(scope, all);
            case IqlSyntax.Exists exists -> exists(scope, exists);
            case IqlSyntax.Intersects intersects -> spatial.intersects(scope, intersects, distinguishUnknown);
            case IqlSyntax.SpatialRelation relation -> spatial.spatialRelation(scope, relation);
            case IqlSyntax.Arithmetic ignored -> throw new IllegalStateException("Unbound arithmetic expression");
            case IqlSyntax.Measurement ignored -> throw new IllegalStateException("Unbound measurement");
            case IqlSyntax.WithinDistance distance -> spatial.withinDistance(scope, distance, distinguishUnknown);
            case IqlSyntax.Call call -> scalars.call(scope, call).sql();
            case IqlSyntax.Function ignored -> throw new IllegalStateException("Unbound predicate");
            case IqlSyntax.AggregateCall ignored -> throw new IllegalStateException("Unbound aggregate");
            case IqlSyntax.Path path -> scalar(scope, resolve(scope, path), path.last()).sql();
            case IqlSyntax.Literal literal -> parameter(literal.value());
        };
    }

    // Compute multiplicity on the FROM source before any expansion, other filters
    // or limits. Join once by occurrence, keeping both sides of every duplicate.
    String duplicate(Scope scope, IqlSyntax.Duplicate duplicate) {
        var keys = duplicate.fields().stream().map(bound.paths()::get).toList();
        return scope.duplicates.computeIfAbsent(keys, ignored -> {
            boolean association = bound.source().kind() == SymbolKind.ASSOCIATION;
            String table = alias();
            Row row = association ? associationRow(bound.source(), table) : objectRow(bound.source(), table);
            String from = from(bound.source(), table);
            var base = model.base(bound.source());
            var types = bound.query().only() ? List.of(base) : model.descendants(base);
            String root = bound.alias().text();
            var scan = new Scope(null, from, row.typeName() + " IN " + typeNames(types), root, row);
            var fields = duplicate.fields().stream()
                    .map(path -> scalar(scan, resolve(scan, path), path.last()).sql()).toList();
            var complete = fields.stream().map(field -> field + " IS NOT NULL").collect(Collectors.joining(" AND "));
            String id = association ? row.associationId() : row.position();
            var owner = (Row) scope.alias(root);
            String result = alias();
            scope.joins.add(" LEFT JOIN (SELECT " + id + " AS occurrence, CASE WHEN " + complete
                    + " THEN count(*) OVER (PARTITION BY " + String.join(", ", fields) + ") > 1 END AS repeated"
                    + " FROM " + scan.sourceSql() + " WHERE " + scan.restriction + ") " + result
                    + " ON " + result + ".occurrence = " + (association ? owner.associationId() : owner.position()));
            return result + ".repeated";
        });
    }

    String junction(Scope scope, IqlSyntax.Junction junction, boolean distinguishUnknown) {
        var terms = new ArrayList<IqlSyntax.Expression>();
        flatten(junction, junction.operator(), terms);
        var rendered = new ArrayList<String>();
        var guards = new ArrayList<Guard>();
        int first = checks.size();
        for (var term : terms) {
            int before = checks.size();
            String sql = predicate(scope, term, distinguishUnknown);
            rendered.add(sql);
            if (before == checks.size()) {
                String condition = junction.operator().equals("OR") ? " IS NOT TRUE"
                        : distinguishUnknown ? " IS NOT FALSE" : " IS TRUE";
                guards.add(new Guard(scope, "(" + sql + ")" + condition));
            }
        }
        for (int i = first; i < checks.size(); i++) checks.get(i).guards().addAll(guards);
        return "(" + String.join(" " + junction.operator() + " ", rendered) + ")";
    }

    static void flatten(IqlSyntax.Expression expression, String operator, List<IqlSyntax.Expression> terms) {
        if (expression instanceof IqlSyntax.Junction j && j.operator().equals(operator)) {
            flatten(j.left(), operator, terms);
            flatten(j.right(), operator, terms);
        } else {
            terms.add(expression);
        }
    }

    String state(Scope scope, Binding binding) {
        String indexed = scope.indexedStates.get(binding);
        if (indexed != null) return indexed;
        if (binding instanceof Position pos) return pos.state();
        if (!(binding instanceof Value value)) return "NULL";
        String owner = value.owner() == null ? " WHEN " + value.position() + " IS NULL THEN 'UNKNOWN'" : " WHEN " + ownerKey(value.owner()) + " IS NULL THEN 'UNKNOWN'";
        if (value.role() != null) {
            if (value.role().link()) {
                if (value.role().multiple()) return "CASE" + owner + " WHEN NOT EXISTS ("
                        + paths.links(value, false) + ") THEN 'MISSING' END";
                String summary = paths.linkSummary(scope, value);
                return "CASE" + owner + " WHEN " + summary + ".n = 0 THEN 'MISSING' WHEN "
                        + summary + ".n > 1 THEN 'INVALID' END";
            }
            if (value.role().multiple()) {
                return "CASE" + owner + " WHEN NOT EXISTS (" + paths.roles(value) + ") THEN 'MISSING' END";
            }
            var allowed = typeNames(model.allowedTargets(value.role().target().role().targetRoots()));
            String end = paths.endpoint(scope, value);
            return "CASE" + owner + " WHEN " + end + ".n = 0 THEN 'MISSING'"
                    + " WHEN " + end + ".n > 1 OR " + end + ".invalid THEN 'INVALID'"
                    + " WHEN " + end + ".target_position IS NULL THEN 'UNRESOLVED'"
                    + " WHEN " + end + ".actual_type NOT IN " + allowed + " THEN 'INCOMPATIBLE' END";
        }
        String table;
        String checks = "";
        if (value.type() instanceof ReferenceType type) {
            table = paths.reference(scope, value);
            checks = " WHEN " + table + ".target_position IS NULL THEN 'UNRESOLVED'";
            if (!type.targetRoots().isEmpty()) {
                var allowed = typeNames(model.allowedTargets(type.targetRoots()));
                checks += " WHEN NOT EXISTS (SELECT 1 FROM object target WHERE target.position = "
                        + table + ".target_position AND target.type_name IN " + allowed + ") THEN 'INCOMPATIBLE'";
            }
        } else if (value.type() instanceof GeometryType || value.type() instanceof CoordinateType) {
            table = geometryTable(scope, value);
        } else if (value.ordinate() == null && kind(value.type()) != null) {
            table = scalarTable(scope, value);
            if (IqlBinder.temporal(kind(value.type()))) {
                checks = " WHEN " + table + ".text_value IS NOT NULL AND " + scalar(scope, value).sql() + " IS NULL THEN 'INVALID'";
            }
        } else {
            // Containers and opaque values have no typed projection.
            String raw = value.raw();
            return "CASE" + owner + " WHEN " + raw + " IS NULL THEN 'MISSING' WHEN " + tag(raw)
                    + " = 'undefined' THEN 'UNDEFINED' WHEN " + tag(raw)
                    + " IN ('invalid','invalidReference','invalidGeometry') THEN 'INVALID' END";
        }
        String exception = projectionTable(scope, value, scope.projectedStates, "value_state") + ".state";
        return "CASE" + owner + " WHEN " + exception + " IS NOT NULL THEN " + exception
                + " WHEN " + table + ".source_position IS NULL THEN 'MISSING'" + checks + " END";
    }

    static String ownerKey(Row row) {
        if (row.objectTable() != null) return row.position();
        return row.associationId() != null ? row.associationId() : row.typeName();
    }

    private String definedValue(Scope scope, IqlSyntax.Expression expression) {
        if (expression instanceof IqlSyntax.Path path && bound.catalog() == null) {
            return defined(scope, resolve(scope, path));
        }
        if (expression instanceof IqlSyntax.Literal literal) {
            return "".equals(bound.literals().get(literal).value()) ? "FALSE" : "TRUE";
        }
        // A calculation has no slot. Evaluate its result once, even for text.
        var result = scalar(scope, resolve(scope, expression), anchor(expression));
        String value = result.kind() == Kind.TEXT ? "nullif(" + result.sql() + ", '')" : result.sql();
        return "(" + value + " IS NOT NULL)";
    }

    String test(Scope scope, IqlSyntax.Test test) {
        var binding = resolve(scope, test.path());
        if (test.state() == IqlSyntax.State.EMPTY) {
            var field = value(binding, test.path().last());
            String known = knownCollection(scope, field);
            String exists = exists(scope, field, test.path());
            return "(CASE WHEN " + known + " THEN " + (test.negated() ? "" : "NOT ") + exists + " END)";
        }
        String state = state(scope, binding);
        String result = "COALESCE((" + state + ") = " + quote(test.state().name()) + ", FALSE)";
        if (test.negated()) result = "NOT (" + result + ")";
        if (scope.indexedStates.containsKey(binding)) {
            return "(CASE WHEN (" + state + ") IS DISTINCT FROM 'UNKNOWN' THEN " + result + " END)";
        }
        if (binding instanceof Value field) {
            String owner = field.owner() == null ? field.position() : ownerKey(field.owner());
            return "(CASE WHEN " + owner + " IS NOT NULL THEN " + result + " END)";
        }
        if (binding instanceof Position position && !"NULL".equals(position.state())) {
            return "(CASE WHEN (" + state + ") IS DISTINCT FROM 'UNKNOWN' THEN " + result + " END)";
        }
        return "(" + result + ")";
    }

    static Kind kind(TypeDescriptor type) {
        return switch (IqlBinder.kindOf(type)) {
            case VALUE, GEOMETRY, OBJECT -> null;
            default -> IqlBinder.kindOf(type);
        };
    }

    Scalar scalar(Scope scope, Binding binding, IqlSyntax.Token token) {
        if (binding instanceof Position position) return new Scalar(Kind.NUMBER, position.sql());
        if (binding instanceof Computed computed) return new Scalar(computed.kind(), computed.sql());
        return scalar(scope, value(binding, token));
    }

    String scalarTable(Scope scope, Value value) {
        return projectionTable(scope, value, scope.projectedScalars, "scalar");
    }

    String projectionTable(Scope scope, Value value, Map<Occurrence, String> tables, String name) {
        var occurrence = new Occurrence(value.position(), value.path());
        return tables.computeIfAbsent(occurrence, ignored -> {
            String table = alias();
            scope.joins.add(" LEFT JOIN " + name + " " + table + " ON " + projectionKey(table, value));
            return table;
        });
    }

    Scalar scalar(Scope scope, Value value) {
        if (value.ordinate() != null) return new Scalar(Kind.NUMBER, value.ordinate());
        Kind kind = kind(value.type());
        if (kind == null) throw value.token().error("Expected a scalar attribute");
        String table = scalarTable(scope, value);
        String sql = switch (kind) {
            case NUMBER -> table + ".number_plain";
            case BOOLEAN -> table + ".boolean_value";
            case DATE -> table + ".date_value";
            case TIME -> table + ".time_value";
            case DATETIME -> table + ".datetime_value";
            case ENUMERATION, TEXT -> table + ".text_value";
            default -> throw value.token().error("Expected a scalar attribute");
        };
        return new Scalar(kind, sql);
    }

    String knownCollection(Scope scope, Value field) {
        String owner = field.owner() == null ? field.position() : ownerKey(field.owner());
        String known = owner + " IS NOT NULL";
        if (field.role() == null) {
            known += " AND " + projectionTable(scope, field, scope.projectedStates, "value_state") + ".state IS NULL";
        }
        return known;
    }

    private String all(Scope parent, IqlSyntax.All all) {
        var key = bound.keys().key(all);
        String previous = parent.allResults.get(key);
        if (previous != null) return previous;
        int before = checks.size();
        var field = value(resolve(parent, all.path()), all.path().last());
        String known = knownCollection(parent, field);
        var elements = paths.elements(parent, field, all.path());
        String test = elementTest(elements, all.test(), true);
        // One result per occurrence. A counterexample wins over an unknown result.
        String flags = "SELECT " + test + " AS flag FROM " + elements.source();
        String counts = alias();
        parent.joins.add(" LEFT JOIN LATERAL (SELECT count(*) FILTER (WHERE flag IS FALSE) AS failures,"
                + " count(*) FILTER (WHERE flag IS NULL) AS unknowns FROM (" + flags + ")) " + counts + " ON TRUE");
        String result = "(CASE WHEN " + known + " THEN CASE WHEN " + counts + ".failures > 0 THEN FALSE WHEN "
                + counts + ".unknowns = 0 THEN TRUE END END)";
        // Spatial checks have their own branch guards at each use site.
        if (checks.size() == before) parent.allResults.put(key, result);
        return result;
    }

    private String elementTest(IqlPaths.Elements elements, IqlSyntax.ElementFilter testFilter, boolean distinguishUnknown) {
        var scope = elements.scope();
        // The bracket filter has finished. Its implicit THIS must not shadow an outer element.
        scope.bindings.remove("THIS");
        scope.bindings.put(testFilter.alias().text(), elements.item());
        int first = checks.size();
        String test = predicate(scope, testFilter.condition(), distinguishUnknown);
        if (elements.condition() != null) {
            var selected = new Guard(scope, elements.condition());
            for (int i = first; i < checks.size(); i++) checks.get(i).guards().add(selected);
        }
        return test;
    }

    String exists(Scope parent, IqlSyntax.Exists exists) {
        var value = value(resolve(parent, exists.path()), exists.path().last());
        if (exists.test() == null) return exists(parent, value, exists.path());
        var elements = paths.elements(parent, value, exists.path());
        var test = elementTest(elements, exists.test(), false);
        return "EXISTS (SELECT 1 FROM " + elements.source() + " AND (" + test + "))";
    }

    private String exists(Scope parent, Value value, IqlSyntax.Path path) {
        return "EXISTS (SELECT 1 FROM " + paths.elements(parent, value, path).source() + ")";
    }

    static Row objectRow(ObjectDescriptor type, String alias) {
        return new Row(type, alias + ".fields", alias + ".type_name", alias + ".position", SqlText.literal(""), null,
                "COALESCE(" + alias + ".tid, " + alias + ".oid, CAST(" + alias + ".position AS VARCHAR))",
                alias, type.kind() != SymbolKind.ASSOCIATION);
    }

    static Row associationRow(ObjectDescriptor type, String alias) {
        return new Row(type, alias + ".fields", alias + ".type_name", alias + ".source_position",
                SqlText.dynamic(alias + ".value_path"), alias + ".id", "CAST(" + alias + ".id AS VARCHAR)", null, false);
    }

    static Value value(Binding binding, IqlSyntax.Token token) {
        if (!(binding instanceof Value value)) throw token.error("Expected an attribute or role path");
        return value;
    }

    static String name(ObjectDescriptor type) { return type.name().declared().toString(); }
    static String typeNames(List<ObjectDescriptor> types) {
        if (types.isEmpty()) return "(NULL)";
        return types.stream().map(type -> quote(name(type))).collect(Collectors.joining(", ", "(", ")"));
    }

    static String kindSummary(String raw, String summary) {
        return "CASE WHEN " + tag(raw) + " <> 'undefined' THEN " + quote(summary) + " END";
    }

    static String tag(String raw) { return text(raw, "$[0]"); }

    static String projectionKey(String table, Value value) {
        return table + ".source_position = " + value.position() + " AND " + table + ".value_path = " + value.path().sql();
    }
    static String text(String raw, String path) { return "json_extract_string(" + raw + ", " + quote(path) + ")"; }
    static String extract(String raw, String path) { return "json_extract(" + raw + ", " + path + ")"; }
    static String quote(String value) { return "'" + value.replace("'", "''") + "'"; }
    static String identifier(String value) { return "\"" + value.replace("\"", "\"\"") + "\""; }

    // A filter written in SELECT or WHERE can become a lateral join in FROM. Resolve
    // parameter positions in final SQL order, separately for each spatial preflight.
    static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\x00(\\d+)\\x00");

    String parameter(Object value) {
        parameters.add(value);
        return "\0" + (parameters.size() - 1) + "\0";
    }

    String jdbc(String sql, List<Object> arguments) {
        var match = PLACEHOLDER.matcher(sql);
        var result = new StringBuilder();
        int offset = 0;
        while (match.find()) {
            arguments.add(parameters.get(Integer.parseInt(match.group(1))));
            result.append(sql, offset, match.start()).append('?');
            offset = match.end();
        }
        return result.append(sql, offset, sql.length()).toString();
    }

    String alias() { return "iq" + ++aliasNumber; }
}
