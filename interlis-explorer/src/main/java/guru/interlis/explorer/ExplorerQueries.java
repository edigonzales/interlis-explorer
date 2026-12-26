package guru.interlis.explorer;

import com.google.gson.JsonParser;
import guru.interlis.execution.OperationCancelledException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** Read-only queries for one opened Explorer store. Results are bounded previews. */
public final class ExplorerQueries {
    private static final int ROW_LIMIT = 1_000;
    private static final int CELL_LIMIT = 2_048;
    private static final int TIMEOUT_SECONDS = 60;
    private static final long CANCEL_RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    private final DuckDbStore store;

    public ExplorerQueries(DuckDbStore store) {
        this.store = Objects.requireNonNull(store);
    }

    public enum Mode { IQL, SQL }

    /** Replacement for the half-open UTF-16 range in the source passed for completion. */
    public record Suggestion(String text, String description, int start, int end) {}

    /** An object in this dataset and its nonnull stored value path. An empty path identifies the object itself. */
    public record Occurrence(long sourcePosition, String valuePath) {
        public Occurrence {
            Objects.requireNonNull(valuePath);
        }
    }

    /**
     * A geometry selected with IQL's explicit native geometry projection in this dataset.
     * The source position and path identify the exact stored occurrence. Unknown CRS and
     * unavailable native types are empty, with the latter carrying a projection error.
     */
    public record GeometryCell(long sourcePosition, String valuePath, Optional<String> crs,
                               Optional<String> geometryType, Optional<String> projectionError) {
        public GeometryCell {
            Objects.requireNonNull(valuePath);
            Objects.requireNonNull(crs);
            Objects.requireNonNull(geometryType);
            Objects.requireNonNull(projectionError);
        }

        private String preview() {
            return geometryType.map(type -> type + " · " + crs.orElse("CRS unknown"))
                    .orElse("Geometry unavailable");
        }
    }

    /**
     * Column labels and string previews in result order. All collections are immutable.
     * A null result still has the string preview "NULL". Each row's set in
     * {@code nullColumnsByRow} identifies its missing cells. A present geometry whose
     * native projection failed has a preview and a diagnostic in {@code geometriesByRow}.
     * Its coordinate key is the zero-based visible column, as for null cells.
     * An empty entry in {@code occurrencesByRow} indicates a row with no inspector destination.
     */
    public record Result(List<String> columns, List<List<String>> rows, boolean truncated,
                         List<Set<Integer>> nullColumnsByRow, List<Map<Integer, GeometryCell>> geometriesByRow,
                         List<Optional<Occurrence>> occurrencesByRow) {
        public Result {
            columns = List.copyOf(columns);
            rows = rows.stream().map(List::copyOf).toList();
            nullColumnsByRow = nullColumnsByRow.stream().map(Set::copyOf).toList();
            if (nullColumnsByRow.size() != rows.size()) {
                throw new IllegalArgumentException("Null column information must cover every result row");
            }
            geometriesByRow = geometriesByRow.stream().map(Map::copyOf).toList();
            if (geometriesByRow.size() != rows.size()) {
                throw new IllegalArgumentException("Geometry information must cover every result row");
            }
            occurrencesByRow = List.copyOf(occurrencesByRow);
            if (occurrencesByRow.size() != rows.size()) {
                throw new IllegalArgumentException("Occurrence information must cover every result row");
            }
        }

        /** Creates a result with geometry metadata and no inspector destinations. */
        public Result(List<String> columns, List<List<String>> rows, boolean truncated,
                      List<Set<Integer>> nullColumnsByRow, List<Map<Integer, GeometryCell>> geometriesByRow) {
            this(columns, rows, truncated, nullColumnsByRow, geometriesByRow,
                    Collections.nCopies(rows.size(), Optional.empty()));
        }

        /** Creates a result from string previews and null cells without geometry metadata. */
        public Result(List<String> columns, List<List<String>> rows, boolean truncated, List<Set<Integer>> nullColumnsByRow) {
            this(columns, rows, truncated, nullColumnsByRow, Collections.nCopies(rows.size(), Map.of()));
        }

        /** Creates a result from string previews without any null-cell information. */
        public Result(List<String> columns, List<List<String>> rows, boolean truncated) {
            this(columns, rows, truncated, Collections.nCopies(rows.size(), Set.of()));
        }

        /** Reports whether the cell at the zero-based result indices contains a null. */
        public boolean isNull(int row, int column) {
            return nullColumnsByRow.get(row).contains(column);
        }

        /** Returns the geometry occurrence, if present, at the zero-based result indices. */
        public Optional<GeometryCell> geometry(int row, int column) {
            return Optional.ofNullable(geometriesByRow.get(row).get(column));
        }

        /** Returns the inspector destination, if any, for the zero-based result row. */
        public Optional<Occurrence> occurrence(int row) {
            return occurrencesByRow.get(row);
        }
    }

    /** Cancellation handle for one call to execute. cancel requests cancellation without waiting for JDBC. */
    public static final class Cancellation {
        private final AtomicReference<PreparedStatement> statement = new AtomicReference<>();
        private final AtomicBoolean requested = new AtomicBoolean();

        public Cancellation() {}

        public void cancel() {
            if (requested.compareAndSet(false, true)) {
                var running = statement.get();
                if (running != null) {
                    Thread.startVirtualThread(() -> interrupt(running));
                }
            }
        }

        private void interrupt(PreparedStatement running) {
            // DuckDB ignores cancel until execute acquires the statement lock.
            while (statement.get() == running) {
                try {
                    running.cancel();
                } catch (SQLException ignored) {
                    return; // Closing a completed statement may race with cancel.
                }
                LockSupport.parkNanos(CANCEL_RETRY_NANOS);
            }
        }

        public boolean requested() {
            return requested.get();
        }

        private void check() {
            if (requested()) {
                throw new CancellationException();
            }
        }
    }

    /** Executes one IQL or native SQL query and materializes at most 1,001 preview rows in DuckDB. */
    public Result execute(Mode mode, String text, Cancellation cancellation) throws SQLException {
        Objects.requireNonNull(mode);
        Objects.requireNonNull(text);
        cancellation.check();
        if (mode == Mode.IQL) {
            var options = new QueryOptions(ROW_LIMIT, TIMEOUT_SECONDS, Map.of());
            try (var cursor = store.query(text, options, cancellation::requested)) {
                return preview(cursor);
            } catch (OperationCancelledException cancelled) {
                throw new CancellationException();
            }
        }
        try (var connection = store.duplicateForQuery()) {
            var select = singleSelect(connection, text, cancellation);
            List<String> labels;
            // The wrapper disambiguates duplicate labels. Take labels from the original SELECT.
            try (var original = connection.prepareStatement(text)) {
                labels = columnLabels(original.getMetaData());
            }
            cancellation.check();
            var boundedSql = "SELECT * FROM (" + select + ") LIMIT " + (ROW_LIMIT + 1);
            try (var query = connection.prepareStatement(boundedSql)) {
                return preview(query, cancellation, labels);
            }
        }
    }

    private static String singleSelect(Connection connection, String sql, Cancellation cancellation)
            throws SQLException {
        try (var classify = connection.prepareStatement("""
                WITH parsed AS (SELECT json_serialize_sql(?) AS tree)
                SELECT tree, CASE WHEN NOT (tree->>'error')::BOOLEAN
                        AND json_array_length(tree->'statements') = 1
                    THEN json_deserialize_sql(tree) END
                FROM parsed
                """)) {
            classify.setString(1, sql);
            return runStatement(classify, cancellation, () -> {
                try (var rows = classify.executeQuery()) {
                    rows.next();
                    var parsed = JsonParser.parseString(rows.getString(1)).getAsJsonObject();
                    if (parsed.get("error").getAsBoolean()) {
                        throw new SQLException(parsed.has("error_message")
                                ? parsed.get("error_message").getAsString() : "Expected one read-only SQL query.");
                    }
                    if (parsed.getAsJsonArray("statements").size() != 1) {
                        throw new SQLException("Enter exactly one read-only SQL query.");
                    }
                    return rows.getString(2);
                }
            });
        }
    }

    private static List<String> columnLabels(ResultSetMetaData metadata) throws SQLException {
        int count = metadata.getColumnCount();
        var columns = new ArrayList<String>(count);
        for (int index = 1; index <= count; index++) {
            columns.add(metadata.getColumnLabel(index));
        }
        return columns;
    }

    @FunctionalInterface
    private interface SqlOperation<T> {
        T run() throws SQLException;
    }

    private static <T> T runStatement(PreparedStatement statement, Cancellation cancellation,
                                      SqlOperation<T> operation) throws SQLException {
        statement.setQueryTimeout(TIMEOUT_SECONDS);
        cancellation.statement.set(statement);
        try {
            cancellation.check();
            var result = operation.run();
            cancellation.check();
            return result;
        } catch (SQLException failure) {
            cancellation.check();
            throw failure;
        } finally {
            cancellation.statement.compareAndSet(statement, null);
        }
    }

    private static Result preview(QueryCursor cursor) throws SQLException {
        var labels = cursor.columns().stream().map(QueryCursor.Column::label).toList();
        var data = new ArrayList<List<String>>();
        var nulls = new ArrayList<Set<Integer>>();
        var geometries = new ArrayList<Map<Integer, GeometryCell>>();
        var occurrences = new ArrayList<Optional<Occurrence>>();
        while (cursor.next()) {
            var row = new ArrayList<String>();
            var missing = new HashSet<Integer>();
            var spatial = new HashMap<Integer, GeometryCell>();
            for (int column = 0; column < labels.size(); column++) {
                var geometry = cursor.geometry(column);
                String text;
                if (geometry.isPresent()) {
                    spatial.put(column, geometry.get());
                    text = geometry.get().preview();
                } else {
                    text = cursor.getString(column);
                    if (text == null && cursor.state(column) == QueryCursor.State.INVALID) text = "Invalid value";
                }
                if (text == null) missing.add(column);
                row.add(text == null ? "NULL" : abbreviated(text));
            }
            data.add(row);
            nulls.add(missing);
            geometries.add(spatial);
            occurrences.add(cursor.occurrence());
        }
        return new Result(labels, data, cursor.truncated(), nulls, geometries, occurrences);
    }

    private static Result preview(PreparedStatement query, Cancellation cancellation, List<String> columns)
            throws SQLException {
        return runStatement(query, cancellation, () -> {
            try (var rows = query.executeQuery()) {
                var metadata = rows.getMetaData();
                var data = new ArrayList<List<String>>();
                var nulls = new ArrayList<Set<Integer>>();
                while (data.size() < ROW_LIMIT && rows.next()) {
                    cancellation.check();
                    var line = new ArrayList<String>();
                    var missing = new HashSet<Integer>();
                    for (int index = 1; index <= columns.size(); index++) {
                        var type = metadata.getColumnTypeName(index);
                        String value = "GEOMETRY".equalsIgnoreCase(type) || metadata.getColumnType(index) == Types.BLOB
                                ? (rows.getObject(index) == null ? null : type) : rows.getString(index);
                        if (value == null) missing.add(index - 1);
                        line.add(value == null ? "NULL" : abbreviated(value));
                    }
                    data.add(line);
                    nulls.add(missing);
                }
                cancellation.check();
                return new Result(columns, data, data.size() == ROW_LIMIT && rows.next(), nulls);
            }
        });
    }

    private static String abbreviated(String value) {
        if (value.length() <= CELL_LIMIT) {
            return value;
        }
        int end = Character.isHighSurrogate(value.charAt(CELL_LIMIT - 1)) ? CELL_LIMIT - 1 : CELL_LIMIT;
        return value.substring(0, end) + "…";
    }

    public List<Suggestion> completeIql(String text, int caret) {
        return Iql.complete(store.queryPlan(), text, caret).stream()
                .map(proposal -> new Suggestion(proposal.text(), proposal.description(),
                        proposal.start(), proposal.end())).toList();
    }

    /** Immutable catalog snapshot built once off the Swing event thread. */
    public record SqlCatalog(Map<String, List<String>> tables, List<String> functions, List<Table> sources) {
        /** A relation with its declared spelling and columns in catalog order. */
        public record Table(String catalog, String schema, String name, List<String> columns) {
            public Table {
                Objects.requireNonNull(catalog);
                Objects.requireNonNull(schema);
                Objects.requireNonNull(name);
                columns = List.copyOf(columns);
            }
        }

        public SqlCatalog(Map<String, List<String>> tables, List<String> functions) {
            this(tables, functions, tables.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .map(entry -> new Table("", "", entry.getKey(), entry.getValue())).toList());
        }

        public SqlCatalog {
            var copy = new LinkedHashMap<String, List<String>>();
            tables.forEach((name, columns) -> copy.put(name, List.copyOf(columns)));
            tables = Map.copyOf(copy);
            functions = List.copyOf(functions);
            sources = List.copyOf(sources);
        }

        /** Suggests full token replacements, using half-open UTF-16 offsets into text. */
        public List<Suggestion> complete(String text, int caret) {
            var relations = sources.stream().map(table -> new guru.interlis.explorer.projection.SqlCatalog.Table(
                    table.catalog(), table.schema(), table.name(), table.columns())).toList();
            return new guru.interlis.explorer.projection.SqlCatalog(relations, functions).complete(text, caret)
                    .stream().map(item -> new Suggestion(item.text(), item.description(), item.start(), item.end()))
                    .toList();
        }
    }

    public SqlCatalog sqlCatalog() throws SQLException {
        var columns = new LinkedHashMap<List<String>, List<String>>();
        var functions = new TreeSet<String>();
        try (var connection = store.duplicateForQuery();
             var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("""
                    SELECT database_name, schema_name, table_name, column_name FROM duckdb_columns()
                    WHERE NOT internal
                    ORDER BY database_name, schema_name, table_name, column_index
                    """)) {
                while (rows.next()) {
                    var table = List.of(rows.getString(1), rows.getString(2), rows.getString(3));
                    columns.computeIfAbsent(table, name -> new ArrayList<>()).add(rows.getString(4));
                }
            }
            try (var rows = statement.executeQuery("SELECT DISTINCT function_name FROM duckdb_functions()")) {
                while (rows.next()) {
                    functions.add(rows.getString(1));
                }
            }
        }
        var tables = new LinkedHashMap<String, List<String>>();
        var sources = new ArrayList<SqlCatalog.Table>();
        columns.forEach((name, names) -> {
            var table = new SqlCatalog.Table(name.get(0), name.get(1), name.get(2), names);
            sources.add(table);
            if (table.schema().equals("main")) {
                tables.putIfAbsent(table.name(), table.columns());
            }
        });
        return new SqlCatalog(tables, List.copyOf(functions), sources);
    }
}
