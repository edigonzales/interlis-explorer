package guru.interlis.dbeaver.result;

import guru.interlis.dbeaver.datasource.InterlisDataSource;
import guru.interlis.explorer.ExplorerQueries.Occurrence;
import guru.interlis.explorer.QueryCursor;
import guru.interlis.explorer.QueryOptions;
import guru.interlis.transfer.TransferValue;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Detached, typed preview from one connection lifetime. */
public record IqlResult(InterlisDataSource session, List<QueryCursor.Column> columns, List<Row> rows,
                        boolean truncated) {
    public static final String MISSING_TOOLTIP = "Not present in the XTF file";
    // Match the Explorer's interactive preview limits.
    static final int ROW_LIMIT = 1_000;
    private static final int CELL_LIMIT = 2_048;
    private static final QueryOptions PREVIEW = new QueryOptions(ROW_LIMIT, 60, Map.of());

    public IqlResult {
        columns = List.copyOf(columns);
        rows = List.copyOf(rows);
    }

    public record Row(List<Cell> cells, Optional<Occurrence> occurrence) {
        public Row {
            cells = List.copyOf(cells);
        }
    }

    /** The nullable projected value is independent of the transfer state and cell occurrence. */
    public record Cell(Object value, QueryCursor.State state, Optional<Occurrence> occurrence, String preview) {
        public Cell {
            if (value instanceof byte[] bytes) value = bytes.clone();
        }

        @Override
        public Object value() {
            return value instanceof byte[] bytes ? bytes.clone() : value;
        }
    }

    public static IqlResult execute(InterlisDataSource source, String text, DBRProgressMonitor monitor)
            throws SQLException {
        return source.withSession(monitor, (session, cancellation) -> {
            var rows = new ArrayList<Row>();
            try (var cursor = session.store().query(text, PREVIEW, cancellation)) {
                monitor.subTask("Read IQL preview");
                while (cursor.next()) {
                    var cells = new ArrayList<Cell>(cursor.columns().size());
                    for (int column = 0; column < cursor.columns().size(); column++) {
                        cancellation.throwIfCancellationRequested();
                        var value = cursor.getObject(column);
                        var state = cursor.state(column);
                        String preview = switch (value) {
                            case byte[] bytes -> "Geometry (" + bytes.length + " WKB bytes)";
                            case TransferValue ignored -> abbreviate(cursor.getString(column));
                            case String string when string.length() > CELL_LIMIT -> abbreviate(string);
                            case null -> switch (state) {
                                case VALUE, NULL, MISSING -> null;
                                case UNDEFINED -> "Undefined";
                                case UNKNOWN -> "Unknown";
                                case INVALID -> "Invalid";
                                case UNRESOLVED -> "Unresolved";
                                case INCOMPATIBLE -> "Incompatible";
                                case PROJECTION_ERROR -> abbreviate("Projection error" + cursor.geometry(column)
                                        .flatMap(geometry -> geometry.projectionError())
                                        .map(detail -> ": " + detail).orElse(""));
                            };
                            default -> null;
                        };
                        cells.add(new Cell(value, state, cursor.occurrence(column), preview));
                    }
                    rows.add(new Row(cells, cursor.occurrence()));
                }
                return new IqlResult(source, cursor.columns(), rows, cursor.truncated());
            }
        });
    }

    private static String abbreviate(String text) {
        if (text == null || text.length() <= CELL_LIMIT) return text;
        int end = Character.isHighSurrogate(text.charAt(CELL_LIMIT - 1)) ? CELL_LIMIT - 1 : CELL_LIMIT;
        return text.substring(0, end) + "…";
    }
}
