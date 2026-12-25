package guru.interlis.dbeaver.result;

import guru.interlis.dbeaver.datasource.InterlisDataSource;
import guru.interlis.explorer.QueryCursor;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.model.DBPDataKind;
import org.jkiss.dbeaver.model.DBUtils;
import org.jkiss.dbeaver.model.data.DBDAttributeBinding;
import org.jkiss.dbeaver.model.data.DBDDataFilter;
import org.jkiss.dbeaver.model.data.DBDDataReceiver;
import org.jkiss.dbeaver.model.data.DBDDisplayFormat;
import org.jkiss.dbeaver.model.data.DBDValueHandler;
import org.jkiss.dbeaver.model.data.DBDValueHandlerConfigurable;
import org.jkiss.dbeaver.model.exec.DBCStatement;
import org.jkiss.dbeaver.model.exec.DBCExecutionSource;
import org.jkiss.dbeaver.model.exec.DBCSession;
import org.jkiss.dbeaver.model.exec.DBCStatistics;
import org.jkiss.dbeaver.model.impl.data.ProxyValueHandler;
import org.jkiss.dbeaver.model.impl.local.LocalResultSet;
import org.jkiss.dbeaver.model.impl.local.LocalResultSetColumn;
import org.jkiss.dbeaver.model.struct.DBSDataContainer;
import org.jkiss.dbeaver.model.struct.DBSTypedObject;
import org.jkiss.dbeaver.ui.controls.findandreplace.SearchQuickFilterInfo;

import java.sql.Types;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;

/** DBeaver reads the bounded snapshot; this container never executes or rewrites IQL. */
final class IqlResultData implements DBSDataContainer {
    private final IqlResult result;

    IqlResultData(IqlResult result) {
        this.result = result;
    }

    @Override public InterlisDataSource getDataSource() { return result.session(); }
    @Override public InterlisDataSource getParentObject() { return result.session(); }
    @Override public String getName() { return "IQL result"; }
    @Override public String getDescription() { return "Read-only IQL preview"; }
    @Override public boolean isPersisted() { return false; }
    @Override public String[] getSupportedFeatures() { return new String[] {FEATURE_DATA_SELECT}; }

    @Override
    public DBCStatistics readData(DBCExecutionSource source, DBCSession session, DBDDataReceiver receiver,
                                  DBDDataFilter filter, long firstRow, long maxRows, long flags, int fetchSize)
            throws DBException {
        if (filter != null && (filter.hasConditions() || filter.hasOrdering())) {
            throw new DBException("Use the local preview filter and column headings to filter and sort IQL results.");
        }
        var statistics = new DBCStatistics();
        try (var rows = new PreviewRows(session); receiver) {
            long offset = Math.max(0, firstRow);
            result.rows().stream().skip(offset).limit(maxRows > 0 ? maxRows : result.rows().size())
                    .forEach(rows::append);
            receiver.fetchStart(session, rows, offset, maxRows);
            DBDDataReceiver.fetchRowsWithStatistics(receiver, session, rows, statistics);
            receiver.fetchEnd(session, rows);
        }
        return statistics;
    }

    @Override
    public long countData(DBCExecutionSource source, DBCSession session, DBDDataFilter filter, long flags) {
        return result.rows().size();
    }

    Optional<QuerySelection> selection(Object[] values) {
        return rowIdentity(values).map(identity ->
                new QuerySelection(result.session(), identity.row.occurrence(), identity.row.cells(), identity));
    }

    boolean isMissing(Object[] values, int column) {
        return column >= 0 && column < result.columns().size() && rowIdentity(values)
                .map(identity -> identity.row.cells().get(column).state() == QueryCursor.State.MISSING)
                .orElse(false);
    }

    Optional<RowIdentity> rowIdentity(Object[] values) {
        int columnCount = result.columns().size();
        if (values.length <= columnCount || !(values[columnCount] instanceof RowIdentity identity)
                || identity.owner != this) return Optional.empty();
        return Optional.of(identity);
    }

    static boolean matches(Object[] values, List<DBDAttributeBinding> attributes, SearchQuickFilterInfo search,
                           DBDDisplayFormat format, boolean nativeNumbers) {
        for (var attribute : attributes) {
            if (attribute.getMetaAttribute() instanceof Column) {
                var value = values[attribute.getOrdinalPosition()];
                var text = attribute.getValueRenderer().getValueDisplayString(attribute.getAttribute(), value,
                        nativeNumbers && value instanceof Number ? DBDDisplayFormat.NATIVE : format);
                if (text != null && search.stringMatch(text)) return true;
            }
        }
        return false;
    }

    /** The native row carries this opaque token even when its visible cells are identical to another row's. */
    static final class RowIdentity {
        private final IqlResultData owner;
        private final IqlResult.Row row;

        private RowIdentity(IqlResultData owner, IqlResult.Row row) {
            this.owner = owner;
            this.row = row;
        }

        @Override public String toString() { return ""; }
    }

    /** A display-only value for a cell that has a state but no projected value. */
    private record StatePreview(String text) {}

    static final class IdentityColumn extends LocalResultSetColumn {
        IdentityColumn(PreviewRows rows, int index) {
            super(rows, index, "INTERLIS row identity", DBPDataKind.ANY);
        }
    }

    private final class PreviewRows extends LocalResultSet<DBCStatement> {
        private final IdentityHashMap<Object, String> previews = new IdentityHashMap<>();

        PreviewRows(DBCSession session) {
            super(session, null);
            int ordinal = 0;
            for (var column : result.columns()) {
                addColumn(new Column(this, ordinal++, column));
            }
            addColumn(new IdentityColumn(this, ordinal));
        }

        void append(IqlResult.Row row) {
            int count = row.cells().size();
            var values = new Object[count + 1];
            for (int i = 0; i < count; i++) {
                var cell = row.cells().get(i);
                var value = cell.value();
                values[i] = value == null && cell.preview() != null ? new StatePreview(cell.preview()) : value;
                if (value != null && cell.preview() != null) previews.put(value, cell.preview());
            }
            values[count] = new RowIdentity(IqlResultData.this, row);
            addRow(values);
        }
    }

    private static final class PreviewValueHandler extends ProxyValueHandler implements DBDValueHandlerConfigurable {
        private final IdentityHashMap<Object, String> previews;

        PreviewValueHandler(DBDValueHandler target, IdentityHashMap<Object, String> previews) {
            super(target);
            this.previews = previews;
        }

        @Override
        public String getValueDisplayString(DBSTypedObject attribute, Object value, DBDDisplayFormat format) {
            if (value instanceof StatePreview state) return state.text();
            var preview = format == DBDDisplayFormat.UI ? previews.get(value) : null;
            return preview != null ? preview : super.getValueDisplayString(attribute, value, format);
        }

        @Override
        public Comparator<Object> getComparator() {
            var comparator = target.getComparator();
            return (left, right) -> {
                var first = left instanceof StatePreview ? null : left;
                var second = right instanceof StatePreview ? null : right;
                if (comparator != null) return comparator.compare(first, second);
                if (first instanceof String firstText && second instanceof String secondText) {
                    return firstText.compareToIgnoreCase(secondText);
                }
                return DBUtils.compareDataValues(first, second);
            };
        }

        @Override
        public void refreshValueHandlerConfiguration(DBSTypedObject attribute) {
            if (target instanceof DBDValueHandlerConfigurable configurable) {
                configurable.refreshValueHandlerConfiguration(attribute);
            }
        }
    }

    static final class Column extends LocalResultSetColumn {
        private final PreviewRows rows;
        private final QueryCursor.Kind kind;

        Column(PreviewRows rows, int index, QueryCursor.Column column) {
            super(rows, index, column.label(), switch (column.kind()) {
                case TEXT, ENUMERATION, OBJECT -> DBPDataKind.STRING;
                case NUMBER -> DBPDataKind.NUMERIC;
                case BOOLEAN -> DBPDataKind.BOOLEAN;
                case DATE, TIME, DATETIME -> DBPDataKind.DATETIME;
                case GEOMETRY, VALUE -> DBPDataKind.OBJECT;
            });
            this.rows = rows;
            kind = column.kind();
        }

        void configureDisplay(DBDAttributeBinding binding) {
            binding.setTransformHandler(new PreviewValueHandler(binding.getValueHandler(), rows.previews));
        }

        @Override public String getTypeName() { return kind.name(); }
        @Override public int getTypeID() {
            return switch (kind) {
                case TEXT, ENUMERATION, OBJECT -> Types.VARCHAR;
                case NUMBER -> Types.DECIMAL;
                case BOOLEAN -> Types.BOOLEAN;
                case DATE -> Types.DATE;
                case TIME -> Types.TIME;
                case DATETIME -> Types.TIMESTAMP;
                case GEOMETRY, VALUE -> Types.OTHER;
            };
        }
    }
}
