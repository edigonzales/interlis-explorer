package guru.interlis.explorer;

import guru.interlis.compiler.CompilationOutcome;
import guru.interlis.compiler.CompilationRequest;
import guru.interlis.compiler.CompilerEngines;
import guru.interlis.compiler.CompilerOptions;
import guru.interlis.compiler.ModelSelector;
import guru.interlis.compiler.SourceSet;
import guru.interlis.execution.CancellationToken;
import guru.interlis.source.SourceId;
import guru.interlis.source.SourceRevision;
import guru.interlis.source.SourceText;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferPlanner;
import guru.interlis.transfer.TransferPlanningResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IqlSyntaxCompletionTest {
    private static IqlSyntax.Query parseQuery(String text) {
        return assertInstanceOf(IqlSyntax.Query.class, IqlSyntax.parse(text, Map.of()).body());
    }

    @Test
    void highlightsUseTheIqlLexerEvenForIncompleteScripts() {
        String text = "/* SELECT 4 */ select 1.25e2, \"😀\\\"text from Item";
        var highlights = Iql.highlights(text);
        assertEquals(List.of(Iql.HighlightKind.KEYWORD, Iql.HighlightKind.NUMBER, Iql.HighlightKind.STRING),
                highlights.stream().map(Iql.Highlight::kind).toList());
        assertEquals(List.of("select", "1.25e2", "\"😀\\\"text from Item"), highlights.stream()
                .map(highlight -> text.substring(highlight.start(), highlight.end())).toList());
    }

    @Test
    void parsesContextualFunctionsGroupedKeysAndLiteralPredicates() {
        var query = parseQuery("""
                SELECT TID(u) AS id, COUNT(*) AS total
                FROM Unique u
                EXPAND u->entries AS e AT position
                EXPAND e->children AS c
                WHERE OID(u) IN ("A", "O'Neil") AND ELEMENT_COUNT(e->children) NOT BETWEEN 1 AND 3
                   OR NOT(CONTAINS(c->label, "%_"))
                GROUP BY TID(u) ORDER BY total DESC LIMIT 9
                """);
        var identity = assertInstanceOf(IqlSyntax.Function.class, query.selections().getFirst().expression());
        assertEquals("TID", identity.name().text());
        assertEquals("u", identity.path().name());
        assertEquals(IqlSyntax.Aggregate.COUNT, query.selections().getLast().aggregate());
        assertEquals("total", query.selections().getLast().alias().text());
        assertEquals(List.of("u.entries", "e.children"), query.expansions().stream()
                .map(expansion -> expansion.path().name()).toList());
        assertEquals("position", query.expansions().getFirst().position().text());
        var either = assertInstanceOf(IqlSyntax.Junction.class, query.filter());
        assertEquals("OR", either.operator());
        var both = assertInstanceOf(IqlSyntax.Junction.class, either.left());
        assertEquals("AND", both.operator());
        var in = assertInstanceOf(IqlSyntax.In.class, both.left());
        assertEquals(List.of("A", "O'Neil"), in.options().stream().map(IqlSyntax.Literal::value).toList());
        var between = assertInstanceOf(IqlSyntax.Between.class, both.right());
        assertTrue(between.negated());
        assertEquals("1", between.lower().token().text());
        assertEquals("3", between.upper().token().text());
        var negation = assertInstanceOf(IqlSyntax.Not.class, either.right());
        var text = assertInstanceOf(IqlSyntax.TextSearch.class, negation.operand());
        assertEquals("%_", text.text().value());
        assertFalse(text.prefix());
        assertInstanceOf(IqlSyntax.Function.class, query.group().getFirst());
        assertTrue(query.order().getFirst().descending());
        assertEquals(9, query.limit());

        var identifiers = parseQuery("""
                SELECT OID, starts_with, oid->oid FROM Unique AS oid WHERE oid->CONTAINS == #true
                """);
        assertTrue(identifiers.selections().stream().allMatch(item -> item.expression() instanceof IqlSyntax.Path));
        assertInstanceOf(IqlSyntax.Comparison.class, identifiers.filter());
    }

    @Test
    void rejectsMalformedLiteralPredicatesAndInvalidDistanceWithExactRanges() {
        String select = "SELECT label FROM Unique u WHERE ";
        String invalid = select + "label IN (u->label)";
        var nonliteral = assertThrows(Iql.QueryException.class, () -> parseQuery(invalid));
        assertEquals("u", invalid.substring(nonliteral.start(), nonliteral.end()));
        assertThrows(Iql.QueryException.class, () -> parseQuery(select + "label IN ()"));
        assertThrows(Iql.QueryException.class, () -> parseQuery(select + "EXISTS(entries AS e)"));
        assertThrows(Iql.QueryException.class, () -> parseQuery(select + "ELEMENT_COUNT(entries WHERE #true) > 0"));
        assertThrows(Iql.QueryException.class, () -> parseQuery(select + "count BETWEEN 2 OR 3"));
        assertThrows(Iql.QueryException.class, () -> parseQuery(select + "STARTS_WITH(label, 2)"));
        assertThrows(Iql.QueryException.class, () -> parseQuery("SELECT COUNT(DISTINCT *) FROM Unique"));
        var counts = parseQuery("SELECT COUNT(*), COUNT(*), COUNT(label), COUNT(DISTINCT label) FROM Unique");
        assertTrue(counts.selections().stream().allMatch(s -> s.aggregate() == IqlSyntax.Aggregate.COUNT));
        assertTrue(assertInstanceOf(IqlSyntax.AggregateCall.class, counts.selections().getLast().expression()).distinct());
        var distance = assertInstanceOf(IqlSyntax.WithinDistance.class,
                parseQuery(select + "WITHIN_DISTANCE(u->point, POINT(1, 2.5), 3)").filter());
        assertEquals("POINT", distance.anchor().text());
        assertEquals(1.0, distance.x());
        assertEquals(2.5, distance.y());
        assertEquals(3.0, distance.radius());
        for (String radius : List.of("-1e-400", "1e400")) {
            String input = select + "WITHIN_DISTANCE(u->point, POINT(1, 2), " + radius + ")";
            var failure = assertThrows(Iql.QueryException.class, () -> parseQuery(input));
            assertEquals(radius, input.substring(failure.start(), failure.end()));
        }
    }

    @Test
    void completesSyntaxWithoutAModel() {
        assertEquals(List.of("SELECT"), syntaxTexts("sel|"));
        assertTrue(syntaxTexts("SHOW |").contains("MODELS"));
        assertTrue(syntaxTexts("SELECT COAL| FROM Unique").contains("COALESCE"));
        assertTrue(syntaxTexts("SELECT INTERLIS.le| FROM Unique").contains("len"));
        assertTrue(syntaxTexts("SELECT * FROM Uni|").isEmpty());
        assertTrue(syntaxTexts("SELECT u->la| FROM Unique u").isEmpty());
    }

    @Test
    void skipsCommentsAndLiteralsAndResumesAtTheirEnd() {
        var plan = plan();
        for (String query : List.of("SELECT !! la|", "SELECT !! la|\nlabel FROM Unique",
                "SELECT /* la| */ label FROM Unique", "SELECT /* unfinished|",
                "SELECT \"lab|el\" FROM Unique", "SELECT \"unfinished|")) {
            assertTrue(texts(plan, query).isEmpty(), query);
            assertTrue(syntaxTexts(query).isEmpty(), query);
        }
        assertTrue(texts(plan, "SELECT /* closed */| FROM Unique").contains("label"));
        assertTrue(texts(plan, "SELECT !! closed\n| FROM Unique").contains("label"));
        assertTrue(texts(plan, "SELECT \"closed\"| FROM Unique").contains("FROM"));
        assertTrue(syntaxTexts("SELECT \"closed\"| FROM Unique").contains("FROM"));
    }

    private static List<String> syntaxTexts(String marked) {
        return Iql.complete(marked.replace("|", ""), marked.indexOf('|')).stream().map(Iql.Completion::text).toList();
    }

    @Test
    void completesUniqueSourcesAndReplacesWholeEnumerationSegments() {
        var plan = plan();
        assertEquals(List.of("Unique"), texts(plan, "SELECT * FROM Uni|que"));
        assertEquals(Set.of("First.Shared", "Second.Shared"),
                matches(plan, "SELECT * FROM Sha|red").stream().map(Iql.Completion::text).collect(Collectors.toSet()));
        assertEquals(List.of("Shared"), texts(plan, "SELECT * FROM QueryCompletion.First.Sha|red"));
        String marked = "SELECT /* 🏠 */ * FROM First./* topic */Sha|red s";
        var source = matches(plan, marked).getFirst();
        String unmarked = marked.replace("|", "");
        assertEquals("Shared", unmarked.substring(source.start(), source.end()));
        String applied = unmarked.substring(0, source.start()) + source.text() + unmarked.substring(source.end());
        assertEquals(unmarked, applied);
        assertEquals(Iql.compile(plan, "SELECT * FROM QueryCompletion.First.Shared s", 5), Iql.compile(plan, applied, 5));

        String query = "SELECT * FROM Unique u EXPAND u->entries AS e EXPAND e->children AS c";
        String filter = query + " WHERE c->state NOT IN (#planned, #active.to|morrow)";
        var completion = matches(plan, filter).getFirst();
        assertEquals("today", completion.text());
        String text = filter.replace("|", "");
        assertEquals("tomorrow", text.substring(completion.start(), completion.end()));
        assertEquals(query + " WHERE c->state NOT IN (#planned, #active.today)",
                text.substring(0, completion.start()) + completion.text() + text.substring(completion.end()));
        assertEquals(List.of("active"), texts(plan, query + " WHERE c->state == #ac|tive->today"));
        assertTrue(texts(plan, query + " WHERE c->state IN (pla|nned)").contains("#planned"));
        assertTrue(texts(plan, query + " WHERE c->state == #other.|").isEmpty());
        assertEquals(List.of("today"), texts(plan, query + " WHERE EXISTS(e->children AS x WHERE state == #active.to|)"));
    }

    @Test
    void completesValidTypesAndImmediateAliasesInSequentialExpansion() {
        var plan = plan();
        String query = "SELECT * FROM Unique u";
        String first = query + " EXPAND u->entries AS e AT position";
        assertTrue(texts(plan, query + " EXPAND u->me|mbers AS m").contains("members"));
        assertEquals(List.of("e"), texts(plan, first + " EXPAND |"));
        assertEquals(List.of("children"), texts(plan, first + " EXPAND e->chi|ldren AS c"));
        assertTrue(texts(plan, first + " EXPAND u->|").isEmpty());
        assertEquals(List.of("members"), texts(plan, query + " WHERE ELEMENT_COUNT(u->me|mbers) > 0"));
        assertEquals(List.of("\"INVALID\""), texts(plan, query + " WHERE STATE(u->label) == INV|"));
        assertEquals(List.of("\"MISSING\""), texts(plan, query + " WHERE STATE(u->label) IN (\"VALUE\", MIS|)"));
        assertTrue(texts(plan, query + " WHERE ELEMENT_COUNT(u->la|bel) > 0").isEmpty());
        assertEquals(List.of("label"), texts(plan, "SELECT ELEMENT_COUNT(u->members AS m WHERE m->la|bel == \"a\") FROM Unique u"));
        assertEquals(List.of("u", "THIS"), texts(plan, "SELECT TID(|) FROM Unique u EXPAND u->entries AS e"));
        String groups = "SELECT u->label AS category, COUNT(*) AS total FROM Unique u GROUP BY ";
        assertEquals(List.of("category"), texts(plan, groups + "cat|"));
        assertTrue(texts(plan, groups + "tot|").isEmpty());
        assertEquals(List.of("total"), texts(plan, groups + "category HAVING tot| > 3"));
        assertEquals(List.of("total"), texts(plan, "SELECT u->label, COUNT(*) AS total FROM Unique u "
                + "GROUP BY u->label ORDER BY to|tal DESC"));
        assertEquals(List.of("POINT"), texts(plan, query + " WHERE WITHIN_DISTANCE(u->point, POI|NT(1, 2), 3)"));
        assertEquals(List.of("POINT"), texts(plan, "SELECT DISTANCE(u->point, POI|NT(1,2)) FROM Unique u"));
        assertEquals(List.of("point"), texts(plan, query + " WHERE DISJOINT(u->point, u->po|int)"));
        assertTrue(texts(plan, "SELECT AREA(u->po|int) FROM Unique u").isEmpty());
        assertTrue(texts(plan, "SELECT LENGTH(u->po|int) FROM Unique u").isEmpty());
    }

    private static List<String> texts(TransferPlan plan, String marked) {
        return matches(plan, marked).stream().map(Iql.Completion::text).toList();
    }

    private static List<Iql.Completion> matches(TransferPlan plan, String marked) {
        return Iql.complete(plan, marked.replace("|", ""), marked.indexOf('|'));
    }

    @Test
    void offersSingleObjectsForIdentityComparisons() {
        var plan = plan();
        String query = "SELECT * FROM Unique u EXPAND u->members AS m WHERE u == ";
        assertTrue(texts(plan, query + "|").contains("u"));
        assertTrue(texts(plan, query + "m->|").contains("owner"));
        assertFalse(texts(plan, query + "m->|").contains("label"));
        assertFalse(texts(plan, query + "u->|").contains("members"));
        for (var operand : List.of("u < m", "u == \"u\"", "u->members == m")) {
            var text = query.substring(0, query.indexOf("u ==")) + operand;
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, text, 10));
            assertEquals(Iql.Code.BINDING, error.code());
            assertEquals(operand.contains("members") ? "members" : operand.contains("<") ? "<" : "\"u\"",
                    text.substring(error.start(), error.end()));
        }
    }

    @Test
    void followsOnlyTheContainingStructuresInCompletion() {
        var plan = plan();
        var from = " FROM Unique u EXPAND u->entries AS e EXPAND e->children AS c";
        String partial = "!! 😀 nested path\nSELECT c->PARxx->PARENT->label" + from;
        int start = partial.indexOf("PARxx");
        var suggestion = Iql.complete(plan, partial, start + 3).stream()
                .filter(match -> match.text().equals("PARENT")).findFirst().orElseThrow();
        assertEquals("PARxx", partial.substring(suggestion.start(), suggestion.end()));
        Iql.compile(plan, partial.substring(0, suggestion.start()) + suggestion.text()
                + partial.substring(suggestion.end()), 10);
        assertTrue(texts(plan, "SELECT c->|" + from).contains("PARENT"));
        assertTrue(texts(plan, "SELECT c->PARENT->|" + from).containsAll(List.of("children", "PARENT")));
        assertTrue(texts(plan, "SELECT c->PARENT->PARENT->|" + from).contains("label"));
        assertFalse(texts(plan, "SELECT c->PARENT->PARENT->|" + from).contains("PARENT"));
        assertTrue(texts(plan, "SELECT * FROM Unique u WHERE EXISTS(entries[PA|])").contains("PARENT"));
        assertFalse(texts(plan, "SELECT * FROM Unique u WHERE EXISTS(members[PA|])").contains("PARENT"));
        assertTrue(texts(plan, "SELECT * FROM Unique u WHERE EXISTS(entries[EXISTS(children[PARENT->|])])")
                .containsAll(List.of("children", "PARENT")));
    }

    private static TransferPlan plan() {
        String name = "QueryCompletion";
        var source = new SourceText(new SourceId("fixture:/QueryCompletion.ili"), new SourceRevision(1), """
                INTERLIS 2.4;
                MODEL QueryCompletion AT "https://example.org" VERSION "1" =
                  TOPIC First =
                    STRUCTURE Child =
                      label : TEXT;
                      state : (planned, active(today, later));
                    END Child;
                    STRUCTURE Entry =
                      children : BAG {0..*} OF Child;
                    END Entry;
                    CLASS Unique =
                      label : TEXT;
                      entries : LIST {0..*} OF Entry;
                      point : COORD 0.00..100.00, 0.00..100.00;
                    END Unique;
                    CLASS Shared =
                      label : TEXT;
                    END Shared;
                    ASSOCIATION Grouping =
                      owner -- {0..1} Unique;
                      members -- {0..*} Shared;
                    END Grouping;
                  END First;
                  TOPIC Second =
                    CLASS Shared =
                      label : TEXT;
                    END Shared;
                  END Second;
                END QueryCompletion.
                """);
        var request = new CompilationRequest(List.of(new ModelSelector.ByName(name, Optional.empty(), Optional.empty())),
                SourceSet.of(Map.of(source.id(), source)), CompilerOptions.defaults());
        var compiled = assertInstanceOf(CompilationOutcome.Succeeded.class,
                CompilerEngines.create().compile(request, CancellationToken.none()));
        return assertInstanceOf(TransferPlanningResult.Ready.class,
                TransferPlanner.plan(compiled.schema(), TransferPlanner.Names.DECLARED)).plan();
    }
}
