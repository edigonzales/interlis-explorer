package guru.interlis.explorer;

import guru.interlis.explorer.projection.internal.StoreCodec;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import guru.interlis.execution.CancellationToken;
import guru.interlis.explorer.ExplorerQueries.GeometryCell;
import guru.interlis.explorer.ExplorerQueries.Occurrence;
import guru.interlis.model.TypeDescriptor;
import guru.interlis.transfer.TransferValue;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * Single-consumer, forward-only IQL result. Columns are zero-based. Call next before
 * reading a row. Values are detached from JDBC. Close even after cancellation or early exit.
 * DuckDB may materialize the result during execution. Use QueryOptions to bound it.
 */
public final class QueryCursor implements AutoCloseable {
    public enum Kind { TEXT, NUMBER, BOOLEAN, ENUMERATION, DATE, TIME, DATETIME, GEOMETRY, OBJECT, VALUE }
    public enum State { VALUE, NULL, MISSING, UNDEFINED, UNKNOWN, INVALID, UNRESOLVED, INCOMPATIBLE, PROJECTION_ERROR }

    /** Label in result order and optional attribute type, including the unit of a numeric aggregate. */
    public record Column(String label, Kind kind, Optional<TypeDescriptor> modelType) {}

    private final StoreCodec codec;
    private final DuckDbStore store;
    private final QueryOptions options;
    private record Original(String type, JsonObject fields) {}
    private final Map<Long, Original> originals = new HashMap<>();
    private Connection lookup;
    private PreparedStatement fields;
    private final Connection connection;
    private final PreparedStatement statement;
    private final ResultSet rows;
    private final CancellationToken cancellation;
    private final List<Column> columns;
    private final List<IqlSql.CursorColumn> layout;
    private final IqlSql.Source occurrence;
    private int count;
    private boolean current;
    private boolean finished;
    private boolean truncated;
    private boolean closed;

    private QueryCursor(DuckDbStore store, StoreCodec codec, Connection connection, PreparedStatement statement, ResultSet rows,
                        IqlSql.Program program, QueryOptions options, CancellationToken cancellation) throws SQLException {
        this.store = store;
        this.codec = codec;
        this.connection = connection;
        this.statement = statement;
        this.rows = rows;
        this.cancellation = cancellation;
        this.options = options;
        var metadata = rows.getMetaData();
        var result = new ArrayList<Column>();
        layout = program.columns();
        occurrence = program.occurrence();
        for (var column : layout) {
            result.add(new Column(metadata.getColumnLabel(result.size() + 1), column.kind(),
                    Optional.ofNullable(column.modelType())));
        }
        columns = List.copyOf(result);
    }

    static QueryCursor open(DuckDbStore store, StoreCodec codec, String text, QueryOptions options,
                            CancellationToken cancellation) throws SQLException {
        cancellation.throwIfCancellationRequested();
        var program = Iql.prepare(store.queryPlan(), text, options.maxRows(), options.parameters(), cancellation);
        var compiled = program.compiled();
        var connection = store.duplicateForQuery();
        try {
            for (var check : compiled.checks()) {
                if (!store.spatialAvailable()) {
                    throw new Iql.QueryException(Iql.Code.SPATIAL, "DuckDB Spatial is unavailable. "
                            + store.spatialDiagnostic().orElse("Reopen the dataset to retry loading the extension."),
                            check.start(), check.end());
                }
                try (var checkStatement = connection.prepareStatement(check.sql());
                     var result = execute(checkStatement, check.parameters(), options, cancellation)) {
                    String problem = result.next() ? result.getString(1) : null;
                    if (problem != null) {
                        throw new Iql.QueryException(Iql.Code.SPATIAL, problem, check.start(), check.end());
                    }
                }
            }
            var statement = connection.prepareStatement(program.cursorSql());
            try {
                var rows = execute(statement, compiled.parameters(), options, cancellation);
                return new QueryCursor(store, codec, connection, statement, rows, program, options, cancellation);
            } catch (SQLException | RuntimeException | Error failure) {
                try { statement.close(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        } catch (SQLException | RuntimeException | Error failure) {
            try { connection.close(); } catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
            cancellation.throwIfCancellationRequested();
            if (failure instanceof SQLException sql && decimalFailure(sql.getMessage())) {
                var operand = program.decimalOperands().stream()
                        .filter(token -> !sql.getMessage().contains("IQL decimal precision exceeded at ")
                                || sql.getMessage().endsWith("at " + token.start()))
                        .findFirst();
                if (operand.isPresent()) {
                    var token = operand.orElseThrow();
                    var problem = new Iql.QueryException(Iql.Code.PRECISION,
                            "Arithmetic, measurements, SUM and AVG require values representable as DECIMAL(38,18)",
                            token.start(), token.end());
                    problem.initCause(failure);
                    throw problem;
                }
            }
            throw failure;
        }
    }

    private static boolean decimalFailure(String message) {
        if (message == null) return false;
        // A DuckDB diagnostic can include the SQL text after the first line.
        // Seeing a DECIMAL cast in that excerpt does not imply overflow.
        String cause = message.lines().findFirst().orElse("");
        return cause.contains("IQL decimal precision") || cause.contains("DECIMAL(38,18)")
                || cause.contains("Overflow in HUGEINT") || cause.contains("DECIMAL(38)") && cause.contains("Overflow");
    }

    private static ResultSet execute(PreparedStatement statement, List<Object> parameters, QueryOptions options,
                                     CancellationToken cancellation) throws SQLException {
        statement.setQueryTimeout(options.timeoutSeconds());
        for (int index = 0; index < parameters.size(); index++) statement.setObject(index + 1, parameters.get(index));
        cancellation.throwIfCancellationRequested();
        var running = new AtomicBoolean(true);
        // DuckDB ignores cancellation just before acquiring its execution lock. Retry until execution ends.
        var watcher = Thread.startVirtualThread(() -> {
            while (running.get()) {
                if (cancellation.isCancellationRequested()) {
                    try { statement.cancel(); } catch (SQLException closed) { return; }
                }
                LockSupport.parkNanos(10_000_000);
            }
        });
        try {
            var result = statement.executeQuery();
            cancellation.throwIfCancellationRequested();
            return result;
        } finally {
            running.set(false);
            LockSupport.unpark(watcher);
        }
    }

    /** Immutable list, available before the first row and after closing. */
    public List<Column> columns() { return columns; }

    /** True once next has detected an extra row beyond the configured host limit. */
    public boolean truncated() { return truncated; }

    public boolean next() throws SQLException {
        if (closed) throw new IllegalStateException("Cursor closed");
        if (finished) return false;
        current = false;
        originals.clear();
        cancellation.throwIfCancellationRequested();
        boolean more = rows.next();
        if (!more || count == options.maxRows()) {
            truncated = more;
            finished = true;
            return false;
        }
        count++;
        current = true;
        return true;
    }

    private void requireRow() {
        if (!current) throw new IllegalStateException("No current row");
        cancellation.throwIfCancellationRequested();
    }

    /** The inspector destination for an unambiguous result row, absent for groups and DISTINCT. */
    public Optional<Occurrence> occurrence() throws SQLException {
        requireRow();
        return readOccurrence(occurrence);
    }

    private Optional<Occurrence> readOccurrence(IqlSql.Source source) throws SQLException {
        if (source == null) return Optional.empty();
        long position = rows.getLong(source.positionColumn());
        if (rows.wasNull()) return Optional.empty();
        String path = source.pathColumn() == 0 ? source.constantPath() : rows.getString(source.pathColumn());
        return path == null ? Optional.empty() : Optional.of(new Occurrence(position, path));
    }

    private String explicitState(IqlSql.CursorColumn column) throws SQLException {
        return column.stateColumn() == 0 ? null : rows.getString(column.stateColumn());
    }

    /**
     * Original attribute, association occurrence or explicit role end, including lexemes, for a concrete projection.
     * Loads each requested source object once per current row on a separate read-only connection.
     */
    public Optional<TransferValue> sourceValue(int column) throws SQLException {
        var source = occurrence(column);
        if (source.isEmpty()) return Optional.empty();
        var at = source.get();
        var object = originals.get(at.sourcePosition());
        if (object == null) {
            if (lookup == null) lookup = store.duplicateForQuery();
            if (fields == null) fields = lookup.prepareStatement("SELECT type_name, fields FROM object WHERE position = ?");
            try (var result = execute(fields, List.of(at.sourcePosition()), options, cancellation)) {
                if (!result.next()) throw new SQLException("Missing source object " + at.sourcePosition());
                object = new Original(result.getString(1), JsonParser.parseString(result.getString(2)).getAsJsonObject());
                originals.put(at.sourcePosition(), object);
            }
        }
        return Optional.of(at.valuePath().isEmpty() ? codec.structure(object.type(), object.fields())
                : codec.valueAt(object.fields(), at.valuePath()));
    }

    /** Actual object and nested path of a projected field, including navigated targets. */
    public Optional<Occurrence> occurrence(int column) throws SQLException {
        requireRow();
        var cell = layout.get(column);
        if (cell.source() == null) return Optional.empty();
        String state = explicitState(cell);
        if ("MISSING".equals(state) || "UNKNOWN".equals(state)) return Optional.empty();
        return readOccurrence(cell.source());
    }

    public Optional<GeometryCell> geometry(int column) throws SQLException {
        requireRow();
        var cell = layout.get(column);
        var geometry = cell.geometry();
        if (geometry == null) return Optional.empty();
        // Every stored geometry has either WKB or a diagnostic. A missing join has neither.
        var error = Optional.ofNullable(rows.getString(geometry.errorColumn()));
        var wkb = rows.getBlob(column + 1);
        if (wkb == null && error.isEmpty()) return Optional.empty();
        var at = readOccurrence(cell.source()).orElseThrow();
        var crs = Optional.ofNullable(rows.getString(geometry.crsColumn()));
        var type = wkb == null ? Optional.<String>empty() : Optional.of(geometryType(wkb));
        return Optional.of(new GeometryCell(at.sourcePosition(), at.valuePath(), crs, type, error));
    }

    private static String geometryType(Blob wkb) throws SQLException {
        // The pinned DuckDB JDBC driver exposes GEOMETRY as a WKB blob. A preview
        // only needs its byte order and type, even without the Spatial extension.
        byte[] header = wkb.getBytes(1, 5);
        if (header.length != 5 || (header[0] != 0 && header[0] != 1)) {
            return "GEOMETRY";
        }
        int type = ByteBuffer.wrap(header, 1, 4)
                .order(header[0] == 1 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN).getInt();
        return switch (type % 1000) {
            case 1 -> "POINT";
            case 2 -> "LINESTRING";
            case 3 -> "POLYGON";
            case 4 -> "MULTIPOINT";
            case 5 -> "MULTILINESTRING";
            case 6 -> "MULTIPOLYGON";
            case 7 -> "GEOMETRYCOLLECTION";
            default -> "GEOMETRY";
        };
    }

    /** A state can carry a value, for example an unresolved reference key or an invalid lexeme. */
    public State state(int column) throws SQLException {
        requireRow();
        var cell = layout.get(column);
        String value = explicitState(cell);
        if (value != null) return State.valueOf(value);
        if (cell.geometry() != null && rows.getString(cell.geometry().errorColumn()) != null) return State.PROJECTION_ERROR;
        return rows.getObject(column + 1) == null ? State.NULL : State.VALUE;
    }

    /**
     * Returns a String, BigDecimal, Boolean, LocalDate, LocalTime, LocalDateTime, owned WKB byte array or TransferValue.
     * SQL null has no projected value. Inspect state and sourceValue for its cause and original data.
     */
    public Object getObject(int column) throws SQLException {
        requireRow();
        var kind = columns.get(column).kind();
        if (layout.get(column).geometry() != null) {
            var blob = rows.getBlob(column + 1);
            return blob == null ? null : blob.getBytes(1, Math.toIntExact(blob.length()));
        }
        if (kind == Kind.VALUE || kind == Kind.GEOMETRY) {
            var source = sourceValue(column);
            if (source.isPresent()) return source.get();
        }
        var text = rows.getString(column + 1);
        if (text == null) return null;
        return switch (kind) {
            case NUMBER -> new BigDecimal(text);
            case DATE -> LocalDate.parse(text);
            case TIME -> LocalTime.parse(text);
            case DATETIME -> LocalDateTime.parse(text.replace(' ', 'T'));
            case BOOLEAN -> rows.getBoolean(column + 1);
            default -> text;
        };
    }

    /** Full unabridged JDBC text, or null. Complex values have a summary here and are complete in sourceValue. */
    public String getString(int column) throws SQLException {
        requireRow();
        return rows.getString(java.util.Objects.checkIndex(column, columns.size()) + 1);
    }

    /** Exact number or null. */
    public BigDecimal getDecimal(int column) throws SQLException { return (BigDecimal) getObject(column); }
    /** Boolean or null. */
    public Boolean getBoolean(int column) throws SQLException { return (Boolean) getObject(column); }
    /** Calendar date or null. */
    public LocalDate getDate(int column) throws SQLException { return (LocalDate) getObject(column); }
    /** Local time without zone, or null for SQL NULL. */
    public LocalTime getTime(int column) throws SQLException { return (LocalTime) getObject(column); }
    /** Local date and time without zone, or null for SQL NULL. */
    public LocalDateTime getDateTime(int column) throws SQLException { return (LocalDateTime) getObject(column); }

    @Override public void close() throws SQLException {
        if (closed) return;
        closed = true;
        current = false;
        originals.clear();
        var source = lookup;
        var query = fields;
        try (connection; statement; rows; source; query) {
            // Close the optional lookup and the main result, retaining suppressed failures.
        }
    }
}
