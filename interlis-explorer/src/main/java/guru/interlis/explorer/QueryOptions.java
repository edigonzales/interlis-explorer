package guru.interlis.explorer;

import java.util.Map;

/**
 * Immutable IQL execution settings. The positive row limit is separate from IQL LIMIT.
 * A zero per-statement timeout disables the JDBC timeout. Parameter keys omit the colon.
 * Values are non-null strings, booleans, LocalDate, LocalTime, LocalDateTime, byte/short/int/long wrappers, BigInteger,
 * BigDecimal or Iql.EnumValue.
 */
public record QueryOptions(int maxRows, int timeoutSeconds, Map<String, ?> parameters) {
    public QueryOptions {
        if (maxRows < 1 || timeoutSeconds < 0) throw new IllegalArgumentException("Invalid query limits");
        parameters = Map.copyOf(parameters);
    }

    /** Uses the largest IQL row limit, 60 seconds per statement and no parameters. */
    public static QueryOptions defaults() {
        return new QueryOptions(Integer.MAX_VALUE, 60, Map.of());
    }

    public QueryOptions withParameters(Map<String, ?> values) {
        return new QueryOptions(maxRows, timeoutSeconds, values);
    }
}
