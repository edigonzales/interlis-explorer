package guru.interlis.explorer;

import guru.interlis.explorer.QueryCursor.Kind;
import guru.interlis.model.CoordinateType;
import guru.interlis.model.EnumerationType;
import guru.interlis.model.GeometryType;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;

import static guru.interlis.explorer.IqlBinder.anchor;
import static guru.interlis.explorer.IqlSql.*;

final class IqlScalars {
    private final IqlSql sql;

    IqlScalars(IqlSql sql) { this.sql = sql; }

    // Small domains avoid a join. Larger CASE expressions grow linearly in comparisons per row.
    private static final int INLINE_ORDINALS = 8;

    Computed enumerationOrder(Scope scope, EnumerationType type, String input, IqlSyntax.Expression expression) {
        var orders = scope.enumerationOrders.computeIfAbsent(input, ignored -> new java.util.LinkedHashMap<>());
        String existing = orders.get(type.id());
        if (existing != null) return new Computed(Kind.NUMBER, existing);
        var values = new java.util.ArrayList<String>();
        for (int i = 0; i < type.values().size(); i++) {
            if (IqlModel.selectable(type, i)) values.add(quote(type.values().get(i).path()));
        }
        if (values.isEmpty()) return new Computed(Kind.NUMBER, "NULL::VARCHAR");
        // A value derived from grouped keys may only exist after aggregation.
        // Its ordinal must be computed there too, outside the input relation.
        if (values.size() <= INLINE_ORDINALS || !sql.bound.groups().isEmpty() && !(expression instanceof IqlSyntax.Path)) {
            var result = new StringBuilder("CASE ").append(input);
            for (int i = 0; i < values.size(); i++) {
                result.append(" WHEN ").append(values.get(i)).append(" THEN ").append(i + 1);
            }
            return new Computed(Kind.NUMBER, result.append(" END::VARCHAR").toString());
        }
        String alias = sql.alias();
        var mapping = new java.util.StringJoiner(", ");
        for (int i = 0; i < values.size(); i++) mapping.add("(" + values.get(i) + ", " + (i + 1) + ")");
        scope.joins.add(" LEFT JOIN (VALUES " + mapping + ") " + alias + "(path, ord) ON " + alias + ".path = " + input);
        String ordinal = alias + ".ord::VARCHAR";
        orders.put(type.id(), ordinal);
        return new Computed(Kind.NUMBER, ordinal);
    }

    private static Computed enumeration(IqlSyntax.Call function, String input) {
        String parts = "string_split(" + input + ", '.')";
        if (function.name().is("ENUM_DEPTH")) {
            return new Computed(Kind.NUMBER, "array_length(" + parts + ")::VARCHAR");
        }
        String value = switch (function.name().text().toUpperCase(Locale.ROOT)) {
            case "ENUM_ROOT" -> "split_part(" + input + ", '.', 1)";
            case "ENUM_NAME" -> "split_part(" + input + ", '.', -1)";
            case "ENUM_PARENT" -> "CASE WHEN contains(" + input + ", '.') THEN array_to_string(list_slice("
                    + parts + ", 1, -2), '.') END";
            case "ENUM_LEVEL" -> function.level() == 1 ? "split_part(" + input + ", '.', 1)"
                    : "array_to_string(list_slice(" + parts + ", 1, " + function.level() + "), '.')";
            default -> throw new IllegalStateException("Unknown enumeration function");
        };
        return new Computed(Kind.TEXT, value);
    }

    Binding function(Scope scope, IqlSyntax.Function function) {
        var operation = function.elementAggregate();
        if (operation != null) {
            return scope.elementAggregates.computeIfAbsent(sql.bound.keys().key(function),
                    ignored -> elementAggregate(scope, function.path(), operation));
        }
        if (function.name().is("STATE")) {
            var field = sql.resolve(scope, function.path());
            String status = sql.state(scope, field);
            // Cursor.state gives an explicit transfer error precedence over a failed WKB projection.
            if (field instanceof Value v && (v.type() instanceof GeometryType || v.type() instanceof CoordinateType)) {
                status += ", CASE WHEN " + sql.geometryTable(scope, v) + ".projection_error IS NOT NULL THEN 'PROJECTION_ERROR' END";
            }
            return new Computed(Kind.TEXT, "coalesce(" + status + ", 'VALUE')");
        }
        if (function.count()) {
            var path = function.path();
            var field = value(sql.resolve(scope, path), path.last());
            if (sql.bound.paths().get(path).filter() != null) {
                String count = scope.filteredCounts.computeIfAbsent(sql.bound.keys().key(function), ignored -> {
                    var source = sql.paths.elements(scope, field, path).source();
                    String table = sql.alias();
                    scope.joins.add(" LEFT JOIN LATERAL (SELECT count(*) AS n FROM " + source + ") " + table + " ON TRUE");
                    return table + ".n";
                });
                return countValue(scope, field, count, function);
            }
            if (field.role() != null) return countValue(scope, field, sql.paths.roleCount(scope, field), function);
            String counts = sql.projectionTable(scope, field, scope.collectionCounts,
                    "(SELECT source_position, collection_path AS value_path, count(*) AS n"
                            + " FROM collection_element GROUP BY source_position, collection_path)");
            return countValue(scope, field, "coalesce(" + counts + ".n, 0)", function);
        }
        var row = sql.paths.identity(scope, function.path());
        if (function.name().is("CLASSNAME")) return new Computed(Kind.TEXT, row.typeName());
        String object = row.objectTable();
        if (function.name().is("BID")) {
            var objectTable = object;
            String basket = scope.identityBaskets.computeIfAbsent(objectTable, source -> {
                String table = sql.alias();
                scope.joins.add(" LEFT JOIN basket " + table + " ON " + table + ".position = " + source + ".basket_position");
                return table;
            });
            return new Computed(Kind.TEXT, basket + ".bid");
        }
        String id = object + (function.name().is("TID") ? ".tid" : ".oid");
        if (row.associationPath() != null) {
            id = "(CASE WHEN " + row.associationPath() + " = '' AND " + object + ".type_name = " + row.typeName()
                    + " THEN " + id + " END)";
        }
        return new Computed(Kind.TEXT, id);
    }

    private Computed countValue(Scope scope, Value field, String count, IqlSyntax.Function function) {
        String known = sql.knownCollection(scope, field);
        if (function.name().is("INTERLIS.objectCount") && !field.role().link()) {
            // Check the unfiltered population. A filter cannot make a missing target known.
            String end = sql.paths.endpoint(scope, field);
            known += " AND NOT coalesce(" + end + ".invalid, false) AND " + end + ".n = " + sql.paths.roleCount(scope, field);
        }
        return new Computed(Kind.NUMBER, "CASE WHEN " + known + " THEN " + count + " END");
    }

    Computed aggregate(Scope scope, IqlSyntax.AggregateCall call) {
        if (call.argument() == null) return new Computed(Kind.NUMBER, "count(*)");
        if (call.operation() == IqlSyntax.Aggregate.COUNT_IF) {
            String condition = sql.predicate(scope, call.argument());
            return new Computed(Kind.NUMBER, "count(*) FILTER (WHERE " + condition + ")");
        }
        var token = anchor(call.argument());
        var scalar = sql.scalar(scope, sql.resolve(scope, call.argument()), token);
        if (call.operation() == IqlSyntax.Aggregate.COUNT) {
            var input = scalar.sql();
            return new Computed(Kind.NUMBER, "count(" + (call.distinct() ? "DISTINCT " : "") + input + ")");
        }
        return aggregate(call.operation(), scalar, token);
    }

    // Aggregate in a separate scope so that repeated links contribute once per
    // occurrence without multiplying the outer rows or sibling aggregates.
    Computed elementAggregate(Scope parent, IqlSyntax.Path path, IqlSyntax.Aggregate op) {
        var resolved = sql.bound.paths().get(path);
        Scope scope = parent;
        IqlPaths.Elements elements = null;
        String known = null;
        Binding binding = scope.alias(resolved.root());
        for (int i = 0; i < resolved.steps().size(); i++) {
            var token = path.segments().get(resolved.segments().get(i));
            binding = sql.paths.step(scope, binding, path, resolved, i);
            if (i == resolved.expansionIndex()) {
                var field = value(binding, token);
                if (op == IqlSyntax.Aggregate.COUNT) known = sql.knownCollection(parent, field);
                elements = sql.paths.elements(parent, field, path);
                scope = elements.scope();
                binding = elements.item();
            }
        }
        var result = aggregate(op, sql.scalar(scope, binding, path.last()), path.last());
        String table = sql.alias();
        parent.joins.add(" LEFT JOIN LATERAL (SELECT " + result.sql() + " AS result FROM "
                + elements.source() + ") " + table + " ON TRUE");
        String value = table + ".result";
        if (op == IqlSyntax.Aggregate.SUM || op == IqlSyntax.Aggregate.AVG) value = IqlNumbers.canonical(value);
        if (known != null) value = "CASE WHEN " + known + " THEN " + value + " END";
        return new Computed(result.kind(), value);
    }

    Computed aggregate(IqlSyntax.Aggregate operation, Scalar scalar, IqlSyntax.Token token) {
        var input = scalar.sql();
        if (operation == IqlSyntax.Aggregate.COUNT) return new Computed(Kind.NUMBER, "count(DISTINCT " + input + ")");
        if (operation == IqlSyntax.Aggregate.MIN || operation == IqlSyntax.Aggregate.MAX) {
            String name = operation.name().toLowerCase(Locale.ROOT);
            if (IqlBinder.temporal(scalar.kind())) return new Computed(scalar.kind(), name + "(" + input + ")");
            return new Computed(Kind.NUMBER, "arg_" + name + "(" + input + ", " + ordered(scalar) + ")");
        }
        String decimal = decimal(input, token);
        String sum = "sum(" + decimal + ")";
        return new Computed(Kind.NUMBER, operation == IqlSyntax.Aggregate.SUM ? sum
                : "iql_mean(" + sum + ", count(" + input + "))");
    }

    String arithmetic(Scope scope, IqlSyntax.Expression expression, boolean aggregate) {
        if (expression instanceof IqlSyntax.Arithmetic a) {
            var prior = scope.calculations.get(expression);
            if (prior != null) return "CAST(" + prior.sql() + " AS DECIMAL(38,18))";
            var left = arithmetic(scope, a.left(), aggregate);
            if (a.operator().is("ABS")) return "abs(" + left + ")";
            if (a.operator().is("ROUND")) {
                return "CAST(round(" + left + ", " + a.scale() + ") AS DECIMAL(38,18))";
            }
            if (a.operator().is("*") || a.operator().is("/")) {
                sql.decimalOperands.add(a.operator());
                return IqlNumbers.calculate(left, arithmetic(scope, a.right(), aggregate), a.operator());
            }
            return "(" + left + " " + a.operator().text() + " " + arithmetic(scope, a.right(), aggregate) + ")";
        }
        var token = anchor(expression);
        String input;
        if (expression instanceof IqlSyntax.Literal literal) {
            var value = sql.bound.literals().get(literal).value();
            // Repeated group expressions must refer to the very same parameter.
            if (!aggregate && !sql.bound.groups().isEmpty()) {
                input = scope.groupConstants.computeIfAbsent(value, number -> {
                    String table = sql.alias();
                    scope.joins.add(" CROSS JOIN (SELECT " + sql.parameter(number) + "::VARCHAR AS n) " + table);
                    return table + ".n";
                });
            } else input = sql.parameter(value);
        } else {
            input = sql.scalar(scope, sql.resolve(scope, expression), token).sql();
        }
        return decimal(input, scope.decimalInputs.computeIfAbsent(input, ignored -> token));
    }

    // Reject unrepresentable operands before DuckDB can round them.
    String decimal(String input, IqlSyntax.Token token) {
        sql.decimalOperands.add(token);
        return "CASE WHEN length(split_part((" + input + ")::VARCHAR, '.', 2)) > 18 OR ("
                + input + " IS NOT NULL AND TRY_CAST(" + input + " AS DECIMAL(38,18)) IS NULL) THEN "
                + "error('IQL decimal precision exceeded at " + token.start() + "') ELSE CAST(" + input + " AS DECIMAL(38,18)) END";
    }

    private Computed enumPredicate(Scope scope, IqlSyntax.Call call, IqlBuiltin builtin) {
        var domain = sql.bound.orderings().get(call);
        var values = new java.util.ArrayList<String>();
        var valid = new java.util.StringJoiner(" AND ");
        for (var argument : call.arguments()) {
            if (argument instanceof IqlSyntax.Literal literal) {
                values.add(quote(literal.value().toString()));
            } else {
                var input = sql.scalar(scope, sql.resolve(scope, argument), anchor(argument)).sql();
                var type = sql.bound.orderings().get(argument);
                var allowed = new java.util.StringJoiner(", ");
                for (int i = 0; i < type.values().size(); i++) {
                    if (IqlModel.selectable(type, i)) allowed.add(quote(type.values().get(i).path()));
                }
                valid.add(allowed.length() == 0 ? "FALSE" : input + " IN (" + allowed + ")");
                values.add(input);
            }
        }
        String predicate;
        if (builtin == IqlBuiltin.SUB_VALUE) {
            predicate = "starts_with(" + values.getFirst() + ", " + values.get(1) + " || '.')";
        } else if (!domain.ordered()) {
            predicate = "FALSE";
        } else {
            predicate = ordinal(domain, values.getFirst(), false) + " BETWEEN "
                    + ordinal(domain, values.get(1), false) + " AND " + ordinal(domain, values.get(2), true);
        }
        return new Computed(Kind.BOOLEAN, "(CASE WHEN " + valid + " THEN " + predicate + " END)");
    }

    private static String ordinal(EnumerationType domain, String input, boolean upper) {
        var nodes = domain.values();
        var result = new StringBuilder("CASE ").append(input);
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.get(i);
            int end = i;
            while (upper && end + 1 < nodes.size() && nodes.get(end + 1).path().startsWith(node.path() + ".")) end++;
            result.append(" WHEN ").append(quote(node.path())).append(" THEN ").append(nodes.get(end).order());
        }
        return result.append(" END").toString();
    }

    private Computed classFunction(Scope scope, IqlSyntax.Call call, IqlBuiltin builtin) {
        var first = call.arguments().getFirst();
        String actual;
        if (builtin == IqlBuiltin.IS_SUB_CLASS) {
            actual = operand(scope, first);
        } else {
            var path = (IqlSyntax.Path) first;
            actual = switch (sql.resolve(scope, path)) {
                case Row row -> row.typeName();
                case Value v when v.type() instanceof guru.interlis.model.StructureValueType -> structureName(v);
                default -> sql.paths.identity(scope, path).typeName();
            };
        }
        if (builtin == IqlBuiltin.MY_CLASS) return new Computed(Kind.TEXT, actual);
        var last = call.arguments().getLast();
        if (last instanceof IqlSyntax.Literal literal) {
            var base = sql.model.classValues(sql.bound.literals().get(literal).value().toString()).getFirst();
            return new Computed(Kind.BOOLEAN, "(" + actual + " IN " + typeNames(sql.model.descendants(base)) + ")");
        }
        var test = new StringBuilder("CASE ").append(operand(scope, last));
        for (var base : sql.model.classValues(null)) {
            test.append(" WHEN ").append(quote(name(base))).append(" THEN ").append(actual)
                    .append(" IN ").append(typeNames(sql.model.descendants(base)));
        }
        return new Computed(Kind.BOOLEAN, test.append(" END").toString());
    }

    private String scaled(String input, java.math.BigDecimal factor, String operation, IqlSyntax.Token at) {
        if (factor.compareTo(java.math.BigDecimal.ONE) == 0) return input;
        var token = new IqlSyntax.Token(IqlSyntax.Kind.SYMBOL, operation, at.start(), at.end());
        sql.decimalOperands.add(token);
        return IqlNumbers.calculate(input, "CAST('" + factor.toPlainString() + "' AS DECIMAL(38,18))", token);
    }

    Computed call(Scope scope, IqlSyntax.Call call) {
        if (!scope.filtering && !scope.groupedCalls.isEmpty() && !IqlSyntax.containsAggregate(call)) {
            var key = scope.groupedCalls.get(sql.bound.keys().key(call));
            if (key != null) return key;
        }
        var conversion = sql.bound.conversions().get(call);
        if (conversion != null) {
            var input = arithmetic(scope, call.arguments().getFirst(), IqlSyntax.containsAggregate(call));
            var product = scaled(input, conversion.multiplier(), "*", call.name());
            return new Computed(Kind.NUMBER, IqlNumbers.canonical(scaled(product, conversion.divisor(), "/", call.name())));
        }
        var builtin = IqlBuiltin.qualified(call.name());
        if (builtin == IqlBuiltin.MY_CLASS || builtin == IqlBuiltin.IS_OF_CLASS || builtin == IqlBuiltin.IS_SUB_CLASS) {
            return classFunction(scope, call, builtin);
        }
        if (builtin == IqlBuiltin.SUB_VALUE || builtin == IqlBuiltin.IN_RANGE) {
            return enumPredicate(scope, call, builtin);
        }
        if (builtin != null) {
            var argument = call.arguments().getFirst();
            String input = argument instanceof IqlSyntax.Literal literal ? constant(sql.bound.literals().get(literal))
                    : sql.scalar(scope, sql.resolve(scope, argument), anchor(argument)).sql();
            return new Computed(builtin.result, builtin.result == Kind.NUMBER ? IqlText.length(input) : IqlText.trim(input));
        }
        if (call.enumeration()) {
            var argument = call.arguments().getFirst();
            var input = sql.scalar(scope, sql.resolve(scope, argument), anchor(argument));
            if (call.name().is("ENUM_ORDER")) return enumerationOrder(scope, sql.bound.orderings().get(call), input.sql(), argument);
            return enumeration(call, input.sql());
        }
        var values = new java.util.ArrayList<String>();
        Kind kind = null;
        var guards = new java.util.ArrayList<Guard>();
        for (int i = 0; i < call.arguments().size(); i++) {
            var argument = call.arguments().get(i);
            int first = sql.checks.size();
            if (call.conditionAt(i)) {
                String condition = sql.predicate(scope, argument, true);
                values.add(condition);
            } else if (argument instanceof IqlSyntax.Literal l) {
                var literal = sql.bound.literals().get(l);
                kind = literal.kind();
                if (sql.bound.groups().isEmpty() || IqlSyntax.containsAggregate(call)) {
                    values.add(constant(literal));
                } else {
                    values.add(scope.groupConstants.computeIfAbsent(literal, ignored -> {
                        String table = sql.alias();
                        scope.joins.add(" CROSS JOIN (SELECT " + constant(literal) + " AS v) " + table);
                        return table + ".v";
                    }));
                }
            } else {
                var scalar = sql.scalar(scope, sql.resolve(scope, argument), anchor(argument));
                kind = scalar.kind();
                String input = scalar.sql();
                if (kind == Kind.NUMBER) {
                    input = argument instanceof IqlSyntax.AggregateCall a
                            && (a.operation() == IqlSyntax.Aggregate.AVG || a.operation() == IqlSyntax.Aggregate.SUM)
                            ? IqlNumbers.canonical(input) : "(" + input + ")::VARCHAR";
                }
                values.add(input);
            }
            if (call.name().is("CASE")) {
                for (int j = first; j < sql.checks.size(); j++) sql.checks.get(j).guards().addAll(guards);
                if (call.conditionAt(i)) {
                    guards.add(new Guard(scope, "(" + values.getLast() + ") IS TRUE"));
                } else if (i % 2 == 1) {
                    guards.removeLast();
                    guards.add(new Guard(scope, "(" + values.get(i - 1) + ") IS NOT TRUE"));
                }
            }
        }
        if (call.name().is("CASE")) {
            var result = new StringBuilder("CASE");
            for (int i = 0; i < values.size(); i++) {
                result.append(call.conditionAt(i) ? " WHEN " : i % 2 == 1 ? " THEN " : " ELSE ").append(values.get(i));
            }
            return new Computed(kind, result.append(" END").toString());
        }
        if (call.name().is("DATE")) return new Computed(Kind.DATE, "CAST(" + values.getFirst() + " AS DATE)");
        if (!call.name().is("COALESCE")) {
            return new Computed(Kind.NUMBER, call.name().text().toUpperCase(Locale.ROOT) + "(" + values.getFirst() + ")::VARCHAR");
        }
        return new Computed(kind, "COALESCE(" + String.join(", ", values) + ")");
    }

    private String ordinal(Scope scope, EnumerationType type, IqlSyntax.Expression value) {
        return "(" + enumerationOrder(scope, type, operand(scope, value), value).sql() + ")::INTEGER";
    }

    String compare(Scope scope, IqlSyntax.Comparison comparison) {
        if (sql.bound.objectComparisons().contains(comparison)) {
            var left = sql.paths.comparisonKey(scope, (IqlSyntax.Path) comparison.left());
            var right = sql.paths.comparisonKey(scope, (IqlSyntax.Path) comparison.right());
            return left.compare(comparison.operator().text(), right);
        }
        var type = sql.bound.orderings().get(comparison);
        if (type != null) return "(" + ordinal(scope, type, comparison.left()) + " " + comparison.operator().text()
                + " " + ordinal(scope, type, comparison.right()) + ")";
        return "(" + operand(scope, comparison.left()) + " " + comparison.operator().text() + " "
                + operand(scope, comparison.right()) + ")";
    }

    String operand(Scope scope, IqlSyntax.Expression expression) {
        if (expression instanceof IqlSyntax.Literal literal) return literal(literal);
        var scalar = sql.scalar(scope, sql.resolve(scope, expression), anchor(expression));
        if (expression instanceof IqlSyntax.AggregateCall call &&
                (call.operation() == IqlSyntax.Aggregate.SUM || call.operation() == IqlSyntax.Aggregate.AVG)) {
            // The fixed-scale result must use the same canonical key as a decimal literal.
            return IqlNumbers.key(IqlNumbers.canonical(scalar.sql()));
        }
        return ordered(scalar);
    }

    String in(Scope scope, IqlSyntax.In in) {
        return membership(scope, in.value(), in.negated(), in.options().stream().map(this::literal).toList());
    }

    String membership(Scope scope, IqlSyntax.Expression value, boolean negated, List<String> options) {
        return "(" + operand(scope, value) + (negated ? " NOT IN (" : " IN (") + String.join(", ", options) + "))";
    }

    String between(Scope scope, IqlSyntax.Between between) {
        var type = sql.bound.orderings().get(between);
        if (type != null) return "(" + ordinal(scope, type, between.value())
                + (between.negated() ? " NOT BETWEEN " : " BETWEEN ") + ordinal(scope, type, between.lower())
                + " AND " + ordinal(scope, type, between.upper()) + ")";
        return "(" + operand(scope, between.value()) + (between.negated() ? " NOT BETWEEN " : " BETWEEN ")
                + literal(between.lower()) + " AND " + literal(between.upper()) + ")";
    }

    static String ordered(Scalar scalar) {
        return scalar.kind() == Kind.NUMBER ? IqlNumbers.key(scalar.sql()) : scalar.sql();
    }

    String textSearch(Scope scope, IqlSyntax.TextSearch search) {
        var field = sql.scalar(scope, sql.resolve(scope, search.value()), anchor(search.value()));
        String fn = search.prefix() ? "starts_with" : "contains";
        return fn + "(" + field.sql() + ", " + sql.parameter(search.text().value()) + ")";
    }

    String literal(IqlSyntax.Literal literal) {
        var value = sql.bound.literals().get(literal);
        if (literal.kind() == IqlSyntax.LiteralKind.CLASS) return quote(value.value().toString()) + "::VARCHAR";
        String input = constant(value);
        return value.kind() == Kind.NUMBER ? IqlNumbers.key(input) : input;
    }

    private String constant(IqlBinder.LiteralValue value) {
        String sql = this.sql.parameter(value.value());
        return switch (value.kind()) {
            case DATE -> "CAST(" + sql + " AS DATE)";
            case TIME -> "CAST(" + sql + " AS TIME)";
            case DATETIME -> "CAST(" + sql + " AS TIMESTAMP)";
            default -> sql;
        };
    }
}
