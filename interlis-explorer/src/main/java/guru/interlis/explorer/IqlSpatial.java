package guru.interlis.explorer;

import guru.interlis.explorer.QueryCursor.Kind;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import static guru.interlis.explorer.IqlSql.*;

final class IqlSpatial {
    private final IqlSql sql;

    IqlSpatial(IqlSql sql) { this.sql = sql; }

    Computed measurement(Scope scope, IqlSyntax.Measurement measurement) {
        var path = measurement.path();
        var field = value(sql.resolve(scope, path), path.last());
        String function = measurement.name().text().toUpperCase(Locale.ROOT);
        sql.checks.add(new SpatialCheck(scope, field, path, null, function, new ArrayList<>()));
        return scope.measurements.computeIfAbsent(sql.bound.keys().key(measurement), ignored -> {
            sql.decimalOperands.add(measurement.name());
            String geom = sql.geometryTable(scope, field) + ".geom";
            String arguments = geom;
            if (measurement.point() != null) {
                // One constant point also gives GROUP BY and ORDER BY a stable expression.
                String point = sql.alias();
                scope.joins.add(" CROSS JOIN (SELECT ST_Point(" + sql.parameter(measurement.point().x()) + ", "
                        + sql.parameter(measurement.point().y()) + ") AS origin) " + point);
                arguments += ", " + point + ".origin";
            }
            String result = "ST_" + function + "(" + arguments + ")";
            if (function.equals("LENGTH")) result = planarLength(geom);
            if (measurement.point() != null) result = "CASE WHEN NOT ST_IsEmpty(" + geom + ") THEN " + result + " END";
            return new Computed(Kind.NUMBER, IqlNumbers.measurement(result));
        });
    }

    // Native and Wasm ST_Length can disagree by one ulp for identical WKB.
    // Keep XY arithmetic and summation order explicit, restarting at every part.
    private static String planarLength(String geom) {
        return """
                CASE WHEN %1$s IS NULL THEN NULL ELSE coalesce(list_sum(list_transform(
                    list_transform(ST_Dump(%1$s), lambda part:
                        list_transform(ST_Dump(ST_Points(part.geom)), lambda pt:
                            {'x': ST_X(pt.geom), 'y': ST_Y(pt.geom)})),
                    lambda coords: list_sum(list_transform(
                        list_transform(list_zip(coords, coords[2:], true), lambda pair:
                            {'dx': pair[2].x - pair[1].x, 'dy': pair[2].y - pair[1].y}),
                        lambda delta: sqrt(delta.dx * delta.dx + delta.dy * delta.dy)
                    ))
                )), 0.0) END
                """.formatted(geom);
    }

    // Form an independent inner relation. DuckDB can use its spatial join operator
    // and a semi join on occurrence IDs, without executing a subquery per object.
    String exists(Scope outer, IqlSyntax.SpatialExists exists) {
        var correlation = sql.bound.correlations().get(exists);
        var source = correlation.source();
        var base = sql.model.base(source);
        var table = sql.alias();
        var types = exists.only() ? List.of(base) : sql.model.descendants(base);
        var inner = new Scope(null, sql.from(source, table), table + ".type_name IN " + typeNames(types),
                exists.alias().text(), objectRow(source, table));
        for (var expansion : exists.expansions()) inner = sql.paths.expand(inner, expansion).scope();
        int firstCheck = sql.checks.size();
        String filter = correlation.local() == null ? "" : " AND (" + sql.predicate(inner, correlation.local()) + ")";
        if (sql.checks.size() != firstCheck) throw exists.alias().error("Use scalar filters alongside the spatial correlation");
        var left = value(sql.resolve(outer, correlation.outer()), correlation.outer().last());
        var right = value(sql.resolve(inner, correlation.inner()), correlation.inner().last());
        var lineage = inner.lineage();
        String from = lineage.stream().map(layer -> layer.layer(true)).collect(Collectors.joining());
        String where = lineage.stream().map(layer -> layer.restriction).collect(Collectors.joining(" AND "));
        String candidates = " FROM " + from + " JOIN geometry ig ON " + projectionKey("ig", right)
                + " WHERE " + where + filter;
        sql.checks.add(new SpatialCheck(outer, left, correlation.outer(), null, null, new ArrayList<>(), candidates));
        String args = correlation.reverse() ? "b.geom, a.geom" : "a.geom, b.geom";
        String key = left.position();
        String selected = "a.source_position";
        String restriction = "";
        if (left.path().constant() != null) restriction = " WHERE a.value_path = " + left.path().sql();
        else {
            key = "(" + key + ", " + left.path().sql() + ")";
            selected += ", a.value_path";
        }
        return "coalesce(" + key + " IN (SELECT " + selected + " FROM geometry a JOIN (SELECT ig.geom"
                + candidates + ") b ON ST_" + correlation.operation() + "(" + args + ")" + restriction + "), FALSE)";
    }

    String spatialRelation(Scope scope, IqlSyntax.SpatialRelation relation) {
        var left = value(sql.resolve(scope, relation.path()), relation.path().last());
        var right = value(sql.resolve(scope, relation.other()), relation.other().last());
        sql.checks.add(new SpatialCheck(scope, left, relation.path(), right, null, new ArrayList<>()));
        return "ST_" + relation.operation() + "(" + sql.geometryTable(scope, left) + ".geom, "
                + sql.geometryTable(scope, right) + ".geom)";
    }

    String intersects(Scope scope, IqlSyntax.Intersects predicate, boolean distinguishUnknown) {
        var value = value(sql.resolve(scope, predicate.path()), predicate.path().last());
        var box = predicate.box().stream().map(sql::parameter).toList();
        String condition = "ST_" + predicate.operation() + "(geom, ST_MakeEnvelope(" + String.join(", ", box) + "))";
        return spatialMatch(scope, value, predicate.path(), condition, null, distinguishUnknown);
    }

    String withinDistance(Scope scope, IqlSyntax.WithinDistance predicate, boolean distinguishUnknown) {
        var value = value(sql.resolve(scope, predicate.path()), predicate.path().last());
        String point = "ST_Point(" + sql.parameter(predicate.x()) + ", " + sql.parameter(predicate.y()) + ")";
        String condition = "ST_DWithin(geom, " + point + ", " + sql.parameter(predicate.radius()) + ")";
        return spatialMatch(scope, value, predicate.path(), condition, LV95, distinguishUnknown);
    }

    String spatialMatch(Scope scope, Value value, IqlSyntax.Path path, String condition,
                                String requiredCrs, boolean distinguishUnknown) {
        sql.checks.add(new SpatialCheck(scope, value, path, null, requiredCrs == null ? null : "WITHIN_DISTANCE", new ArrayList<>()));
        String match = sql.alias();
        String crsFilter = requiredCrs == null ? "" : "crs = " + quote(requiredCrs) + " AND ";
        // Keep the indexed column and its constant search arguments visible to DuckDB's optimizer.
        String matches = "EXISTS (SELECT 1 FROM (SELECT source_position, value_path FROM geometry"
                + " WHERE " + crsFilter + condition + ") " + match
                + " WHERE " + projectionKey(match, value) + ")";
        if (!distinguishUnknown) return matches;
        String present = sql.alias();
        return "(CASE WHEN EXISTS (SELECT 1 FROM geometry " + present + " WHERE " + projectionKey(present, value)
                + ") THEN " + matches + " END)";
    }

    List<Iql.Check> preflightChecks() {
        // Repeated expressions in SELECT, GROUP BY and ORDER BY can cover the same
        // occurrences. Preserve the first source range for each distinct check.
        record Request(String sql, List<Object> parameters) {}
        var unique = new LinkedHashMap<Request, Iql.Check>();
        for (var check : sql.checks) {
            var statement = spatialCheck(check);
            unique.putIfAbsent(new Request(statement.sql(), statement.parameters()), statement);
        }
        return List.copyOf(unique.values());
    }

    Iql.Check spatialCheck(SpatialCheck check) {
        Value value = check.value();
        var lineage = check.scope().lineage();
        var guardedScopes = check.guards().stream().map(Guard::scope).collect(Collectors.toSet());
        String scope = lineage.stream().map(layer -> layer.layer(guardedScopes.contains(layer)))
                .collect(Collectors.joining());
        String where = lineage.stream().map(layer -> layer.restriction).collect(Collectors.joining(" AND "));
        var checkParameters = new ArrayList<Object>();
        var guards = new StringBuilder();
        for (var guard : check.guards()) {
            guards.append(" AND (").append(guard.sql()).append(')');
        }
        if (check.candidates() != null) {
            // Scan only the two filtered sets of metadata, never their Cartesian product.
            String scan = "WITH participants AS (SELECT g.crs, g.projection_error, 0 AS side FROM " + scope
                    + " JOIN geometry g ON " + projectionKey("g", value) + " WHERE " + where + guards
                    + " UNION ALL SELECT ig.crs, ig.projection_error, 1 AS side" + check.candidates() + ") "
                    + "SELECT CASE WHEN count(DISTINCT side) < 2 THEN NULL"
                    + " WHEN count(projection_error) > 0 THEN 'A geometry on this path has no native projection'"
                    + " WHEN count(crs) < count(*) THEN 'The coordinate reference system is unknown on this path'"
                    + " WHEN count(DISTINCT crs) > 1 THEN 'Spatial comparison requires matching coordinate reference systems'"
                    + " END FROM participants";
            return new Iql.Check(sql.jdbc(scan, checkParameters), checkParameters, check.path().first().start(), check.path().last().end());
        }
        boolean pair = check.other() != null;
        String failure = "g.projection_error IS NOT NULL" + (pair ? " OR h.projection_error IS NOT NULL" : "");
        String unknown = "g.crs IS NULL" + (pair ? " OR h.crs IS NULL" : "");
        String requirement = "";
        if (pair) {
            scope += " JOIN geometry h ON " + projectionKey("h", check.other());
            requirement = " WHEN count(*) FILTER (WHERE g.crs <> h.crs) > 0"
                    + " THEN 'Spatial comparison requires matching coordinate reference systems'";
        } else if (check.metricFunction() != null) {
            requirement = " WHEN count(*) FILTER (WHERE g.crs <> " + quote(LV95) + ") > 0"
                    + " THEN " + quote(check.metricFunction() + " requires LV95 (" + LV95 + ") on this path");
        }
        String sql = "SELECT CASE WHEN count(*) FILTER (WHERE " + failure + ") > 0"
                + " THEN 'A geometry on this path has no native projection'"
                + " WHEN count(*) FILTER (WHERE " + unknown + ") > 0 THEN 'The coordinate reference system is unknown on this path'"
                + " WHEN count(DISTINCT g.crs) > 1 THEN 'This path has more than one coordinate reference system'"
                + requirement + " END"
                + " FROM " + scope + " JOIN geometry g ON " + projectionKey("g", value) + " WHERE " + where + guards;
        return new Iql.Check(this.sql.jdbc(sql, checkParameters), checkParameters, check.path().first().start(), check.path().last().end());
    }
}
