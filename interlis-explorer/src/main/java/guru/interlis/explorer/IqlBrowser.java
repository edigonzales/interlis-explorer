package guru.interlis.explorer;

import guru.interlis.transfer.TransferPlan;
import java.util.Map;
import java.util.function.Consumer;

/** Internal browser protocol v1. Cursor metadata uses one-based column indices. */
public final class IqlBrowser {
    private IqlBrowser() {}

    private static String[] source(String key, IqlSql.Source s) {
        return new String[]{key, "" + s.positionColumn(), "" + s.pathColumn(), s.constantPath()};
    }

    /** Shell terminator outside literals and comments, including a trailing line comment. */
    public static boolean terminated(String text) {
        var tokens = IqlSyntax.scan(text, false, true);
        for (int i = tokens.size() - 2; i >= 0; i--) {
            var token = tokens.get(i);
            if (token.kind() == IqlSyntax.Kind.COMMENT) {
                if (!token.closed() && text.startsWith("/*", token.start())) return false;
                continue;
            }
            return token.kind() == IqlSyntax.Kind.SYMBOL && token.text().equals(";");
        }
        return false;
    }

    /** Emit parameterized statements and their cursor descriptors in execution order. */
    public static void prepare(TransferPlan plan, String text, Consumer<String[]> out) {
        prepare(plan, text, Map.of(), out);
    }

    /** Bind the same typed named parameters as the JVM cursor. */
    public static void prepare(TransferPlan plan, String text, Map<String, ?> parameters, Consumer<String[]> out) {
        var p = Iql.prepare(plan, text, Integer.MAX_VALUE, parameters);
        out.accept(new String[]{"version", "1"});
        for (var check : p.compiled().checks()) {
            out.accept(new String[]{"check", check.sql(), "" + check.start(), "" + check.end()});
            for (var v : check.parameters()) parameter(out, v);
        }
        out.accept(new String[]{"query", p.cursorSql()});
        for (var v : p.compiled().parameters()) parameter(out, v);
        for (var token : p.decimalOperands()) {
            out.accept(new String[]{"decimal", "" + token.start(), "" + token.end()});
        }
        if (p.occurrence() != null) out.accept(source("row", p.occurrence()));
        for (var column : p.columns()) {
            out.accept(new String[]{"column", column.kind().name(), "" + column.stateColumn()});
            if (column.geometry() != null) {
                out.accept(new String[]{"geometry", "" + column.geometry().crsColumn(),
                        "" + column.geometry().errorColumn()});
            }
            if (column.source() != null) out.accept(source("cell", column.source()));
        }
    }

    private static void parameter(Consumer<String[]> out, Object v) {
        out.accept(new String[]{"parameter", v instanceof Boolean ? "boolean" :
                v instanceof Number ? "number" : "text", v.toString()});
    }
}
