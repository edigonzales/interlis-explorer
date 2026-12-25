package guru.interlis.explorer;

import guru.interlis.execution.CancellationToken;
import guru.interlis.explorer.IqlCatalog.Column;
import guru.interlis.explorer.IqlCatalogSql.Relation;
import guru.interlis.explorer.QueryCursor.Kind;
import guru.interlis.model.ReferenceType;
import guru.interlis.transfer.AttributeSlot;
import guru.interlis.transfer.ObjectDescriptor;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

import static guru.interlis.explorer.IqlSql.quote;
import static guru.interlis.explorer.IqlSql.typeNames;

/** Set-based statistics over direct, effective transfer slots in declaration order. */
final class IqlProfiles {
    private IqlProfiles() {}

    static final List<Column> COLUMNS = List.of(
            new Column("name", Kind.TEXT), new Column("type", Kind.TEXT), new Column("unit", Kind.TEXT),
            number("object_count"), number("value_count"), number("missing_count"), number("undefined_count"),
            number("invalid_count"), number("unresolved_count"), number("incompatible_count"),
            number("projection_error_count"), number("unknown_count"), number("distinct_count"),
            number("minimum"), number("maximum"));

    private static Column number(String name) { return new Column(name, Kind.NUMBER); }

    // A subtype may override a slot. Physical paths use its actual declaration.
    private static String slot(IqlModel model, ObjectDescriptor type, AttributeSlot declared) {
        var actual = model.attribute(type, IqlModel.shortName(declared)).orElse(declared);
        return quote("/" + actual.name().declared());
    }

    static Relation enumeration(IqlModel model, ObjectDescriptor owner, IqlModel.Attribute field, Relation base) {
        var slots = new StringJoiner(", ");
        for (var type : model.descendants(owner)) {
            slots.add("(" + quote(IqlSql.name(type)) + ", " + slot(model, type, field.slot()) + ")");
        }
        String sql = """
                WITH nodes AS MATERIALIZED (%s),
                slots(type_name, value_path) AS (VALUES %s),
                frequencies AS (
                    SELECT s.text_value AS code, count(*) AS n
                    FROM object o JOIN slots a USING (type_name)
                    JOIN scalar s ON s.source_position = o.position AND s.value_path = a.value_path
                    GROUP BY s.text_value
                ), valid AS (
                    SELECT code, n FROM frequencies JOIN nodes ON path = code WHERE selectable
                )
                SELECT nodes.*,
                       CASE WHEN bool_or(selectable) THEN coalesce(max(n) FILTER (WHERE path = code), 0) END AS direct_count,
                       coalesce(sum(n), 0)::BIGINT AS total_count
                FROM nodes LEFT JOIN valid ON path = code OR starts_with(code, path || '.')
                GROUP BY ALL
                """.formatted(base.sql(), slots);
        return new Relation(IqlCatalogSql.countColumns(base.columns()), sql, base.data());
    }

    static Relation attributes(IqlModel model, ObjectDescriptor owner, List<AttributeSlot> attributes,
                               Relation base, CancellationToken cancellation) {
        var slots = new StringJoiner(", ");
        var types = model.descendants(owner);
        var references = new StringJoiner(" ");
        var containers = new java.util.LinkedHashSet<String>();
        boolean geometry = false, scalar = false;
        var scalarIds = new ArrayList<String>();
        for (int i = 0; i < attributes.size(); i++) {
            cancellation.throwIfCancellationRequested();
            var attr = attributes.get(i);
            var type = model.type(attr);
            String kind = IqlBinder.kindOf(type).name();
            if (type instanceof ReferenceType ref) {
                kind = "REFERENCE";
                var allowed = ref.targetRoots().isEmpty() ? "TRUE"
                        : "target.type_name IN " + typeNames(model.allowedTargets(ref.targetRoots()));
                references.add("WHEN " + i + " THEN " + allowed);
            } else if (IqlSql.kind(type) != null) {
                scalar = true;
                scalarIds.add(Integer.toString(i));
            } else if (kind.equals("GEOMETRY")) geometry = true;
            for (var actual : types) {
                String path = slot(model, actual, attr);
                if (kind.equals("VALUE")) containers.add(path);
                slots.add("(" + i + ", " + quote(IqlSql.name(actual)) + ", " + path
                        + ", " + quote(kind) + ")");
            }
        }
        var values = new StringJoiner(" UNION ALL ");
        // Each projection reports only present occurrences. Explicit errors take
        // precedence over secondary errors such as an unavailable native geometry.
        if (scalar) values.add("""
                SELECT source_position, value_path,
                       CASE WHEN text_value IS NOT NULL AND
                           ((kind = 'DATE' AND date_value IS NULL) OR (kind = 'TIME' AND time_value IS NULL)
                            OR (kind = 'DATETIME' AND datetime_value IS NULL)) THEN 'INVALID' ELSE 'VALUE' END AS status,
                       CASE kind WHEN 'NUMBER' THEN number_plain WHEN 'BOOLEAN' THEN boolean_value::VARCHAR
                           WHEN 'DATE' THEN date_value::VARCHAR WHEN 'TIME' THEN time_value::VARCHAR
                           WHEN 'DATETIME' THEN datetime_value::VARCHAR ELSE text_value END AS val
                FROM scalar JOIN (SELECT DISTINCT value_path, kind FROM slots) USING (value_path)
                """);
        if (geometry) values.add("""
                SELECT source_position, value_path,
                       IF(projection_error IS NULL, 'VALUE', 'PROJECTION_ERROR') AS status, NULL::VARCHAR AS val
                FROM geometry
                """);
        if (references.length() > 0) values.add("""
                SELECT r.source_position, r.value_path,
                       CASE WHEN r.target_position IS NULL THEN 'UNRESOLVED'
                            WHEN CASE slot_id %s END THEN 'VALUE' ELSE 'INCOMPATIBLE' END AS status,
                       NULL::VARCHAR AS val
                FROM reference r JOIN (SELECT DISTINCT slot_id, value_path FROM slots WHERE kind = 'REFERENCE') a
                    ON a.value_path = r.value_path
                LEFT JOIN object target ON target.position = r.target_position
                """.formatted(references));
        // For a container even a present empty list differs from a missing slot.
        // Retain only matching keys, never the full object in the materialized CTE.
        String keys = "";
        if (!containers.isEmpty()) {
            keys = ", list_filter(json_keys(fields), lambda key: '/' || key IN ("
                    + String.join(", ", containers) + ")) AS present_keys";
            values.add("""
                    SELECT position AS source_position, '/' || unnest(present_keys) AS value_path,
                           'VALUE' AS status, NULL::VARCHAR AS val FROM population
                    """);
        }
        if (values.length() == 0) values.add("SELECT NULL::BIGINT AS source_position, NULL::VARCHAR AS value_path,"
                + " NULL::VARCHAR AS status, NULL::VARCHAR AS val WHERE FALSE");
        String mapping = slots.length() == 0 ? "SELECT 0, ''::VARCHAR, ''::VARCHAR, ''::VARCHAR WHERE FALSE" : "VALUES " + slots;
        String distinct = scalarIds.isEmpty() ? "NULL::BIGINT" : "CASE WHEN _row IN (" + String.join(", ", scalarIds)
                + ") THEN coalesce(different, 0) END";
        String sql = """
                WITH population AS MATERIALIZED (
                    SELECT position, type_name %s FROM object WHERE type_name IN %s
                ), slots(slot_id, type_name, value_path, kind) AS MATERIALIZED (%s),
                projected AS (%s),
                present AS (
                    SELECT slot_id, kind, coalesce(e.state, p.status) AS status, p.val,
                           CASE WHEN kind = 'NUMBER' THEN iql_order_key(p.val) END AS numeric_order
                    FROM projected p FULL JOIN value_state e USING (source_position, value_path)
                    JOIN population o ON o.position = coalesce(p.source_position, e.source_position)
                    JOIN slots a ON a.type_name = o.type_name AND a.value_path = coalesce(p.value_path, e.value_path)
                ), totals AS (
                    SELECT slot_id, count(*) AS supplied,
                           countif(status = 'VALUE') AS good, countif(status = 'UNDEFINED') AS undef,
                           countif(status = 'INVALID') AS invalid, countif(status = 'UNRESOLVED') AS unresolved,
                           countif(status = 'INCOMPATIBLE') AS incompatible, countif(status = 'PROJECTION_ERROR') AS failed,
                           countif(status = 'UNKNOWN') AS unknowns,
                           count(DISTINCT val) FILTER (WHERE status = 'VALUE') AS different,
                           arg_min(val, numeric_order) FILTER (WHERE kind = 'NUMBER' AND status = 'VALUE') AS minimum,
                           arg_max(val, numeric_order) FILTER (WHERE kind = 'NUMBER' AND status = 'VALUE') AS maximum
                    FROM present GROUP BY slot_id
                )
                SELECT meta.*, object_count, coalesce(good, 0) AS value_count,
                       object_count - coalesce(supplied, 0) AS missing_count, coalesce(undef, 0) AS undefined_count,
                       coalesce(invalid, 0) AS invalid_count, coalesce(unresolved, 0) AS unresolved_count,
                       coalesce(incompatible, 0) AS incompatible_count, coalesce(failed, 0) AS projection_error_count,
                       coalesce(unknowns, 0) AS unknown_count, %s AS distinct_count, minimum, maximum
                FROM (%s) meta CROSS JOIN (SELECT count(*) AS object_count FROM population)
                LEFT JOIN totals ON slot_id = _row
                """.formatted(keys, typeNames(types), mapping, values, distinct, base.sql());
        return new Relation(COLUMNS, sql, base.data());
    }
}
