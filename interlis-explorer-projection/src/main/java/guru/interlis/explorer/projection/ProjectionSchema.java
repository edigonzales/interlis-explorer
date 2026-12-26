package guru.interlis.explorer.projection;

import java.util.List;

/** Physical schema shared by JDBC and the portable five-table import. */
public final class ProjectionSchema {
    private ProjectionSchema() {}

    public static final String TRANSFER = """
            CREATE TABLE IF NOT EXISTS transfer (
                singleton BOOLEAN PRIMARY KEY CHECK (singleton), metadata JSON NOT NULL
            )
            """;
    public static final String BASKET = """
            CREATE TABLE IF NOT EXISTS basket (
                position BIGINT PRIMARY KEY, bid VARCHAR NOT NULL UNIQUE, metadata JSON NOT NULL
            )
            """;
    public static final String OBJECT = """
            CREATE TABLE IF NOT EXISTS object (
                position BIGINT PRIMARY KEY, basket_position BIGINT NOT NULL,
                type_name VARCHAR NOT NULL, tid VARCHAR, oid VARCHAR, identity JSON NOT NULL,
                consistency VARCHAR NOT NULL, fields JSON USING COMPRESSION zstd NOT NULL
            )
            """;
    public static final String SCALAR = """
            CREATE TABLE IF NOT EXISTS scalar (
                source_position BIGINT NOT NULL, value_path VARCHAR NOT NULL, text_value VARCHAR,
                integer_value BIGINT, number_text VARCHAR, boolean_value BOOLEAN, date_value DATE,
                decimal_value DECIMAL(38, 18), number_plain VARCHAR, time_value TIME, datetime_value TIMESTAMP
            )
            """;
    public static final String REFERENCE = """
            CREATE TABLE IF NOT EXISTS reference (
                source_position BIGINT NOT NULL, position INTEGER NOT NULL,
                slot VARCHAR NOT NULL, value JSON NOT NULL, target_key VARCHAR NOT NULL,
                stable BOOLEAN NOT NULL, target_basket VARCHAR, external BOOLEAN NOT NULL,
                target_position BIGINT, value_path VARCHAR NOT NULL, PRIMARY KEY (source_position, position)
            )
            """;

    public static final String RESOLVE_REFERENCES = """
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

    /** Completion before the first database catalog refresh. Functions come from the host. */
    public static SqlCatalog catalog(List<String> functions) {
        return new SqlCatalog(List.of(
                new SqlCatalog.Table("", "main", "transfer", List.of(
                        "singleton", "metadata")),
                new SqlCatalog.Table("", "main", "basket", List.of(
                        "position", "bid", "metadata")),
                new SqlCatalog.Table("", "main", "object", List.of(
                        "position", "basket_position", "type_name", "tid", "oid",
                        "identity", "consistency", "fields")),
                new SqlCatalog.Table("", "main", "scalar", List.of(
                        "source_position", "value_path", "text_value", "integer_value", "number_text",
                        "boolean_value", "date_value", "decimal_value", "number_plain", "time_value",
                        "datetime_value")),
                new SqlCatalog.Table("", "main", "reference", List.of(
                        "source_position", "position", "slot", "value", "target_key",
                        "stable", "target_basket", "external", "target_position", "value_path"))), functions);
    }
    public static final String ORDER_KEY = """
                    CREATE MACRO IF NOT EXISTS iql_order_key(x) AS
                        CASE WHEN x IS NULL THEN NULL
                            WHEN starts_with(x::VARCHAR, '-') THEN
                                '0' || lpad((99999-length(split_part(x::VARCHAR, '.', 1)))::VARCHAR, 5, '0')
                                || translate(x::VARCHAR, '0123456789', '9876543210') || ':'
                            ELSE '1' || lpad(length(split_part(x::VARCHAR, '.', 1))::VARCHAR, 5, '0') || x::VARCHAR
                        END
                    """;
    public static final String MEAN = """
                    CREATE MACRO IF NOT EXISTS iql_mean(total, n) AS
                      CASE WHEN n > 0 THEN
                        (CASE WHEN total < 0 THEN -1 ELSE 1 END) *
                        CAST(regexp_replace(lpad(CAST(
                          (abs(replace(total::VARCHAR, '.', '')::HUGEINT) + n // 2) // n AS VARCHAR),
                          greatest(19, length(CAST(
                          (abs(replace(total::VARCHAR, '.', '')::HUGEINT) + n // 2) // n AS VARCHAR)))::INTEGER, '0'),
                          '([0-9]{18})$', '.\\1') AS DECIMAL(38,18))
                      END
                    """;
    public static final String STATE = """
                    CREATE TABLE IF NOT EXISTS value_state (
                        source_position BIGINT NOT NULL, value_path VARCHAR NOT NULL, state VARCHAR NOT NULL
                    )
                    """;
    public static final String ELEMENT = """
                    CREATE TABLE IF NOT EXISTS collection_element (
                        source_position BIGINT NOT NULL, collection_path VARCHAR NOT NULL,
                        element_index INTEGER NOT NULL, type_name VARCHAR
                    )
                    """;
    public static final String GEOMETRY = """
                    CREATE TABLE IF NOT EXISTS geometry (
                        source_position BIGINT NOT NULL, value_path VARCHAR NOT NULL,
                        crs VARCHAR, geom GEOMETRY USING COMPRESSION DICT_FSST, projection_error VARCHAR,
                        CHECK ((geom IS NOT NULL) = (projection_error IS NULL))
                    )
                    """;
    public static final String ASSOCIATION = """
                    CREATE TABLE IF NOT EXISTS association (
                        id BIGINT PRIMARY KEY, type_name VARCHAR NOT NULL, source_position BIGINT NOT NULL,
                        value_path VARCHAR NOT NULL, fields JSON NOT NULL
                    )
                    """;
    public static final String ROLE = """
                    CREATE TABLE IF NOT EXISTS association_role (
                        association_id BIGINT NOT NULL, slot VARCHAR NOT NULL, target_position BIGINT,
                        reference_path VARCHAR, order_position VARCHAR, supplied_key VARCHAR, invalid BOOLEAN NOT NULL,
                        malformed JSON
                    )
                    """;
    public static final String RESOLVE_ROLES = """
                    UPDATE association_role AS ar SET target_position = r.target_position
                    FROM association a, reference r
                    WHERE a.id = ar.association_id AND a.source_position = r.source_position
                      AND ar.reference_path = r.value_path
                    """;
}
