package guru.interlis.explorer;

import guru.interlis.explorer.projection.ProjectionSchema;
import guru.interlis.explorer.projection.internal.StoreCodec;
import guru.interlis.explorer.projection.internal.QueryProjection;
import guru.interlis.explorer.projection.Projection.*;

import guru.interlis.execution.CancellationToken;
import guru.interlis.transfer.TransferPlan;
import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;

import java.util.List;
import java.sql.Connection;
import java.sql.SQLException;

/** Derives query rows from the same occurrences the canonical store encodes. */
final class StoreProjection extends QueryProjection<SQLException> implements AutoCloseable {
    private static final int PROJECTION_VERSION = 4;
    private final DuckDBAppender references;
    private final DuckDBAppender states;
    private final DuckDBAppender elements;
    private final DuckDBAppender geometries;
    private final DuckDBAppender scalars;
    private final DuckDBAppender associations;
    private final DuckDBAppender roles;

    /** Replace derived rows and indexes together, inside the same transaction as the backfill. */
    static void createSchema(Connection connection, boolean rebuild) throws SQLException {
        try (var statement = connection.createStatement()) {
            // Let DuckDB shred even small homogeneous geometry groups for indexed reads.
            statement.execute("SET geometry_minimum_shredding_size = 0");
            if (rebuild) {
                statement.execute("DELETE FROM projection_version");
                for (String table : List.of("association_role", "association", "scalar", "geometry", "reference",
                        "value_state", "collection_element")) {
                    statement.execute("DROP TABLE IF EXISTS " + table);
                }
            }
            // Canonical plain decimals sort by integer width and digits. Reverse both for negative
            // numbers, including the prefix case (-2.01 < -2). No casts, rounding or exponent parsing.
            statement.execute(ProjectionSchema.ORDER_KEY);
            // Averages use integer division at scale 18, rounded half away from zero.
            statement.execute(ProjectionSchema.MEAN);
            statement.execute(ProjectionSchema.REFERENCE);
            // Sparse exceptions also cover invalid values that have no typed projection at all.
            statement.execute(ProjectionSchema.STATE);
            statement.execute(ProjectionSchema.ELEMENT);
            // Avoid costly ZSTD reads through the R-tree for mixed groups. DuckDB can still
            // choose compression for the numeric coordinates and lists of shredded groups.
            statement.execute(ProjectionSchema.GEOMETRY);
            statement.execute(ProjectionSchema.SCALAR);
            statement.execute(ProjectionSchema.ASSOCIATION);
            statement.execute(ProjectionSchema.ROLE);
        }
    }

    static boolean prepared(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery(
                "SELECT max(version) FROM projection_version")) {
            result.next();
            int version = result.getInt(1);
            if (version > PROJECTION_VERSION) throw new SQLException("Unsupported projection version " + version);
            return version == PROJECTION_VERSION;
        }
    }

    /** DuckDB JDBC requires a SQL statement after disabling auto-commit to start the transaction for appender writes. */
    StoreProjection(Connection connection, TransferPlan plan, StoreCodec codec, CancellationToken cancellation)
            throws SQLException {
        super(plan, codec, cancellation);
        var duckdb = connection.unwrap(DuckDBConnection.class);
        references = duckdb.createAppender("reference");
        states = duckdb.createAppender("value_state");
        elements = duckdb.createAppender("collection_element");
        // DuckDB JDBC accepts WKB bytes directly for native GEOMETRY columns.
        geometries = duckdb.createAppender("geometry");
        scalars = duckdb.createAppender("scalar");
        associations = duckdb.createAppender("association");
        roles = duckdb.createAppender("association_role");
    }

    @Override protected void writeAssociation(long id, String type, long object, String path, String fields)
            throws SQLException {
        associations.beginRow().append(id).append(type).append(object).append(path).append(fields).endRow();
    }

    @Override protected void writeRole(long id, String slot, Long target, String path, String order,
                                       String key, boolean invalid, String malformed) throws SQLException {
        roles.beginRow().append(id).append(slot).append(target).append(path).append(order).append(key)
                .append(invalid).append(malformed).endRow();
    }

    @Override protected void writeGeometry(long object, String path, String crs, byte[] wkb, String error)
            throws SQLException {
        geometries.beginRow().append(object).append(path).append(crs).append(wkb).append(error).endRow();
    }

    @Override protected void scalar(Scalar row) throws SQLException {
        scalars.beginRow().append(row.objectPosition()).append(row.path()).append(row.text()).append(row.integer())
                .append(row.number()).append(row.bool()).append(row.date()).append(row.decimal()).append(row.plain())
                .append(row.time()).append(row.timestamp()).endRow();
    }

    @Override protected void reference(ReferenceRow row) throws SQLException {
        references.beginRow().append(row.sourcePosition()).append(row.position()).append(row.slot()).append(row.value())
                .append(row.targetKey()).append(row.stable()).append(row.targetBasket()).append(row.external())
                .appendNull().append(row.path()).endRow();
    }

    @Override protected void state(long object, String path, String state) throws SQLException {
        states.beginRow().append(object).append(path).append(state).endRow();
    }

    @Override protected void element(long object, String path, int index, String type) throws SQLException {
        elements.beginRow().append(object).append(path).append(index).append(type).endRow();
    }

    static void resolveReferences(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate(ProjectionSchema.RESOLVE_REFERENCES);
        }
    }

    static void finish(Connection connection, boolean spatial, CancellationToken cancellation) throws SQLException {
        cancellation.throwIfCancellationRequested();
        resolveReferences(connection);
        cancellation.throwIfCancellationRequested();
        try (var statement = connection.createStatement()) {
            statement.execute(ProjectionSchema.RESOLVE_ROLES);
            statement.execute("CREATE INDEX IF NOT EXISTS reference_target ON reference(target_position)");
            statement.execute("CREATE INDEX IF NOT EXISTS association_role_target ON association_role(target_position)");
            if (spatial) {
                statement.execute("CREATE INDEX IF NOT EXISTS geometry_rtree ON geometry USING RTREE (geom)");
            }
            statement.execute("INSERT INTO projection_version VALUES (" + PROJECTION_VERSION + ")");
        }
        cancellation.throwIfCancellationRequested();
    }

    void flush() throws SQLException {
        references.flush();
        states.flush();
        elements.flush();
        geometries.flush();
        scalars.flush();
        associations.flush();
        roles.flush();
    }

    @Override
    public void close() throws SQLException {
        try (references; states; elements; geometries; scalars; associations; roles) {
            // Release in reverse creation order and retain a suppressed close failure.
        }
    }
}
