package guru.interlis.explorer;

import guru.interlis.explorer.QueryCursor.Kind;
import guru.interlis.model.CollectionType;
import guru.interlis.model.CoordinateType;
import guru.interlis.model.GeometryType;
import guru.interlis.model.ReferenceType;
import guru.interlis.model.StructureValueType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static guru.interlis.explorer.IqlBinder.anchor;
import static guru.interlis.explorer.IqlSql.*;

final class IqlResults {
    private final IqlSql sql;

    IqlResults(IqlSql sql) { this.sql = sql; }

    /** Append each row-dependent metadata expression once, after all visible columns. */
    static final class CursorMetadata {
        final int visible;
        final Map<String, Integer> indices = new LinkedHashMap<>();

        CursorMetadata(int visible) { this.visible = visible; }

        int column(String sql) {
            return indices.computeIfAbsent(sql, ignored -> visible + indices.size() + 1);
        }

        Source source(String position, SqlText path) {
            return new Source(column(position), path.constant() == null ? column(path.sql()) : 0, path.constant());
        }

        String sql() {
            return indices.isEmpty() ? "" : ", " + String.join(", ", indices.keySet());
        }
    }

    Source cursorSource(CursorMetadata cursor, Scope scope, Binding binding) {
        if (binding instanceof Row row && row.associationId() != null) {
            return cursor.source(row.position(), row.valuePath());
        }
        if (!(binding instanceof Value field)) return null;
        if (field.role() == null) return cursor.source(field.position(), field.path());
        if (field.role().multiple()) return null;
        if (field.role().link()) {
            var row = sql.paths.traverse(scope, field);
            return cursor.source(row.position(), row.valuePath());
        }
        String end = sql.paths.endpoint(scope, field);
        return cursor.source(end + ".source_position", SqlText.dynamic(end + ".reference_path"));
    }

    String project(Scope scope, Binding binding) {
        if (binding instanceof Row row) return row.identity();
        if (binding instanceof Position position) return position.sql();
        if (binding instanceof Computed computed) return computed.sql();
        var value = (Value) binding;
        if (value.role() != null) {
            if (value.role().multiple()) return sql.paths.roleCount(scope, value);
            if (value.role().link()) return sql.paths.traverse(scope, value).typeName();
            return sql.paths.endpoint(scope, value) + ".identity_key";
        }
        return switch (value.type()) {
            case ReferenceType ignored -> sql.paths.reference(scope, value) + ".target_key";
            case GeometryType ignored -> geometrySummary(scope, value);
            case CoordinateType ignored -> geometrySummary(scope, value);
            case StructureValueType ignored -> structureName(value);
            case CollectionType ignored -> "CASE WHEN " + tag(value.raw()) + " = 'repeated' THEN "
                    + text(value.raw(), "$[1]") + " || ' (' || json_array_length(" + value.raw() + ", '$[2]') || ')' END";
            default -> projection(scope, value);
        };
    }

    String projection(Scope scope, Value value) {
        if (kind(value.type()) == null) return kindSummary(value.raw(), "Value");
        return sql.scalar(scope, value).sql();
    }

    String geometrySummary(Scope scope, Value field) {
        return "CASE WHEN coalesce((" + sql.state(scope, field) + "), 'VALUE') IN ('VALUE', 'INVALID') THEN 'Geometry' END";
    }

    record Columns(CursorMetadata cursor, Source rowSource, List<CursorColumn> cursorColumns,
                   List<String> states, List<String> columns, List<String> projected,
                   List<Integer> geometryColumns, List<String> previewMetadata) {}

    Columns render(Scope scope, Occurrence occurrence, boolean navigable) {
        var query = sql.bound.query();
        boolean grouped = sql.bound.aggregate() && !sql.bound.groups().isEmpty();
        boolean aggregate = sql.bound.aggregate();
        var cursor = new CursorMetadata(sql.bound.columns().size());
        var rowSource = navigable ? cursor.source(occurrence.position(), occurrence.path()) : null;
        var cursorColumns = new ArrayList<CursorColumn>();
        var states = new ArrayList<String>();
        var columns = new ArrayList<String>();
        var projected = new ArrayList<String>();
        var geometryColumns = new ArrayList<Integer>();
        var previewMetadata = new ArrayList<String>();
        for (var column : sql.bound.columns()) {
            var selection = column.selection();
            var expression = selection.expression();
            var token = anchor(expression);
            Binding binding = sql.resolve(scope, expression);
            String label = selection.alias() == null ? token.text() : selection.alias().text();
            Geometry geometry = null;
            String projection;
            if (selection.aggregate() != null) {
                projection = project(scope, binding);
                if (selection.alias() == null) label = selection.aggregate().name().toLowerCase(Locale.ROOT);
            } else if (grouped) {
                projection = sql.scalar(scope, binding, token).sql();
            } else if (column.geometry()) {
                String geo = sql.geometryTable(scope, value(binding, token));
                geometryColumns.add(columns.size());
                previewMetadata.add(geo + ".source_position");
                previewMetadata.add(geo + ".value_path");
                previewMetadata.add(geo + ".crs");
                previewMetadata.add(geo + ".projection_error");
                geometry = new Geometry(cursor.column(geo + ".crs"), cursor.column(geo + ".projection_error"));
                projection = geo + ".geom";
            } else {
                projection = project(scope, binding);
            }
            String state = selection.aggregate() != null ? "NULL" : sql.state(scope, binding);
            int stateColumn = 0;
            if (!state.equals("NULL")) {
                states.add(state);
                stateColumn = cursor.column(state);
            }
            var origin = aggregate || query.distinct() ? null : cursorSource(cursor, scope, binding);
            var type = column.type();
            var kind = type.role() == null ? type.kind() : type.role().multiple() ? Kind.NUMBER : Kind.TEXT;
            cursorColumns.add(new CursorColumn(kind, type.value(), stateColumn, origin, geometry));
            columns.add(projection + " AS " + identifier(label));
            projected.add(projection);
        }
        return new Columns(cursor, rowSource, cursorColumns, states, columns, projected, geometryColumns, previewMetadata);
    }
}
