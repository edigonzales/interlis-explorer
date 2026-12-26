package guru.interlis.explorer.projection;

import java.util.List;
import java.util.Objects;

/** Immutable snapshot of visible relations and function names for incomplete SQL. */
public record SqlCatalog(List<Table> sources, List<String> functions) {
    public SqlCatalog {
        sources = List.copyOf(sources);
        functions = List.copyOf(functions);
    }

    /** Column names retain catalog order and spelling. */
    public record Table(String catalog, String schema, String name, List<String> columns) {
        public Table {
            Objects.requireNonNull(catalog);
            Objects.requireNonNull(schema);
            Objects.requireNonNull(name);
            columns = List.copyOf(columns);
        }
    }

    /** Replace the half-open UTF-16 range [start, end) with text. */
    public record Suggestion(String text, String description, int start, int end) {}

    /** Completes a token at a UTF-16 offset without executing SQL. */
    public List<Suggestion> complete(String text, int caret) {
        return SqlCompletion.complete(this, text, caret);
    }
}
