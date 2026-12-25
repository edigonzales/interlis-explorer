package guru.interlis.explorer;

import guru.interlis.execution.CancellationToken;
import guru.interlis.model.CollectionType;
import guru.interlis.model.CoordinateType;
import guru.interlis.model.DomainReferenceType;
import guru.interlis.model.DomainSymbol;
import guru.interlis.model.FormattedType;
import guru.interlis.model.GeometryType;
import guru.interlis.model.SymbolId;
import guru.interlis.model.SymbolKind;
import guru.interlis.model.SymbolRef;
import guru.interlis.model.TypeRef;
import guru.interlis.transfer.AttributeSlot;
import guru.interlis.transfer.ObjectDescriptor;
import guru.interlis.transfer.RoleSlot;
import guru.interlis.transfer.TransferEvent.StartBasket;
import guru.interlis.transfer.TransferGeometry;
import guru.interlis.transfer.TransferIdentity.BasketId;
import guru.interlis.transfer.TransferIdentity.TransferId;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferValue.*;
import guru.interlis.transfer.TransferValue;
import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAccessor;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Derives query rows from the same occurrences the canonical store encodes. */
final class StoreProjection implements AutoCloseable {
    private static final int PROJECTION_VERSION = 4;
    private static final String RESOLVE_REFERENCES = """
            UPDATE reference SET target_position = resolved.target_position
            FROM (
                SELECT r.source_position, r.position, min(t.position) AS target_position
                FROM reference r
                JOIN object s ON s.position = r.source_position
                JOIN (
                    SELECT position, basket_position, true AS stable, oid AS object_key FROM object WHERE oid IS NOT NULL
                    UNION ALL
                    SELECT position, basket_position, false AS stable, tid AS object_key FROM object WHERE tid IS NOT NULL
                ) t ON r.stable = t.stable AND r.target_key = t.object_key
                JOIN basket b ON b.position = t.basket_position
                WHERE (r.external OR t.basket_position = s.basket_position)
                  AND (r.target_basket IS NULL OR r.target_basket = b.bid)
                GROUP BY r.source_position, r.position
                HAVING count(*) = 1
            ) resolved
            WHERE reference.source_position = resolved.source_position AND reference.position = resolved.position
            """;

    private final TransferPlan plan;
    private final StoreCodec codec;
    private final CancellationToken cancellation;
    private final DuckDBAppender references;
    private final DuckDBAppender states;
    private final DuckDBAppender elements;
    private final DuckDBAppender geometries;
    private final DuckDBAppender scalars;
    private final DuckDBAppender associations;
    private final DuckDBAppender roles;
    private final Map<SymbolRef, AttributeSlot> attributes = new HashMap<>();
    private final Map<SymbolId, SymbolId> domains = new HashMap<>();
    private long associationId;
    private int referencePosition;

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
            statement.execute("""
                    CREATE MACRO IF NOT EXISTS iql_order_key(x) AS
                        CASE WHEN x IS NULL THEN NULL
                            WHEN starts_with(x::VARCHAR, '-') THEN
                                '0' || lpad((99999-length(split_part(x::VARCHAR, '.', 1)))::VARCHAR, 5, '0')
                                || translate(x::VARCHAR, '0123456789', '9876543210') || ':'
                            ELSE '1' || lpad(length(split_part(x::VARCHAR, '.', 1))::VARCHAR, 5, '0') || x::VARCHAR
                        END
                    """);
            // Averages use integer division at scale 18, rounded half away from zero.
            statement.execute("""
                    CREATE MACRO IF NOT EXISTS iql_mean(total, n) AS
                      CASE WHEN n > 0 THEN
                        (CASE WHEN total < 0 THEN -1 ELSE 1 END) *
                        CAST(regexp_replace(lpad(CAST(
                          (abs(replace(total::VARCHAR, '.', '')::HUGEINT) + n // 2) // n AS VARCHAR),
                          greatest(19, length(CAST(
                          (abs(replace(total::VARCHAR, '.', '')::HUGEINT) + n // 2) // n AS VARCHAR)))::INTEGER, '0'),
                          '([0-9]{18})$', '.\\1') AS DECIMAL(38,18))
                      END
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS reference (
                        source_position BIGINT NOT NULL, position INTEGER NOT NULL,
                        slot VARCHAR NOT NULL, value JSON NOT NULL, target_key VARCHAR NOT NULL,
                        stable BOOLEAN NOT NULL, target_basket VARCHAR, external BOOLEAN NOT NULL,
                        target_position BIGINT, value_path VARCHAR NOT NULL, PRIMARY KEY (source_position, position)
                    )
                    """);
            // Sparse exceptions also cover invalid values that have no typed projection at all.
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS value_state (
                        source_position BIGINT NOT NULL, value_path VARCHAR NOT NULL, state VARCHAR NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS collection_element (
                        source_position BIGINT NOT NULL, collection_path VARCHAR NOT NULL,
                        element_index INTEGER NOT NULL, type_name VARCHAR
                    )
                    """);
            // Avoid costly ZSTD reads through the R-tree for mixed groups. DuckDB can still
            // choose compression for the numeric coordinates and lists of shredded groups.
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS geometry (
                        source_position BIGINT NOT NULL, value_path VARCHAR NOT NULL,
                        crs VARCHAR, geom GEOMETRY USING COMPRESSION DICT_FSST, projection_error VARCHAR,
                        CHECK ((geom IS NOT NULL) = (projection_error IS NULL))
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS scalar (
                        source_position BIGINT NOT NULL, value_path VARCHAR NOT NULL, text_value VARCHAR,
                        integer_value BIGINT, number_text VARCHAR, boolean_value BOOLEAN, date_value DATE,
                        decimal_value DECIMAL(38, 18), number_plain VARCHAR, time_value TIME, datetime_value TIMESTAMP
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS association (
                        id BIGINT PRIMARY KEY, type_name VARCHAR NOT NULL, source_position BIGINT NOT NULL,
                        value_path VARCHAR NOT NULL, fields JSON NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS association_role (
                        association_id BIGINT NOT NULL, slot VARCHAR NOT NULL, target_position BIGINT,
                        reference_path VARCHAR, order_position VARCHAR, supplied_key VARCHAR, invalid BOOLEAN NOT NULL,
                        malformed JSON
                    )
                    """);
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
        this.plan = plan;
        this.codec = codec;
        this.cancellation = cancellation;
        for (var object : plan.objects()) {
            for (var slot : object.slots()) {
                if (slot instanceof AttributeSlot attribute) {
                    attributes.put(attribute.symbol(), attribute);
                }
            }
        }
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

    void startBasket(StartBasket basket) {
        domains.clear();
        var topics = new ArrayList<>(basket.additionalTopics());
        topics.addFirst(basket.topic());
        for (var topic : topics) {
            for (var binding : plan.topic(topic).orElseThrow().genericBindings()) {
                if (binding.alternatives().size() == 1) {
                    domains.put(binding.genericDomain(), binding.alternatives().getFirst());
                }
            }
        }
        for (var binding : basket.domainBindings()) {
            domains.put(binding.generic().symbol(), binding.concrete().symbol());
        }
    }

    void project(long objectPosition, Structured data) throws SQLException {
        referencePosition = 0;
        var type = plan.object(data.type()).orElseThrow();
        if (type.kind() == SymbolKind.ASSOCIATION) {
            association(objectPosition, "", type, data, null, null);
        }
        structure(objectPosition, "", type, data);
    }

    private void structure(long object, String path, ObjectDescriptor type, Structured value) throws SQLException {
        for (var field : value.values().entrySet()) {
            String slot = codec.slotName(field.getKey());
            String fieldPath = path + '/' + slot;
            if (type.kind() != SymbolKind.ASSOCIATION) {
                var symbol = plan.symbol(field.getKey()).known().orElseThrow();
                if (symbol.kind() == SymbolKind.ROLE) {
                    embeddedAssociation(object, fieldPath, field.getKey(), field.getValue());
                }
            }
            var attribute = attributes.get(field.getKey());
            visit(object, fieldPath, slot, attribute == null ? null : attribute.declaredType(), field.getValue());
        }
    }

    private void visit(long object, String path, String slot, TypeRef type, TransferValue value) throws SQLException {
        cancellation.throwIfCancellationRequested();
        if (value instanceof Undefined || value instanceof Malformed
                || value instanceof Reference ref && ref.invalidOrderPosition().isPresent()) {
            states.beginRow().append(object).append(path)
                    .append(value instanceof Undefined ? "UNDEFINED" : "INVALID").endRow();
        }
        switch (value) {
            case Structured data -> structure(object, path, plan.object(data.type()).orElseThrow(), data);
            case Repeated list -> {
                TypeRef element = elementType(type);
                for (int index = 0; index < list.values().size(); index++) {
                    var item = list.values().get(index);
                    elements.beginRow().append(object).append(path).append(index)
                            .append(item instanceof Structured data ? codec.objectName(data.type()) : null).endRow();
                    visit(object, path + '/' + index, slot, element, item);
                }
            }
            case Reference reference -> references.beginRow().append(object).append(++referencePosition)
                    .append(slot).append(StoreCodec.reference(reference).toString()).append(reference.target().value())
                    .append(!(reference.target() instanceof TransferId))
                    .append(reference.targetBasket().map(BasketId::value).orElse(null)).append(reference.external())
                    .appendNull().append(path).endRow();
            case InvalidGeometry ignored -> geometries.beginRow().append(object).append(path)
                    .appendNull().appendNull().append("Malformed geometry").endRow();
            case TransferGeometry geometry -> geometry(object, path, type, geometry);
            case Text text -> scalar(object, path, text.value(), null, null, null, temporal(type, text.value()), null);
            case Enumeration enumeration -> scalar(object, path, String.join(".", enumeration.path()),
                    null, null, null, null, null);
            case Oid oid -> scalar(object, path, oid.lexeme(), null, null, null, null, null);
            case NumberValue number -> scalar(object, path, null, integral(number), number.exactValue().toString(),
                    null, null, decimal(number.exactValue()));
            case BooleanValue bool -> scalar(object, path, null, null, null, bool.value(), null, null);
            default -> {}
        }
    }

    private void embeddedAssociation(long object, String path, SymbolRef slot, TransferValue value) throws SQLException {
        var declaration = plan.symbol(slot).known().orElseThrow();
        var declared = plan.object(new SymbolRef(plan.snapshotId(), declaration.owner().orElseThrow())).orElseThrow();
        if (value instanceof Structured data) {
            var actual = plan.object(data.type()).orElseThrow();
            if (actual.kind() == SymbolKind.ASSOCIATION) {
                association(object, path, actual, data, plan.embeddedAssociation(actual.symbol()).orElseThrow().owner(), null);
            }
        } else if (value instanceof Reference || value instanceof InvalidReference) {
            association(object, path, declared, null, plan.embeddedAssociation(declared.symbol()).orElseThrow().owner(), value);
        } else if (value instanceof Repeated repeated) {
            for (int index = 0; index < repeated.values().size(); index++) {
                embeddedAssociation(object, path + '/' + index, slot, repeated.values().get(index));
            }
        }
    }

    private void association(long object, String path, ObjectDescriptor type, Structured data,
                             RoleSlot embeddedOwner, TransferValue bareReference) throws SQLException {
        long id = ++associationId;
        String fields = data == null ? "{}" : codec.fields(data).toString();
        associations.beginRow().append(id).append(type.name().declared().toString()).append(object)
                .append(path).append(fields).endRow();
        var ends = roles(type);
        for (var end : ends) {
            String slot = codec.slotName(end.symbol());
            if (end.equals(embeddedOwner)) {
                role(id, slot, object, null, null);
            } else if (bareReference != null) {
                role(id, slot, null, path, bareReference);
            } else if (data != null) {
                String fieldPath = path + '/' + slot;
                addExplicitRoles(id, slot, fieldPath, data.value(end.symbol()).orElse(null));
            }
        }
    }

    private void addExplicitRoles(long association, String slot, String path, TransferValue value) throws SQLException {
        if (value instanceof Reference || value instanceof InvalidReference) {
            role(association, slot, null, path, value);
        } else if (value instanceof Repeated repeated) {
            for (int index = 0; index < repeated.values().size(); index++) {
                addExplicitRoles(association, slot, path + '/' + index, repeated.values().get(index));
            }
        }
    }

    private static List<RoleSlot> roles(ObjectDescriptor association) {
        return association.slots().stream().filter(RoleSlot.class::isInstance).map(RoleSlot.class::cast).toList();
    }

    private void role(long id, String slot, Long implicitTarget, String referencePath, TransferValue value)
            throws SQLException {
        Reference ref = value instanceof Reference r ? r : null;
        roles.beginRow().append(id).append(slot).append(implicitTarget).append(referencePath)
                .append(ref == null ? null : ref.orderPosition().map(Object::toString).orElse(null))
                .append(ref == null ? null : ref.target().value())
                .append(value instanceof Malformed || ref != null && ref.invalidOrderPosition().isPresent())
                .append(value instanceof InvalidReference ? codec.value(value).toString() : null).endRow();
    }

    private void scalar(long object, String path, String text, Long integer, String number, Boolean bool,
                        TemporalAccessor temporal, BigDecimal decimal) throws SQLException {
        scalars.beginRow().append(object).append(path).append(text).append(integer).append(number)
                .append(bool).append(temporal instanceof LocalDate day ? day : null).append(decimal)
                .append(number == null ? null : IqlNumbers.plain(new BigDecimal(number)))
                .append(temporal instanceof LocalTime time ? time : null)
                .append(temporal instanceof LocalDateTime stamp ? stamp : null).endRow();
    }

    private static BigDecimal decimal(BigDecimal exact) {
        var normalized = exact.stripTrailingZeros();
        if (normalized.scale() > 18 || (long) normalized.precision() - normalized.scale() > 20) {
            return null;
        }
        return normalized.setScale(18);
    }

    private static Long integral(NumberValue number) {
        try {
            return number.exactValue().longValueExact();
        } catch (ArithmeticException ignored) {
            return null;
        }
    }

    private TemporalAccessor temporal(TypeRef type, String value) {
        var descriptor = type == null ? null : plan.type(type).known().orElse(null);
        if (descriptor instanceof DomainReferenceType reference) {
            var domain = domain(reference.targetDomain());
            return domain == null ? null : temporal(ref(domain.typeId()), value);
        }
        if (!(descriptor instanceof FormattedType formatted) || formatted.predefined().isEmpty()) return null;
        var kind = formatted.predefined().get();
        if (value.length() > 23) return null;
        boolean variableWidth = formatted.origin() instanceof guru.interlis.model.Origin.PredefinedOrigin origin
                && origin.language() == guru.interlis.model.LanguageVersion.ILI23;
        if (variableWidth && !VARIABLE_WIDTH.matcher(value).matches()) return null;
        try {
            return switch (kind) {
                case DATE -> LocalDate.parse(value, variableWidth ? DATE23 : DATE24);
                case TIMEOFDAY -> LocalTime.parse(value, variableWidth ? TIME23 : TIME24);
                case DATETIME -> LocalDateTime.parse(value, variableWidth ? STAMP23 : STAMP24);
            };
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

    // Single-letter DateTimeFormatter fields also accept excess leading zeros.
    private static final java.util.regex.Pattern VARIABLE_WIDTH = java.util.regex.Pattern.compile(
            "(?:[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}T?)?(?:[0-9]{2}:[0-9]{1,2}:[0-9]{1,2}(?:\\.[0-9]{1,3})?)?");
    private static final DateTimeFormatter DATE23 = layout("uuuu-M-d", false);
    private static final DateTimeFormatter DATE24 = layout("uuuu-MM-dd", false);
    private static final DateTimeFormatter TIME23 = layout("HH:m:s", true);
    private static final DateTimeFormatter TIME24 = layout("HH:mm:ss", true);
    private static final DateTimeFormatter STAMP23 = layout("uuuu-M-d'T'HH:m:s", true);
    private static final DateTimeFormatter STAMP24 = layout("uuuu-MM-dd'T'HH:mm:ss", true);

    private static DateTimeFormatter layout(String pattern, boolean time) {
        var builder = new java.time.format.DateTimeFormatterBuilder().appendPattern(pattern);
        if (time) builder.optionalStart().appendFraction(java.time.temporal.ChronoField.NANO_OF_SECOND, 1, 3, true).optionalEnd();
        return builder.toFormatter(java.util.Locale.ROOT).withResolverStyle(java.time.format.ResolverStyle.STRICT);
    }

    private TypeRef elementType(TypeRef type) {
        var descriptor = type == null ? null : plan.type(type).known().orElse(null);
        if (descriptor instanceof DomainReferenceType reference) {
            var domain = domain(reference.targetDomain());
            return domain == null ? null : elementType(ref(domain.typeId()));
        }
        return descriptor instanceof CollectionType collection ? ref(collection.elementType()) : type;
    }

    private void geometry(long object, String path, TypeRef type, TransferGeometry value) throws SQLException {
        var coordinates = coordinates(type, null);
        byte[] wkb = null;
        String failure = null;
        try {
            wkb = GeometryProjection.encode(value, coordinates.tolerance());
        } catch (IllegalArgumentException exception) {
            failure = java.util.Objects.requireNonNullElse(exception.getMessage(), "Geometry projection failed");
        }
        geometries.beginRow().append(object).append(path).append(coordinates.crs())
                .append(wkb).append(failure).endRow();
    }

    private record Coordinates(String crs, double tolerance) {}

    private Coordinates coordinates(TypeRef type, String crs) {
        var descriptor = type == null ? null : plan.type(type).known().orElse(null);
        if (descriptor instanceof DomainReferenceType reference) {
            return coordinates(domain(reference.targetDomain()), crs);
        }
        if (descriptor instanceof GeometryType geometry && geometry.vertexDomain().isPresent()) {
            return coordinates(domain(geometry.vertexDomain().orElseThrow()), crs);
        }
        if (descriptor instanceof CoordinateType coordinate) {
            String resolved = crs == null ? normalizedCrs(coordinate.referenceSystem().orElse(null)) : crs;
            double tolerance = coordinate.axes().getFirst().minimum().map(bound -> {
                var precision = bound.precision();
                int places = precision.fractionalDigits() - precision.exponent();
                return places <= 0 ? 0.5 : Math.pow(10, -places);
            }).orElse(0.001);
            return new Coordinates(resolved, tolerance);
        }
        return new Coordinates(crs, 0.001);
    }

    private Coordinates coordinates(DomainSymbol domain, String crs) {
        if (domain == null) {
            return new Coordinates(crs, 0.001);
        }
        String effectiveCrs = crs;
        if (effectiveCrs == null) {
            for (var candidate = domain; candidate != null && effectiveCrs == null;
                 candidate = candidate.baseDomain().map(this::domain).orElse(null)) {
                var meta = candidate.header().metaAttributes().values().get("CRS");
                if (meta != null) {
                    effectiveCrs = normalizedCrs(meta.text());
                }
            }
        }
        return coordinates(ref(domain.typeId()), effectiveCrs);
    }

    private static String normalizedCrs(String value) {
        if (value == null) {
            return null;
        }
        String crs = value.strip().toUpperCase(java.util.Locale.ROOT);
        return crs.matches("EPSG:[0-9]+") ? crs : null;
    }

    private DomainSymbol domain(SymbolId id) {
        return plan.symbol(new SymbolRef(plan.snapshotId(), domains.getOrDefault(id, id)))
                .known().orElse(null) instanceof DomainSymbol domain ? domain : null;
    }

    private TypeRef ref(guru.interlis.model.TypeId id) {
        return new TypeRef(plan.snapshotId(), id);
    }

    static void resolveReferences(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.executeUpdate(RESOLVE_REFERENCES);
        }
    }

    static void finish(Connection connection, boolean spatial, CancellationToken cancellation) throws SQLException {
        cancellation.throwIfCancellationRequested();
        resolveReferences(connection);
        cancellation.throwIfCancellationRequested();
        try (var statement = connection.createStatement()) {
            statement.execute("""
                    UPDATE association_role AS ar SET target_position = r.target_position
                    FROM association a, reference r
                    WHERE a.id = ar.association_id AND a.source_position = r.source_position
                      AND ar.reference_path = r.value_path
                    """);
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
