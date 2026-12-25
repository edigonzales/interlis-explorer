package guru.interlis.explorer;

import guru.interlis.execution.CancellationToken;
import guru.interlis.transfer.TransferPlan;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Read-only, model-bound queries for one Native Store transfer plan. */
public final class Iql {
    private static final int MAX_QUERY_LENGTH = 32_768;
    private static final Set<String> CATALOG_AND_PATH_KEYWORDS = Set.of(
            "USING", "SHOW", "WITH", "COUNTS", "DESCRIBE", "PROFILE", "AT", "VIA",
            "ALL", "THIS", "FIRST", "LAST", "EMPTY", "UNKNOWN", "TRUE", "FALSE");

    private Iql() {}

    /**
     * DuckDB statement with its ordered, immutable JDBC parameters and preflight checks.
     * The preview statement adds a source position, value path, CRS and possible projection
     * diagnostic after the visible columns for each zero-based index in {@code geometryColumns}.
     * With {@code occurrenceColumns}, a source position and value path follow those columns.
     * The same JDBC parameters apply to both statements.
     */
    public record Compiled(String sql, List<Object> parameters, List<Check> checks,
                           String previewSql, List<Integer> geometryColumns, boolean occurrenceColumns) {
        public Compiled {
            parameters = List.copyOf(parameters);
            checks = List.copyOf(checks);
            geometryColumns = List.copyOf(geometryColumns);
        }

        /** Creates a preview statement with geometry metadata and no row occurrence. */
        public Compiled(String sql, List<Object> parameters, List<Check> checks,
                        String previewSql, List<Integer> geometryColumns) {
            this(sql, parameters, checks, previewSql, geometryColumns, false);
        }

        /** Creates a statement without additional preview columns. */
        public Compiled(String sql, List<Object> parameters, List<Check> checks) {
            this(sql, parameters, checks, sql, List.of());
        }
    }

    /** A scalar SQL check with immutable JDBC parameters. Its single text result is null on success. */
    public record Check(String sql, List<Object> parameters, int start, int end) {
        public Check {
            parameters = List.copyOf(parameters);
        }

        public Check(String sql, int start, int end) {
            this(sql, List.of(), start, end);
        }
    }

    /** Suggested text, description and replacement range in UTF-16 editor offsets. */
    public record Completion(String text, String description, int start, int end) {}

    public enum HighlightKind { KEYWORD, NUMBER, STRING }

    /** A lexical highlight with half-open UTF-16 offsets in the supplied text. */
    public record Highlight(HighlightKind kind, int start, int end) {}

    /**
     * Returns immutable highlights in source order for possibly incomplete text.
     * Comments are skipped. Inputs longer than the query limit return no highlights.
     */
    public static List<Highlight> highlights(String text) {
        Objects.requireNonNull(text);
        if (text.length() > MAX_QUERY_LENGTH) return List.of();
        var highlights = new ArrayList<Highlight>();
        boolean inListing = false;
        for (var token : IqlSyntax.scan(text, false)) {
            var kind = switch (token.kind()) {
                case STRING -> HighlightKind.STRING;
                case NUMBER -> HighlightKind.NUMBER;
                case WORD -> {
                    String word = token.text().toUpperCase(Locale.ROOT);
                    boolean keyword = IqlCompletion.KEYWORDS.contains(word) || CATALOG_AND_PATH_KEYWORDS.contains(word)
                            || inListing && IqlSyntax.Listing.KEYWORDS.contains(word);
                    inListing = word.equals("SHOW");
                    yield keyword ? HighlightKind.KEYWORD : null;
                }
                default -> null;
            };
            if (kind != null) highlights.add(new Highlight(kind, token.start(), token.end()));
        }
        return List.copyOf(highlights);
    }

    /** One replacement in the original query, using half-open UTF-16 offsets. Equal offsets insert text. */
    public record TextEdit(int start, int end, String replacement) implements java.io.Serializable {
        public TextEdit {
            if (start < 0 || end < start) throw new IllegalArgumentException("Invalid edit range");
            Objects.requireNonNull(replacement);
        }
    }

    /**
     * A proposed change for a host to offer as a whole. Edits are immutable, non-empty,
     * sorted by original offset and disjoint. Apply in reverse order to the unchanged input.
     */
    public record Correction(String title, List<TextEdit> edits) implements java.io.Serializable {
        public Correction {
            Objects.requireNonNull(title);
            edits = edits.stream().sorted(java.util.Comparator.comparingInt(TextEdit::start)).toList();
            if (edits.isEmpty()) throw new IllegalArgumentException("Missing edit");
            for (int i = 1; i < edits.size(); i++) {
                var previous = edits.get(i - 1);
                if (previous.end() > edits.get(i).start() || previous.start() == edits.get(i).start()) {
                    throw new IllegalArgumentException("Conflicting edits");
                }
            }
        }
    }

    /** Typed parameter for an enumeration. The dotted path omits the leading hash. */
    public record EnumValue(String path) {
        public EnumValue { Objects.requireNonNull(path); }
    }

    /** Stable machine-readable diagnostic categories. */
    public enum Code { SYNTAX, BINDING, PARAMETER, PRECISION, SPATIAL, LIMIT }

    /** Query diagnostic with a half-open UTF-16 source range. */
    public static final class QueryException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final Code code;
        private final int start;
        private final int end;
        private final List<Correction> corrections;

        public QueryException(String message, int start, int end) {
            this(Code.SYNTAX, message, start, end);
        }

        public QueryException(Code code, String message, int start, int end) {
            this(code, message, start, end, List.of());
        }

        QueryException(Code code, String message, int start, int end, List<Correction> corrections) {
            super(message);
            this.code = Objects.requireNonNull(code);
            this.start = start;
            this.end = end;
            this.corrections = List.copyOf(corrections);
        }

        public Code code() { return code; }
        public int start() { return start; }
        public int end() { return end; }

        /** Immutable alternatives in deterministic preference order. Empty if no local edit is suggested. */
        public List<Correction> corrections() { return corrections; }
    }

    /** Compiles the supplied text for this plan. The JDBC result is capped one row past the preview limit. */
    public static Compiled compile(TransferPlan plan, String text, int previewLimit) {
        return compile(plan, text, previewLimit, Map.of());
    }

    /** Binds named literal parameters without textual substitution. Keys omit the colon. */
    public static Compiled compile(TransferPlan plan, String text, int previewLimit, Map<String, ?> parameters) {
        return prepare(plan, text, previewLimit, parameters).compiled();
    }

    static IqlSql.Program prepare(TransferPlan plan, String text, int previewLimit, Map<String, ?> parameters) {
        return prepare(plan, text, previewLimit, parameters, CancellationToken.none());
    }

    static IqlSql.Program prepare(TransferPlan plan, String text, int previewLimit, Map<String, ?> parameters,
                                  CancellationToken cancellation) {
        Objects.requireNonNull(plan);
        Objects.requireNonNull(text);
        if (previewLimit < 1) throw new IllegalArgumentException("Preview limit must be positive");
        if (text.length() > MAX_QUERY_LENGTH) throw new QueryException(Code.LIMIT, "Query text is too long", MAX_QUERY_LENGTH, text.length());
        var syntax = IqlSyntax.parse(text, parameters);
        var model = new IqlModel(plan, syntax.context());
        try {
            if (syntax.context() != null) model.requireContext(syntax.context(), text);
            return switch (syntax.body()) {
                case IqlSyntax.Query query -> {
                    var catalog = query.catalog() == null ? null : new IqlCatalog(model, text, Integer.MAX_VALUE, cancellation)
                            .relation(query.catalog());
                    yield new IqlSql(model, new IqlBinder(model, query, text, catalog).bind()).compile(previewLimit);
                }
                case IqlSyntax.Catalog command -> IqlCatalogSql.compile(new IqlCatalog(model, text,
                        command.listing() == IqlSyntax.Listing.PROFILE ? Integer.MAX_VALUE : previewLimit, cancellation)
                        .relation(command), previewLimit);
            };
        } catch (QueryException problem) {
            if (problem.code() != Code.SYNTAX) throw problem;
            throw new QueryException(Code.BINDING, problem.getMessage(), problem.start(), problem.end(), problem.corrections());
        }
    }

    /** Computes immutable model-aware suggestions for an incomplete query without executing it. */
    public static List<Completion> complete(TransferPlan plan, String text, int caret) {
        return completions(Objects.requireNonNull(plan), text, caret);
    }

    /**
     * Computes immutable, model-independent suggestions for non-null, possibly incomplete IQL.
     * The caret is a UTF-16 offset in {@code text}. Inputs longer than the query limit return no suggestions.
     * @throws IllegalArgumentException if the caret is outside the text
     */
    public static List<Completion> complete(String text, int caret) {
        return completions(null, text, caret);
    }

    private static List<Completion> completions(TransferPlan plan, String text, int caret) {
        Objects.requireNonNull(text);
        if (caret < 0 || caret > text.length()) throw new IllegalArgumentException("Caret is outside query text");
        if (text.length() > MAX_QUERY_LENGTH) return List.of();
        return new IqlCompletion(plan, text, caret).suggestions();
    }
}
