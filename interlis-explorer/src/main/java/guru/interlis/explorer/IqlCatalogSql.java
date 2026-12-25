package guru.interlis.explorer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import guru.interlis.execution.CancellationToken;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

/** Bind one typed relation, even when the catalog is empty. Only fixed column names enter SQL. */
final class IqlCatalogSql {
    private IqlCatalogSql() {}

    record Relation(List<IqlCatalog.Column> columns, String sql, String data) {
        String source(IqlSql generator) {
            return "(" + sql.replace(DATA, generator.parameter(data)) + ")";
        }
    }

    private static final String DATA = "\0catalog\0";

    static Relation relation(IqlCatalog.Table table, CancellationToken cancellation) {
        var fields = new StringJoiner(", ");
        var schema = new JsonObject();
        schema.addProperty("_row", "BIGINT");
        for (var column : table.columns()) {
            String type = switch (column.kind()) {
                case TEXT -> "VARCHAR";
                case NUMBER -> "BIGINT";
                case BOOLEAN -> "BOOLEAN";
                default -> throw new IllegalArgumentException("Unsupported catalog type");
            };
            schema.addProperty(column.name(), type);
            fields.add("entry." + IqlSql.identifier(column.name()));
        }
        var data = new JsonArray();
        for (var row : table.rows()) {
            cancellation.throwIfCancellationRequested();
            var item = new JsonObject();
            item.addProperty("_row", data.size());
            for (int i = 0; i < row.size(); i++) {
                String name = table.columns().get(i).name();
                switch (row.get(i)) {
                    case null -> { }
                    case String s -> item.addProperty(name, s);
                    case Number n -> item.addProperty(name, n);
                    case Boolean b -> item.addProperty(name, b);
                    default -> throw new IllegalArgumentException("Unsupported catalog value");
                }
            }
            data.add(item);
        }
        String sql = "SELECT entry._row, " + fields + " FROM (SELECT unnest(from_json(" + DATA + ", "
                + IqlSql.quote("[" + schema + "]") + ")) AS entry)";
        return new Relation(table.columns(), sql, data.toString());
    }

    static List<IqlCatalog.Column> countColumns(List<IqlCatalog.Column> base) {
        var columns = new ArrayList<>(base);
        columns.add(new IqlCatalog.Column("direct_count", QueryCursor.Kind.NUMBER));
        columns.add(new IqlCatalog.Column("total_count", QueryCursor.Kind.NUMBER));
        return List.copyOf(columns);
    }

    static Relation classCounts(Relation base, IqlModel model) {
        var links = new StringJoiner(", ");
        for (var owner : model.plan().objects()) {
            if (owner.kind() != guru.interlis.model.SymbolKind.CLASS || !model.visible(owner.name().declared())) continue;
            for (var child : model.descendants(owner)) {
                links.add("(" + IqlSql.quote(IqlSql.name(owner)) + ", " + IqlSql.quote(IqlSql.name(child)) + ")");
            }
        }
        String hierarchy = links.length() == 0 ? "SELECT NULL::VARCHAR, NULL::VARCHAR WHERE FALSE" : "VALUES " + links;
        String sql = """
                WITH population AS (SELECT type_name, count(*) AS n FROM object GROUP BY type_name),
                hierarchy(parent, child) AS (%s),
                totals AS (
                    SELECT parent, coalesce(max(n) FILTER (WHERE parent = child), 0) AS direct_count,
                           sum(n)::BIGINT AS total_count
                    FROM hierarchy JOIN population ON child = type_name GROUP BY parent
                )
                SELECT c.*, coalesce(direct_count, 0) AS direct_count, coalesce(total_count, 0) AS total_count
                FROM (%s) c LEFT JOIN totals ON qualified_name = parent
                """.formatted(hierarchy, base.sql());
        return new Relation(countColumns(base.columns()), sql, base.data());
    }

    static IqlSql.Program compile(Relation relation, int limit) {
        var columns = relation.columns().stream()
                .map(c -> new IqlSql.CursorColumn(c.kind(), null, 0, null, null)).toList();
        String sql = "SELECT * EXCLUDE (_row) FROM (" + relation.sql().replace(DATA, "?")
                + ") ORDER BY _row LIMIT " + (limit + 1L);
        var compiled = new Iql.Compiled(sql, List.of(relation.data()), List.of());
        return new IqlSql.Program(compiled, sql, columns, null, List.of());
    }
}
