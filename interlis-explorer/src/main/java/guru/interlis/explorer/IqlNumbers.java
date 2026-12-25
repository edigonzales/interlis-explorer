package guru.interlis.explorer;

import java.math.BigDecimal;

/** Plain spelling shared by stored values and parameters. Covers the XTF exponent and digit limits. */
final class IqlNumbers {
    private IqlNumbers() {}

    static String plain(BigDecimal value) {
        var normalized = value.stripTrailingZeros();
        if (Math.abs((long) normalized.scale()) + normalized.precision() > 65_536) {
            throw new ArithmeticException("Numeric expansion exceeds the IQL limit");
        }
        return normalized.toPlainString();
    }

    // Start from DuckDB's shortest round-trip spelling. Casting DOUBLE straight to
    // DECIMAL can introduce spurious digits even for an exact integer like 1e15.
    static String measurement(String expression) {
        return canonical("(" + expression + ")::VARCHAR::DECIMAL(38,18)");
    }

    static String canonical(String decimal) {
        return "rtrim(rtrim((" + decimal + ")::VARCHAR, '0'), '.')";
    }

    // StoreCodec writes BigDecimal.toString(). Move the point with string operations
    // so exponents never pass through DOUBLE or the narrower arithmetic DECIMAL.
    static String ordinate(String exact) {
        return """
                SELECT CASE WHEN n IS NULL THEN NULL WHEN trim(d, '0') = '' THEN '0'
                    WHEN abs(p) > 65536 THEN error('Numeric expansion exceeds the IQL limit')
                    ELSE sign || coalesce(nullif(ltrim(split_part(v, '.', 1), '0'), ''), '0')
                    || rtrim(rtrim('.' || split_part(v, '.', 2), '0'), '.') END AS ordinate
                FROM (
                    SELECT *, CASE WHEN p <= 0 THEN '0.' || repeat('0', -p) || d
                        WHEN p >= length(d) THEN d || repeat('0', p - length(d))
                        ELSE left(d, p) || '.' || substr(d, p+1) END AS v
                    FROM (
                        SELECT n, IF(starts_with(n, '-'), '-', '') AS sign,
                            replace(m, '.', '') AS d,
                            length(split_part(m, '.', 1)) + coalesce(nullif(split_part(n, 'E', 2), '')::BIGINT, 0) AS p
                        FROM (SELECT n, ltrim(split_part(n, 'E', 1), '-') AS m FROM (SELECT %s AS n))
                    )
                )
                """.formatted(exact);
    }

    // Evaluate each operand once. Singleton list lambdas act as local bindings
    // even inside an aggregate or a CASE branch, without a correlated subquery.
    static String calculate(String left, String right, IqlSyntax.Token operator) {
        String fail = "error('IQL decimal precision exceeded at " + operator.start() + "')";
        String magnitude = operator.is("*") ? product(fail) : quotient(fail);
        return """
                list_transform([{'x': replace((%s)::VARCHAR, '.', '')::HUGEINT,
                                 'y': replace((%s)::VARCHAR, '.', '')::HUGEINT}], lambda pair:
                  CASE WHEN pair.x IS NULL OR pair.y IS NULL %s THEN NULL ELSE
                    list_transform([{'a':abs(pair.x), 'b':abs(pair.y)}], lambda v:
                      list_transform([(%s)::VARCHAR], lambda digits:
                        CASE WHEN length(digits) > 38 THEN %s ELSE
                          CAST(IF((pair.x < 0) <> (pair.y < 0), '-', '') ||
                               regexp_replace(lpad(digits, greatest(19, length(digits))::INTEGER, '0'),
                                              '([0-9]{18})$', '.\\1') AS DECIMAL(38,18)) END)[1])[1]
                  END)[1]
                """.formatted(left, right, operator.is("/") ? "OR pair.y = 0" : "", magnitude, fail);
    }

    // Split at 10^18. All terms are non-negative, so an overflowing partial
    // product cannot contribute to a representable result.
    private static String product(String fail) {
        return """
                list_transform([1000000000000000000::HUGEINT], lambda scale:
                  CASE WHEN v.a // scale > (scale * scale * 100 - 1) // nullif(v.b, 0)
                       THEN %s ELSE
                       (v.a // scale) * v.b + (v.a %% scale) * (v.b // scale)
                         + ((v.a %% scale) * (v.b %% scale) + scale // 2) // scale END)[1]
                """.formatted(fail);
    }

    // Long division. For a large divisor b, multiplying the remainder by ten
    // could overflow. Determine each digit k by r >= ceil(k*b/10), then
    // subtract k*(b//10) before multiplying by ten.
    private static String quotient(String fail) {
        var digit = new StringBuilder("CASE");
        for (int k = 9; k > 0; k--) {
            digit.append(" WHEN acc.r >= ").append(k).append(" * (v.b // 10) + (")
                    .append(k).append(" * (v.b % 10) + 9) // 10 THEN ").append(k);
        }
        digit.append(" ELSE 0 END");
        return """
                CASE WHEN v.a // v.b >= 100000000000000000000::HUGEINT THEN %s ELSE
                  list_transform([list_reduce(
                    list_transform(range(18), lambda ignored: {'q':0::HUGEINT,'r':0::HUGEINT}),
                    lambda acc, unused: list_transform([%s], lambda k:
                        {'q':acc.q*10+k, 'r':(acc.r-k*(v.b//10))*10-k*(v.b%%10)})[1],
                    {'q':v.a//v.b,'r':v.a%%v.b})],
                    lambda answer: answer.q + IF(answer.r >= v.b - answer.r, 1, 0))[1] END
                """.formatted(fail, digit);
    }

    static String key(String expression) {
        return "iql_order_key(" + expression + ")";
    }
}
