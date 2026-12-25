package guru.interlis.explorer;

import guru.interlis.compiler.CompilationOutcome;
import guru.interlis.compiler.CompilationRequest;
import guru.interlis.compiler.CompilerEngines;
import guru.interlis.compiler.CompilerOptions;
import guru.interlis.compiler.ModelSelector;
import guru.interlis.compiler.SourceSet;
import guru.interlis.execution.CancellationToken;
import guru.interlis.execution.OperationCancelledException;
import guru.interlis.model.PathExpression;
import guru.interlis.model.PathStep;
import guru.interlis.source.SourceId;
import guru.interlis.source.SourceRevision;
import guru.interlis.source.SourceText;
import guru.interlis.transfer.TransferEvent;
import guru.interlis.transfer.TransferObject;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferPlanner;
import guru.interlis.transfer.TransferPlanningResult;
import guru.interlis.transfer.TransferReader;
import guru.interlis.transfer.TransferValue;
import guru.interlis.xtf23.Xtf23Reader;
import guru.interlis.xtf24.Xtf24Reader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IqlTest {
    private static final CancellationToken RUN = CancellationToken.none();

    @TempDir Path directory;

    @Test
    void quantifiesFilteredBagsAndListsWithFalseTakingPrecedenceOverUnknown() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("label : TEXT*20;", "label : TEXT*20; amount : 0..10;")
                .replace("count : 0..10;", "count : 0..10; scores : BAG {0..*} OF 0..10;"));
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf"))
                .replace("</count>", "</count><scores>2</scores><scores>5</scores><scores>5</scores>")
                .replace("<label>first</label>", "<label>first</label><amount>6</amount>"));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var result = store.query("""
                     SELECT ALL(i->details WHERE amount > i->count),
                            ALL(details WHERE amount < i->count),
                            ALL(details[label == "first"] AS d WHERE d->amount == 6),
                            ALL(details[label == "absent"] WHERE #false),
                            ALL(scores WHERE THIS >= :min),
                            ALL(scores[THIS > 2] WHERE THIS >= i->count),
                            ALL(scores AS s WHERE s == i->count),
                            EXISTS(details WHERE amount > i->count),
                            EXISTS(details[label == "second"] WHERE amount > 0),
                            EXISTS(details[#true] AS d WHERE d->amount == 6),
                            EXISTS(scores[THIS > :min] WHERE THIS == 2),
                            EXISTS(scores WHERE THIS == i->count)
                     FROM Item i""", QueryOptions.defaults().withParameters(Map.of("min", 2)), RUN)) {
            assertTrue(result.next());
            assertNull(result.getBoolean(0));
            assertEquals(QueryCursor.State.NULL, result.state(0));
            assertFalse(result.getBoolean(1));
            assertTrue(result.getBoolean(2));
            assertTrue(result.getBoolean(3));
            assertTrue(result.getBoolean(4));
            assertTrue(result.getBoolean(5));
            assertFalse(result.getBoolean(6));
            assertTrue(result.getBoolean(7));
            assertFalse(result.getBoolean(8));
            assertTrue(result.getBoolean(9));
            assertFalse(result.getBoolean(10));
            assertTrue(result.getBoolean(11));
            assertFalse(result.next());
        }
        assertTrue(completionTexts(plan, "SELECT EXISTS(details |) FROM Item").containsAll(List.of("AS", "WHERE")));
        assertTrue(completionTexts(plan, "SELECT EXISTS(details WHERE |) FROM Item").contains("amount"));
        assertEquals(List.of("1"), values(file, plan, """
                SELECT COUNT_IF(ALL(scores WHERE THIS <= 5)) FROM Item
                GROUP BY ALL(scores WHERE THIS >= 2) HAVING COUNT_IF(ALL(scores WHERE THIS == 5)) == 0"""));
        assertTrue(completionTexts(plan, "SELECT * FROM Item i WHERE ALL(i->|)").containsAll(List.of("details", "scores")));
        assertTrue(completionTexts(plan, "SELECT ALL(scores |) FROM Item").contains("WHERE"));
        assertTrue(completionTexts(plan, "SELECT ALL(scores WHERE |) FROM Item").contains("THIS"));
        assertTrue(completionTexts(plan, "SELECT ALL(i->details AS d WHERE d->|) FROM Item i").contains("amount"));
        assertTrue(completionTexts(plan, "SELECT ALL(i->details WHERE |) FROM Item i").containsAll(List.of("amount", "i")));
        for (String bad : List.of("ALL(details)", "ALL(details[#true])", "ALL(count WHERE #true)",
                "ALL(parent WHERE #true)", "ALL(details WHERE label)", "ALL(details WHERE COUNT(*) > 0)")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + bad + " FROM Item", 5), bad);
        }
    }

    @Test
    void countsOnlyTrueRowsBeforeAndAfterExpansion() throws Exception {
        var plan = plan("Reference24");
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf")).replace("</Data>", """
                <Item i:tid="b"><required>yes</required><count>3</count></Item>
                <Item i:tid="c"><required>no</required></Item>
                </Data>"""));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("3", "1", "1", "1", "2")), execute(queries, """
                    SELECT COUNT(*), COUNT_IF(count > 3), COUNT_IF(NOT(count > 3)),
                           COUNT_IF(count IS MISSING), COUNT_IF(details IS EMPTY)
                    FROM Item""").rows());
            assertEquals(List.of(List.of("0")), execute(queries,
                    "SELECT COUNT_IF(count > 3) FROM Item WHERE #false").rows());
            assertEquals(List.of(List.of("4", "1", "2")), execute(queries, """
                    SELECT COUNT(*), COUNT_IF(d->label == "first"), COUNT_IF(DEFINED(pos))
                    FROM Item i LEFT EXPAND i->details AS d AT pos""").rows());
            assertEquals(List.of(List.of("yes", "1")), execute(queries, """
                    SELECT required, COUNT_IF(EXISTS(details[label == "first"])) AS n
                    FROM Item GROUP BY ALL HAVING COUNT_IF(EXISTS(details)) > 0 AND n > 0 ORDER BY n DESC""").rows());
            try (var rows = store.query("SELECT COUNT_IF(count >= :n) FROM Item",
                    QueryOptions.defaults().withParameters(Map.of("n", 3)), RUN)) {
                assertTrue(rows.next());
                assertEquals(QueryCursor.Kind.NUMBER, rows.columns().getFirst().kind());
                assertEquals(BigDecimal.TWO, rows.getDecimal(0));
                assertTrue(rows.occurrence().isEmpty());
                assertFalse(rows.next());
            }
        }
        for (var bad : List.of("COUNT_IF(count)", "COUNT_IF(COUNT(*) > 0)", "COUNT_IF(*)",
                "SUM(COUNT_IF(#true))", "ELEMENT_COUNT(details[COUNT_IF(#true) > 0])")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + bad + " FROM Item", 5), bad);
        }
        assertTrue(completionTexts(plan, "SELECT COUNT_I| FROM Item").contains("COUNT_IF"));
        var choices = completionTexts(plan, "SELECT COUNT_IF(|) FROM Item");
        assertTrue(choices.containsAll(List.of("count", "details", "EXISTS", "IS_DUPLICATE")));
        assertFalse(choices.contains("COUNT_IF"));
    }

    @Test
    void projectsTheThreeValuedTruthTablesWithoutInventingSourceAttributes() throws Exception {
        var plan = plan("Reference24");
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf"))
                .replace("</Data>", "<Item i:tid=\"absent\"/></Data>"));
        var terms = List.of("#true", "#false", "count > 0");
        Boolean[] values = {true, false, null};
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 3; j++) {
                    var query = "SELECT %1$s AND %2$s, %1$s OR %2$s, NOT(%1$s) FROM Item WHERE count IS MISSING"
                            .formatted(terms.get(i), terms.get(j));
                    try (var rows = store.query(query, QueryOptions.defaults(), RUN)) {
                        assertTrue(rows.next());
                        assertTrue(rows.occurrence().isPresent());
                        assertTrue(rows.occurrence(0).isEmpty());
                        assertTrue(rows.sourceValue(0).isEmpty());
                        assertEquals(QueryCursor.Kind.BOOLEAN, rows.columns().getFirst().kind());
                        assertEquals(i == 1 || j == 1 ? Boolean.FALSE : i == 2 || j == 2 ? null : Boolean.TRUE, rows.getBoolean(0));
                        assertEquals(i == 0 || j == 0 ? Boolean.TRUE : i == 2 || j == 2 ? null : Boolean.FALSE, rows.getBoolean(1));
                        assertEquals(values[i == 2 ? 2 : 1 - i], rows.getBoolean(2));
                        assertEquals(i == 2 ? QueryCursor.State.NULL : QueryCursor.State.VALUE, rows.state(2));
                        assertFalse(rows.next());
                    }
                }
            }
        }
    }

    @Test
    void groupsAndFiltersComputedPredicatesWithTheirAliases() throws Exception {
        var plan = plan("Reference24");
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf")).replace("</Data>", """
                <Item i:tid="b"><count>5</count></Item>
                <Item i:tid="c"><count>3</count></Item>
                <Item i:tid="d"/>
                </Data>"""));
        assertEquals(List.of("i1", "b"), values(file, plan, """
                SELECT TID(i), IS_DUPLICATE(count) AS repeated FROM Item i WHERE repeated"""));
        assertEquals(List.of("2", "1", "1"), values(file, plan, """
                SELECT COUNT(*) AS n, count > 4 AS big FROM Item GROUP BY ALL ORDER BY n DESC"""));
        assertEquals(List.of("2"), values(file, plan, """
                SELECT COUNT(*), i->count > 4 AS big FROM Item i GROUP BY count > 4 HAVING big"""));
        assertEquals(List.of("2"), values(file, plan, """
                SELECT COUNT(*), i->count > 4 FROM Item i GROUP BY ALL HAVING count > 4"""));
        assertEquals(List.of("i1"), values(file, plan, """
                SELECT TID(i), EXISTS(details[label == "first"]) AS found FROM Item i WHERE found == #true"""));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query("""
                     SELECT EXISTS(details[label == :label]) AS found, details IS EMPTY AS emptyList,
                            COUNT(*) > 1 AS multiple
                     FROM Item GROUP BY ALL ORDER BY found DESC""",
                     QueryOptions.defaults().withParameters(Map.of("label", "first")), RUN)) {
            assertTrue(rows.next());
            assertTrue(rows.getBoolean(0));
            assertFalse(rows.getBoolean(1));
            assertFalse(rows.getBoolean(2));
            assertTrue(rows.next());
            assertFalse(rows.getBoolean(0));
            assertTrue(rows.getBoolean(1));
            assertTrue(rows.getBoolean(2));
            assertFalse(rows.next());
        }
        assertTrue(completionTexts(plan, "SELECT i->count IS | FROM Item i").contains("MISSING"));
        assertTrue(completionTexts(plan, "SELECT count > 1 AS big FROM Item WHERE |").contains("big"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT count > 5, COUNT(*) FROM Item", 5));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT count AND #true FROM Item", 5));
    }

    @Test
    void preservesUnknownSpatialResultsWhenProjectingAndGrouping() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = ", "    !!@CRS=EPSG:2056\n    P = "));
        var file = loadText(plan, Files.readString(fixture("geometry.xtf"))
                .replace("</Data>", "<Item i:tid=\"absent\"/></Data>"));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            var query = "SELECT INTERSECTS(shape, BOX(-1,-1,20,20)) AS inside, COUNT(*) FROM Item GROUP BY ALL ORDER BY inside";
            if (!store.spatialAvailable()) {
                assertEquals(Iql.Code.SPATIAL, assertThrows(Iql.QueryException.class,
                        () -> store.query(query, QueryOptions.defaults(), RUN)).code());
                return;
            }
            try (var rows = store.query(query, QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                assertTrue(rows.getBoolean(0));
                assertTrue(rows.next());
                assertNull(rows.getBoolean(0));
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void filtersEachOccurrenceBeforeCountingAggregatingAndExpanding() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("label : TEXT*20;", "label : TEXT*20; amount : 0..10; grade : (low,high);")
                .replace("count : 0..10;", "count : 0..10; scores : BAG {0..*} OF 0..10;"));
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf"))
                .replace("</count>", "</count><scores>2</scores><scores>5</scores><scores>5</scores>")
                .replace("<label>first</label>", "<label>first</label><amount>6</amount><grade>high</grade>")
                .replace("</Data>", "<Item i:tid=\"empty\"/></Data>"));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("10", "5", "5", "5", "6")), execute(queries, """
                    SELECT ELEMENT_SUM(scores[THIS >= i->count]), ELEMENT_AVG(scores[this >= 5]),
                           ELEMENT_MIN(scores[THIS > 2]), ELEMENT_MAX(scores[THIS > 2]),
                           ELEMENT_SUM(details[grade == #high]->amount)
                    FROM Item i WHERE EXISTS(details[amount > i->count])""").rows());
            assertEquals(List.of(List.of("0")), execute(queries, """
                    SELECT COUNT(*) FROM Item i WHERE EXISTS(details[label == "second" AND amount > 5])""").rows());
            assertEquals(List.of(List.of("1")), execute(queries, """
                    SELECT COUNT(*) FROM Item i WHERE EXISTS(details[label == "second"]) AND EXISTS(details[amount > 5])""").rows());
            var parameters = QueryOptions.defaults().withParameters(Map.of("a", 2, "b", 5));
            try (var rows = store.query("""
                    SELECT ELEMENT_COUNT(scores[THIS >= :a]) AS n, ELEMENT_COUNT(scores[THIS >= :b]), COUNT(*)
                    FROM Item WHERE n > 0
                    GROUP BY ELEMENT_COUNT(scores[THIS>=:a]), ELEMENT_COUNT(scores[THIS >= :b])
                    ORDER BY ELEMENT_COUNT(scores[THIS >= :a])
                    """, parameters, RUN)) {
                assertTrue(rows.next());
                assertEquals("3", rows.getString(0));
                assertEquals("2", rows.getString(1));
                assertFalse(rows.next());
            }
            String expanded = """
                    SELECT d->label, pos FROM Item i LEFT EXPAND i->details[amount > i->count] AS d AT pos
                    """;
            try (var rows = store.query(expanded, QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                assertEquals("2", rows.getString(1));
                assertTrue(rows.occurrence(0).orElseThrow().valuePath().contains("/1/"));
                assertEquals(new TransferValue.Text("first"), rows.sourceValue(0).orElseThrow());
                assertTrue(rows.next());
                assertTrue(rows.occurrence(0).isEmpty());
                assertTrue(rows.sourceValue(0).isEmpty());
                assertFalse(rows.next());
            }
            assertThrows(OperationCancelledException.class, () -> store.query(expanded, QueryOptions.defaults(), () -> true));
        }
        assertTrue(completionTexts(plan, "SELECT ELEMENT_SUM(i->scores[|]) FROM Item i").contains("THIS"));
        assertTrue(completionTexts(plan, "SELECT * FROM Item i EXPAND i->details[|] AS d")
                .containsAll(List.of("FIRST", "LAST", "amount", "grade", "i")));
        assertTrue(completionTexts(plan, "SELECT * FROM Item i WHERE EXISTS(i->details[amount |])").contains(">="));
        assertTrue(completionTexts(plan, "SELECT * FROM Item i WHERE EXISTS(i->details[amount IS |])").contains("MISSING"));
        assertTrue(completionTexts(plan, "SELECT * FROM Item i WHERE EXISTS(i->details[grade == #|])").contains("high"));
        assertTrue(completionTexts(plan, "SELECT ELEMENT_SUM(i->details[grade == #high].|) FROM Item i").contains("amount"));
    }

    @Test
    void distinguishesAbsentEmptyAndUnknownCollectionsInBothPolarities() throws Exception {
        var plan = plan("Reference24");
        var file = directory.resolve("states.duckdb");
        var xml = Files.readString(fixture("structures-and-link.xtf")).replace("</Data>", """
                <Item i:tid="absent"/>
                <Item i:tid="empty"><details><Detail><label>empty</label></Detail></details></Item>
                <Item i:tid="undefined"><details><Detail><label>undefined</label></Detail></details></Item>
                <Item i:tid="invalid"><details><Detail><label>invalid</label></Detail></details></Item>
                </Data>""");
        // Inject states the XTF representation cannot distinguish.
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
             var transfer = new TransferReader(plan) {
                 @Override protected Optional<TransferEvent> readEvent(CancellationToken token) {
                     return reader.readNext(token).map(event -> {
                         if (!(event instanceof TransferEvent.ObjectEvent row)) return event;
                         var item = row.object();
                         var fields = item.data().values();
                         if (fields.size() != 1 || !(fields.values().iterator().next() instanceof TransferValue.Repeated list)) {
                             return event;
                         }
                         var detail = (TransferValue.Structured) list.values().getFirst();
                         var label = (TransferValue.Text) detail.values().values().iterator().next();
                         TransferValue value = switch (label.value()) {
                             case "empty" -> new TransferValue.Repeated(list.kind(), List.of());
                             case "undefined" -> TransferValue.Undefined.INSTANCE;
                             default -> new TransferValue.Invalid("?", "bad collection", 1, 1);
                         };
                         var data = new TransferValue.Structured(item.type(), Map.of(fields.keySet().iterator().next(), value));
                         return new TransferEvent.ObjectEvent(new TransferObject(item.identity(), data),
                                 row.operation(), row.consistency());
                     });
                 }
                 @Override protected void release() { }
             }) {
            store.importTransfer(transfer, RUN, DuckDbStore.ImportMode.INSPECT);
        }
        String select = "SELECT TID(i) FROM Item i WHERE ";
        assertEquals(List.of("absent", "empty", "undefined", "invalid"), values(file, plan,
                select + "(details[FIRST]->PARENT == i) IS UNKNOWN"));
        assertEquals(List.of("absent", "empty", "undefined"), values(file, plan,
                select + "NOT(DEFINED(details[FIRST]->PARENT))"));
        assertEquals(List.of("absent", "empty"), values(file, plan, select + "ALL(details WHERE #false)"));
        assertEquals(List.of("i1"), values(file, plan, select + "NOT(ALL(details WHERE #false))"));
        assertEquals(List.of("i1"), values(file, plan, select + "ALL(parent->items WHERE #true)"));
        assertEquals(List.of(), values(file, plan, select + "NOT(ALL(parent->items WHERE #true))"));
        assertEquals(List.of("absent", "empty"), values(file, plan, select + "details IS EMPTY"));
        assertEquals(List.of("i1"), values(file, plan, select + "details IS NOT EMPTY"));
        assertEquals(List.of("absent"), values(file, plan, select + "details IS MISSING"));
        assertEquals(List.of("i1", "absent", "empty"), values(file, plan, select + "details[label == \"x\"] IS EMPTY"));
        assertEquals(List.of("undefined", "invalid"), values(file, plan, select + "details IS UNDEFINED OR details IS INVALID"));
        assertEquals(List.of("i1"), values(file, plan, select + "NOT (parent->items IS EMPTY)"));
        assertEquals(List.of(), values(file, plan, select + "parent->items IS EMPTY"));
        for (String field : List.of("required", "parent", "details[1]")) {
            var ex = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, select + field + " IS EMPTY", 10));
            assertEquals(Iql.Code.BINDING, ex.code());
        }
        assertTrue(completionTexts(plan, select + "details IS |").containsAll(List.of("EMPTY", "MISSING")));
        assertTrue(completionTexts(plan, select + "details[label==\"x\"] IS NOT |").contains("EMPTY"));
        assertFalse(completionTexts(plan, select + "required IS |").contains("EMPTY"));
    }

    @Test
    void infersGroupingKeysFromCompleteSelectedExpressions() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("count : 0..10;", "count : 0..10; all : TEXT; day : INTERLIS.XMLDate;"));
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf")).replace("</Data>", """
                <Item i:tid="a"><count>2</count><day>2026-01-02</day></Item>
                <Item i:tid="b"><count>2</count><day>2026-03-04</day></Item>
                </Data>"""));
        String select = """
                SELECT YEAR(day) AS yr, ELEMENT_COUNT(details[label == "first"]) AS n,
                       YEAR(i->day), COUNT(*) AS total FROM Item i GROUP BY
                """;
        String having = " HAVING total >= 1 ORDER BY total DESC";
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            var queries = new ExplorerQueries(store);
            var inferred = execute(queries, select + "ALL" + having).rows();
            assertEquals(execute(queries, select + "yr, n" + having).rows(), inferred);
            assertEquals(List.of("2026", "0", "2026", "2"), inferred.getFirst());
            assertEquals(2, inferred.size());
            assertEquals(List.of(List.of("3")), execute(queries, "SELECT COUNT(*) FROM Item GROUP BY ALL").rows());
            assertEquals(List.of(List.of("2"), List.of("5")), execute(queries,
                    "SELECT count FROM Item GROUP BY ALL").rows());
            assertEquals(List.of(List.of("3")), execute(queries, "SELECT COUNT(*) FROM Item i GROUP BY i->all").rows());
            assertEquals(execute(queries, "SELECT count, count + COUNT(*) FROM Item GROUP BY count").rows(),
                    execute(queries, "SELECT count, count + COUNT(*) FROM Item GROUP BY ALL").rows());
        }
        for (String invalid : List.of("SELECT * FROM Item GROUP BY ALL", "SELECT i->* FROM Item i GROUP BY ALL",
                "SELECT count + COUNT(*) FROM Item GROUP BY ALL", "SELECT details FROM Item GROUP BY ALL",
                "SELECT count FROM Item GROUP BY ALL, count", "SELECT count FROM Item GROUP BY count, ALL")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, invalid, 10), invalid);
        }
        var choices = completionTexts(plan, select + "|");
        assertTrue(choices.containsAll(List.of("ALL", "yr", "n", "count")));
        assertFalse(choices.contains("total"));
    }

    @Test
    void diagnosesInvalidSelectorsAtTheOffendingToken() throws Exception {
        var plan = plan("Reference24");
        for (var entry : Map.of(
                "SELECT details[label == \"x\"] FROM Item", "details",
                "SELECT * FROM Item WHERE EXISTS(count[THIS > 0])", "count",
                "SELECT * FROM Item WHERE EXISTS(details[bogus == 1])", "bogus",
                "SELECT * FROM Item WHERE EXISTS(details[label == \"x\"][FIRST])", "[",
                "SELECT * FROM Item WHERE ELEMENT_COUNT(details[#true] AS d WHERE #true) > 0", "AS",
                "SELECT * FROM Item WHERE EXISTS(details[EXISTS(FROM Item i WHERE #true)])", "FROM"
        ).entrySet()) {
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, entry.getKey(), 10));
            assertEquals(entry.getValue(), entry.getKey().substring(error.start(), error.end()), entry.getKey());
        }
        String grouped = "SELECT * FROM Item WHERE EXISTS(details[COUNT(*) > 2])";
        var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, grouped, 10));
        assertEquals("COUNT", grouped.substring(error.start(), error.end()));
        String deep = "SELECT * FROM Item WHERE " + "EXISTS(details[".repeat(20) + "#true" + "])".repeat(20);
        assertEquals(Iql.Code.LIMIT, assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, deep, 10)).code());
    }

    @Test
    void selectsListPositionsWithoutMultiplyingTheSource() throws Exception {
        var plan = plan("Reference24");
        var file = load(plan, "structures-and-link.xtf");
        assertEquals(List.of("second"), values(file, plan, "SELECT details[1]->label FROM Item"));
        assertEquals(List.of("first"), values(file, plan, "SELECT details[LAST]->label FROM Item WHERE details[FIRST]->label == \"second\""));
        assertEquals(List.of("MISSING"), values(file, plan, "SELECT STATE(details[3]) FROM Item"));
        assertEquals(List.of("PARENT", "label"), completionTexts(plan, "SELECT i->details[1].|x FROM Item i"));
        assertEquals(List.of("FIRST", "LAST"), completionTexts(plan, "SELECT i->details[|] FROM Item i"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT details[0] FROM Item", 10));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT items[1] FROM Parent", 10));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query("SELECT details[LAST]->label FROM Item", QueryOptions.defaults(), RUN)) {
            assertTrue(rows.next());
            assertTrue(rows.occurrence(0).orElseThrow().valuePath().contains("/1/"));
        }
    }

    @Test
    void distinguishesAssociationOccurrencesFromReachableEndpoints() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili")).replace("  END Data;", """
                    CONSTRAINTS OF Parent =
                      MANDATORY CONSTRAINT INTERLIS.objectCount(\\subject) >= 0;
                      MANDATORY CONSTRAINT INTERLIS.objectCount(reviewer[Review]->subject) >= 0;
                    END;
                  END Data;"""));
        var steps = plan.schema().semanticGraph().expressions().stream()
                .filter(PathExpression.class::isInstance).map(PathExpression.class::cast)
                .flatMap(p -> p.path().steps().stream()).toList();
        var access = steps.stream().filter(PathStep.AssociationAccessStep.class::isInstance)
                .map(PathStep.AssociationAccessStep.class::cast).findFirst().orElseThrow();
        var source = steps.stream().filter(PathStep.AssociationSourceStep.class::isInstance)
                .map(PathStep.AssociationSourceStep.class::cast).findFirst().orElseThrow();
        var endpoint = steps.stream().filter(PathStep.RoleStep.class::isInstance)
                .map(PathStep.RoleStep.class::cast).findFirst().orElseThrow();
        assertTrue(access.associationObject());
        assertEquals(access.association(), source.association());
        assertEquals(access.sourceRole(), source.sourceRole());
        assertEquals(access.targetRole(), endpoint.target());

        var file = loadText(plan, Files.readString(fixture("relations-demo.xtf")).replace("</Data>", """
                <Review i:tid="r2"><subject i:ref="lost"/><reviewer i:ref="p1"/></Review>
                </Data>"""));
        assertEquals(List.of("r1", "r2"), values(file, plan,
                "SELECT TID(r) FROM Review r WHERE TID(r->reviewer) == \"p1\""));
        assertEquals(List.of("r1"), values(file, plan,
                "SELECT TID(r) FROM Parent p EXPAND p->subject AS i VIA Review AS r"));
    }

    @Test
    void expandsTheExactAssociationOccurrenceIncludingEmbeddedLinks() throws Exception {
        var plan = plan("RelationsDemo");
        var file = loadText(plan, Files.readString(fixture("relations-demo.xtf")).replace("</Data>", """
                <Parent i:tid="p2"/>
                <Review i:tid="r2"><subject i:ref="i1"/><reviewer i:ref="p1"/><remark>again</remark></Review>
                </Data>"""));
        var expand = " FROM Parent p LEFT EXPAND p->subject AS i VIA Review AS r";
        assertEquals(java.util.Arrays.asList("reviewed", "again", null), values(file, plan, "SELECT r->remark" + expand));
        assertEquals(List.of("r1", "r2"), values(file, plan, "SELECT TID(r)" + expand + " WHERE TID(i) == \"i1\""));
        assertEquals(List.of("linked"), values(file, plan, "SELECT l->note FROM Parent p EXPAND p->items AS i VIA Link AS l"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT r->remark" + expand.replace("Review", "Link"), 10));
        assertTrue(completionTexts(plan, "SELECT r->|x" + expand).contains("remark"));
        assertTrue(completionTexts(plan, "SELECT * FROM Parent p EXPAND p->subject AS i VIA Re|").contains("Review"));
    }

    @Test
    void keepsLocalTimePrecisionAndRejectsInvalidCalendarValues() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili")).replace("    END Item;",
                "      clock : TIMEOFDAY; stamp : DATETIME; END Item;"));
        var file = loadText(plan, Files.readString(fixture("simple.xtf")).replace("</Item>", """
                <clock>09:08:07.125</clock><stamp>2024-02-29T23:59:59.123</stamp></Item>
                <Item i:tid="bad"><clock>24:01:02</clock><stamp>2023-02-29T12:00:00</stamp></Item>"""));
        var time = java.time.LocalTime.parse("09:08:07.125");
        var stamp = java.time.LocalDateTime.parse("2024-02-29T23:59:59.123");
        assertEquals(List.of("bad"), values(file, plan, "SELECT TID(Item) FROM Item WHERE clock IS INVALID AND stamp IS INVALID"));
        assertEquals(List.of("2024"), values(file, plan, "SELECT YEAR(stamp) AS y FROM Item WHERE y > 2020 GROUP BY y"));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query("""
                     SELECT MIN(clock), MAX(stamp), DATE(MAX(stamp)), MONTH(MAX(stamp)), DAY(MAX(stamp))
                     FROM Item WHERE clock IN (:time) AND stamp BETWEEN "2024-01-01T00:00:00" AND :stamp
                     """, QueryOptions.defaults().withParameters(Map.of("time", time, "stamp", stamp)), RUN)) {
            assertTrue(rows.next());
            assertEquals(time, rows.getTime(0));
            assertEquals(stamp, rows.getDateTime(1));
            assertEquals(stamp.toLocalDate(), rows.getDate(2));
            assertEquals(new BigDecimal("2"), rows.getDecimal(3));
            assertEquals(new BigDecimal("29"), rows.getDecimal(4));
        }
    }

    @Test
    void bindsScalarWhereAliasesOnceWithModelPrecedence() throws Exception {
        var plan = plan("Reference24");
        var file = load(plan, "simple.xtf");
        var sql = "SELECT count + 1 AS total, count + 10 AS count FROM Item WHERE total - 1 == count";
        assertEquals(List.of("4"), values(file, plan, sql));
        assertTrue(completionTexts(plan, "SELECT count + 1 AS total FROM Item WHERE tot|").contains("total"));
        for (var invalid : List.of("SELECT SUM(count) AS total FROM Item WHERE total > 1",
                "SELECT count AS a, required AS a FROM Item WHERE a == 1")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, invalid, 10));
        }
    }

    @Test
    void distinguishesDefinedFromTypedFallback() throws Exception {
        var plan = plan("Reference24");
        var file = loadText(plan, Files.readString(fixture("simple.xtf")).replace("</Data>",
                "<Item i:tid='missing'/></Data>"));
        assertEquals(List.of("missing"), values(file, plan, "SELECT TID(Item) FROM Item WHERE NOT(DEFINED(count))"));
        assertEquals(List.of("3"), values(file, plan, "SELECT count FROM Item WHERE DEFINED(count)"));
        assertEquals(List.of("3"), values(file, plan,
                "SELECT COALESCE(MAX(count), 0) AS n FROM Item HAVING COALESCE(MAX(count), 0) > 0"));
        assertEquals(List.of("0", "3"), values(file, plan,
                "SELECT COALESCE(count, 0) AS n FROM Item GROUP BY n ORDER BY n"));
        assertEquals(List.of("fallback"), values(file, plan,
                "SELECT COALESCE(required, \"fallback\") AS label FROM Item WHERE label == \"fallback\""));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT COALESCE(count, required) FROM Item", 10));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT COALESCE(count) FROM Item", 10));
    }

    @Test
    void projectsInheritedSlotsAndSingleRolePathsBeforeExpansionAndLimit() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili")).replace("  END Data;", """
                    CLASS Special EXTENDS Item = extra : TEXT; END Special;
                    VIEW Linked PROJECTION OF i~Item;
                      WHERE DEFINED(i->parent->title);
                      = ALL OF i; ownerName := i->parent->title;
                    END Linked;
                    VIEW Unlinked PROJECTION OF i~Item;
                      WHERE NOT (DEFINED(i->parent->title));
                      = ALL OF i;
                    END Unlinked;
                  END Data;"""));
        var xml = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<Item i:tid=\"i1\">", "<Item i:tid='missing'/><Special i:tid='i1'>")
                .replace("</Item>\n    </Data>", "</Special>\n    </Data>");
        var file = loadText(plan, xml);
        assertEquals(List.of("missing"), values(file, plan, "SELECT TID(u) FROM Unlinked u"));
        assertEquals(List.of("Parent"), values(file, plan, "SELECT ownerName FROM Linked LIMIT 1"));
        assertEquals(List.of("0"), values(file, plan, "SELECT COUNT(*) FROM ONLY Linked"));
        assertEquals(List.of("i1"), values(file, plan, "SELECT TID(v) FROM Linked v WHERE v == THIS"));
        assertEquals(List.of("second", "first"), values(file, plan, "SELECT d->label FROM Linked l EXPAND l->details AS d"));
        assertEquals(List.of("Parent", "Parent"), values(file, plan,
                "SELECT d->PARENT->parent->title FROM Linked l EXPAND l->details AS d WHERE d->PARENT == l"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT parent FROM Linked", 10));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query("SELECT CLASSNAME(l), ownerName FROM Linked l", QueryOptions.defaults(), RUN)) {
            assertTrue(rows.next());
            assertEquals("Reference24.Data.Special", rows.getString(0));
            assertTrue(rows.occurrence(1).orElseThrow().valuePath().endsWith("Parent.title"));
            assertTrue(rows.occurrence().orElseThrow().sourcePosition() != rows.occurrence(1).orElseThrow().sourcePosition());
        }
    }

    @Test
    void selectsProjectedMembersAndInspectsTheBaseOccurrence() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili")).replace("  END Data;", """
                    VIEW Selected PROJECTION OF i~Item;
                      WHERE DEFINED(i->count) AND (NOT (DEFINED(i->parent)) OR DEFINED(i->parent->title));
                      = amount := i->count; label := i->required;
                    END Selected;
                    VIEW Calculated PROJECTION OF i~Item; = doubled := i->count + i->count; END Calculated;
                  END Data;"""));
        var file = loadText(plan, Files.readString(fixture("simple.xtf")).replace("</Data>",
                "<Item i:tid='other'><required>yes</required></Item></Data>"));
        assertEquals(List.of("i1"), values(file, plan, "SELECT TID(s) FROM Reference24.Data.Selected s"));
        assertEquals(List.of("0"), values(file, plan, "SELECT COUNT(*) FROM Selected WHERE IS_DUPLICATE(label)"));
        assertEquals(List.of("amount", "label"), completionTexts(plan, "SELECT s->|x FROM Selected s"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT count FROM Selected", 10));
        assertTrue(assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT * FROM Calculated", 10))
                .getMessage().contains("Unsupported"));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query("SELECT s->*, CLASSNAME(s), BID(s) FROM Selected s LIMIT 1", QueryOptions.defaults(), RUN)) {
            assertTrue(rows.next());
            assertEquals(new BigDecimal("3"), rows.getDecimal(0));
            assertEquals("yes", rows.getString(1));
            assertEquals("Reference24.Data.Item", rows.getString(2));
            assertEquals("b1", rows.getString(3));
            assertTrue(rows.occurrence().isPresent());
            assertTrue(rows.sourceValue(0).isPresent());
        }
    }

    @Test
    void explainsBindingErrorsInTheirModelAndElementContext() throws Exception {
        var plan = plan("Reference24");
        for (var example : Map.of(
                "SELECT coutn FROM Item", "Did you mean count?",
                "SELECT * FROM ITEm", "Did you mean Item?",
                "SELECT p->itmes FROM Parent p", "Did you mean items?",
                "SELECT p->items->count FROM Parent p", "multi-valued role with cardinality 0..*",
                "SELECT details->label FROM Item", "LIST with cardinality 0..2",
                "SELECT * FROM Item WHERE details->label == \"x\"", "Use EXISTS",
                "SELECT * FROM Item WHERE EXISTS(details[lable == \"x\"])", "Did you mean label?",
                "SELECT count, COUNT(*) FROM Item", "GROUP BY ALL",
                "SELECT * FROM Item WHERE COUNT(*) > 1", "HAVING").entrySet()) {
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, example.getKey(), 10));
            assertTrue(error.getMessage().contains(example.getValue()), error::getMessage);
        }
    }

    static List<String> corrected(TransferPlan plan, String text) {
        var problem = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, text, 5));
        assertEquals(Iql.Code.BINDING, problem.code());
        assertEquals(problem.corrections(), assertThrows(Iql.QueryException.class,
                () -> Iql.compile(plan, text, 5)).corrections());
        return problem.corrections().stream().map(correction -> {
            var result = new StringBuilder(text);
            for (var edit : correction.edits().reversed()) result.replace(edit.start(), edit.end(), edit.replacement());
            Iql.compile(plan, result.toString(), 5);
            return result.toString();
        }).toList();
    }

    @Test
    void offersLocalCorrectionsInOriginalUtf16Offsets() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("END Reference24.", "TOPIC More = CLASS Item = tag : TEXT; END Item; END More; END Reference24."));
        String query = "SELECT /* 🏠 */ titEL FROM Parent";
        var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 5));
        assertEquals("titEL", query.substring(error.start(), error.end()));
        assertEquals(List.of(query.replace("titEL", "title")), corrected(plan, query));
        assertThrows(UnsupportedOperationException.class, () -> error.corrections().clear());
        assertThrows(UnsupportedOperationException.class, () -> error.corrections().getFirst().edits().clear());
        assertThrows(IllegalArgumentException.class, () -> new Iql.Correction("ambiguous", List.of(
                new Iql.TextEdit(1, 4, "x"), new Iql.TextEdit(2, 3, "y"))));
        assertEquals(List.of("SELECT * FROM Data.Item", "SELECT * FROM More.Item"),
                corrected(plan, "SELECT * FROM Item"));
        assertEquals(List.of("SELECT title, COUNT(*) AS n FROM Parent WHERE DEFINED(title) GROUP BY ALL !! rows\nORDER BY n;"),
                corrected(plan, "SELECT title, COUNT(*) AS n FROM Parent WHERE DEFINED(title) !! rows\nORDER BY n;"));
        assertEquals(List.of("SELECT * FROM Parent WHERE EXISTS(items[THIS->count > 0])"),
                corrected(plan, "SELECT * FROM Parent WHERE EXISTS(items[THSI->count > 0])"));
    }

    @Test
    void distinguishesExpandingRowsFromFindingMatchingOwners() throws Exception {
        var plan = plan("Reference24");
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf"))
                .replace("</Data>", "<Item i:tid=\"none\"/></Data>"));
        var choices = corrected(plan, "SELECT e->details->label, e->count FROM Item e /* keep */");
        assertEquals(List.of("SELECT e2->label, e->count FROM Item e EXPAND e->details AS e2 /* keep */",
                "SELECT e2->label, e->count FROM Item e LEFT EXPAND e->details AS e2 /* keep */"), choices);
        assertEquals(List.of("second", "first"), values(file, plan, choices.getFirst()));
        assertEquals(java.util.Arrays.asList("second", "first", null), values(file, plan, choices.getLast()));
        String filter = "SELECT TID(i) FROM Item i WHERE i->details->label == \"first\"";
        var exists = corrected(plan, filter);
        assertEquals(List.of("SELECT TID(i) FROM Item i WHERE EXISTS(i->details[label == \"first\"])"), exists);
        assertEquals(List.of("i1"), values(file, plan, exists.getFirst()));
        assertEquals(List.of(), corrected(plan, filter + " OR i->details->label == \"second\""));
        assertEquals(List.of(), corrected(plan, "SELECT i->/* keep */details->label FROM Item i"));
    }

    @Test
    void includesTheWholeUpperBranchInAnOrderedModelRange() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = COORD", """
                            Cover = (road(main,side(north,south)),park) ORDERED;
                            Tree = ALL OF Cover;
                            P = COORD""")
                .replace("      required :", "      cover : Cover; node : Tree; required :"));
        var file = loadText(plan, Files.readString(fixture("simple.xtf")).replace("</Data>", """
                <Item i:tid="a"><cover>road.side.south</cover><node>road.side</node></Item>
                <Item i:tid="b"><cover>park</cover><node>road</node></Item>
                <Item i:tid="c"><cover>road.unknown</cover></Item>
                </Data>"""));
        assertEquals(List.of("a"), values(file, plan,
                "SELECT TID(THIS) FROM Item WHERE INTERLIS.inEnumRange(cover, #road.main, node)"));
        assertEquals(List.of("a"), values(file, plan,
                "SELECT TID(THIS) FROM Item WHERE INTERLIS.inEnumRange(cover, #road, #road.side)"));
        assertEquals(List.of("2"), values(file, plan,
                "SELECT COUNT(*) FROM Item WHERE INTERLIS.isEnumSubVal(cover, #road) IS UNKNOWN"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                "SELECT INTERLIS.inEnumRange(node, #road, #park) FROM Item", 5));
        assertEquals(List.of("side"), completionTexts(plan,
                "SELECT INTERLIS.inEnumRange(cover, #road, #road.s|) FROM Item"));
    }

    @Test
    void filtersEffectiveEnumerationBranchesAndGroupsByRoot() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = COORD", """
                            Cover = (road(main,side(north,south)),roads);
                            ExtendedCover EXTENDS Cover = (road(bridge));
                            Tree = ALL OF ExtendedCover;
                            P = COORD""")
                .replace("      required :", "      cover : ExtendedCover; node : Tree; required :"));
        var xml = Files.readString(fixture("simple.xtf")).replace("</Data>", """
                <Item i:tid="a"><cover>road.main</cover><node>road</node></Item>
                <Item i:tid="b"><cover>road.side.north</cover><node>road.side</node></Item>
                <Item i:tid="c"><cover>road.bridge</cover></Item>
                <Item i:tid="d"><cover>roads</cover></Item>
                <Item i:tid="u"><cover>road.side.south</cover></Item>
                </Data>
                """);
        var file = directory.resolve("cover.duckdb");
        // XTF 2.4 cannot encode an explicit undefined value.
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
             var transfer = new TransferReader(plan) {
                 @Override protected Optional<TransferEvent> readEvent(CancellationToken token) {
                     return reader.readNext(token).map(event -> {
                         if (!(event instanceof TransferEvent.ObjectEvent row)) return event;
                         var item = row.object();
                         var fields = item.data().values();
                         var undefined = new TransferValue.Enumeration(List.of("road", "side", "south"));
                         if (!fields.containsValue(undefined)) return event;
                         var data = new TransferValue.Structured(item.type(),
                                 Map.of(fields.keySet().iterator().next(), TransferValue.Undefined.INSTANCE));
                         return new TransferEvent.ObjectEvent(new TransferObject(item.identity(), data),
                                 row.operation(), row.consistency());
                     });
                 }
                 @Override protected void release() { }
             }) {
            store.importTransfer(transfer, RUN, DuckDbStore.ImportMode.INSPECT);
        }
        assertEquals(List.of("2"), values(file, plan,
                "SELECT COUNT(*) FROM Item WHERE INTERLIS.isEnumSubVal(cover, node)"));
        assertEquals(List.of("1"), values(file, plan,
                "SELECT COUNT(*) FROM Item WHERE INTERLIS.isEnumSubVal(node, #road)"));
        assertEquals(List.of("0"), values(file, plan,
                "SELECT COUNT(*) FROM Item WHERE INTERLIS.inEnumRange(cover, #road, #roads)"));
        assertEquals(List.of("2"), values(file, plan,
                "SELECT COUNT(*) FROM Item WHERE INTERLIS.isEnumSubVal(cover, #road) IS UNKNOWN"));
        assertEquals(List.of("side"), completionTexts(plan, "SELECT INTERLIS.isEnumSubVal(cover, #road.s|) FROM Item"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                "SELECT INTERLIS.isEnumSubVal(cover, #bad) FROM Item", 5));
        assertEquals(List.of("road.main", "road.side.north", "road.bridge"), values(file, plan, """
                SELECT cover AS art, ENUM_ROOT(art) AS root, ENUM_DEPTH(art)
                FROM Item WHERE root == "road" ORDER BY ENUM_ORDER(art)
                """));
        assertEquals(List.of("road.main", "road.side.north", "road.bridge"), values(file, plan, """
                SELECT COALESCE(cover, #roads) AS art, ENUM_ROOT(art) AS root
                FROM Item WHERE root == "road" ORDER BY ENUM_ORDER(art)
                """));
        assertEquals(List.of("1", "2", "4", "5"), values(file, plan, """
                SELECT ENUM_ORDER(cover) AS rank FROM Item WHERE DEFINED(cover) ORDER BY rank
                """));
        assertEquals(List.of("road.main", "road.side.north", "road.bridge", "roads"), values(file, plan,
                "SELECT cover FROM Item WHERE DEFINED(cover) GROUP BY cover ORDER BY cover"));
        assertEquals(values(file, plan, "SELECT node FROM Item ORDER BY ENUM_ORDER(node) DESC"),
                values(file, plan, "SELECT node FROM Item ORDER BY node DESC"));
        assertEquals(List.of("1", "3"), values(file, plan,
                "SELECT ENUM_ORDER(node) FROM Item WHERE node IN #road"));
        assertEquals(java.util.Collections.singletonList(null), values(file, plan,
                "SELECT ENUM_ORDER(cover) FROM Item WHERE cover IS UNDEFINED"));
        assertEquals(List.of("road.main", "road.side.north", "road.bridge", "roads"), values(file, plan, """
                SELECT cover, COUNT(*) FROM Item WHERE DEFINED(cover) GROUP BY ALL ORDER BY ENUM_ORDER(cover)
                """));
        String select = "SELECT TID(i) FROM Item i WHERE ";
        assertEquals(List.of("a", "b", "c"), values(file, plan, select + "cover IN #road"));
        assertEquals(List.of("b"), values(file, plan, select + "cover IN #road.side"));
        assertEquals(List.of("d"), values(file, plan, select + "cover NOT IN #road"));
        assertEquals(List.of("u"), values(file, plan, select + "cover IS UNDEFINED"));
        assertEquals(java.util.Collections.singletonList(null), values(file, plan,
                "SELECT ENUM_DEPTH(cover) FROM Item WHERE cover IS UNDEFINED"));
        assertEquals(List.of("road"), values(file, plan, "SELECT ENUM_PARENT(node) FROM Item WHERE node == #road.side"));
        assertEquals(List.of("a", "b"), values(file, plan, select + "node IN #road"));
        assertEquals(List.of("a"), values(file, plan, select + "node == #road"));
        var branch = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, select + "cover == #road", 5));
        assertTrue(branch.getMessage().contains("Use IN #road"), branch::getMessage);
        var typo = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, select + "cover == #road.mian", 5));
        assertTrue(typo.getMessage().contains("road.main"), typo::getMessage);
        assertEquals(List.of(select + "cover == #road.main"), corrected(plan, select + "cover == #road.mian"));
        assertEquals(List.of(select + "cover IN #road"), corrected(plan, select + "cover==#road"));
        assertEquals(List.of(select + "cover NOT IN #road"), corrected(plan, select + "cover <> #road"));
        assertEquals(List.of("a"), values(file, plan, select + "cover IN (#road.main)"));
        assertEquals(List.of("road"), values(file, plan, """
                SELECT ENUM_ROOT(cover) AS cat FROM Item GROUP BY cat HAVING COUNT(*) == 3
                """));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query(select + "cover IN :category", QueryOptions.defaults()
                     .withParameters(Map.of("category", new Iql.EnumValue("road.bridge"))), RUN)) {
            assertTrue(rows.next());
            assertEquals("c", rows.getString(0));
            assertFalse(rows.next());
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query(select + "INTERLIS.isEnumSubVal(cover, :node)", QueryOptions.defaults()
                     .withParameters(Map.of("node", new Iql.EnumValue("road.side"))), RUN)) {
            assertTrue(rows.next());
            assertEquals("b", rows.getString(0));
            assertFalse(rows.next());
        }
        assertEquals(List.of("side"), completionTexts(plan, select + "cover NOT IN #road.si|"));
        assertTrue(completionTexts(plan, "SELECT ENUM_ROOT(i->|) FROM Item i").contains("cover"));
        for (var wrong : List.of("cover == #road", "cover IN (#road)", "cover IN #road.typo",
                "count IN #road", "ENUM_ROOT(count) == \"road\"")) {
            assertEquals(Iql.Code.BINDING, assertThrows(Iql.QueryException.class,
                    () -> Iql.compile(plan, select + wrong, 20)).code());
        }
    }

    @Test
    void navigatesEnumerationLevelsIncludingUnknownPathsAndRepeatedLeafNames() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = COORD", "    Cover = (road(side(north),main),park(north),water);\n    P = COORD")
                .replace("    label :", "    art : Cover; label :")
                .replace("      required :", "      cover : Cover; required :"));
        var file = loadText(plan, Files.readString(fixture("simple.xtf")).replace("</Data>", """
                <Item i:tid="a"><cover>road.side.north</cover>
                  <details><Detail><art>park.north</art></Detail></details></Item>
                <Item i:tid="b"><cover>water</cover></Item>
                <Item i:tid="c"><cover>unknown.path</cover></Item>
                <Item i:tid="d"><cover>park.north</cover></Item>
                </Data>
                """));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query("""
                     SELECT ENUM_DEPTH(cover), ENUM_NAME(cover), ENUM_PARENT(cover),
                            ENUM_LEVEL(cover, :level), ENUM_LEVEL(cover, 1), ENUM_LEVEL(cover, 9)
                     FROM Item
                     """, QueryOptions.defaults().withParameters(Map.of("level", 2)), RUN)) {
            assertTrue(rows.next());
            for (int i = 0; i < 6; i++) assertNull(rows.getObject(i));
            assertTrue(rows.next());
            assertEquals(new BigDecimal("3"), rows.getDecimal(0));
            assertEquals("north", rows.getString(1));
            assertEquals("road.side", rows.getString(2));
            assertEquals("road.side", rows.getString(3));
            assertEquals("road", rows.getString(4));
            assertEquals("road.side.north", rows.getString(5));
            assertTrue(rows.next());
            assertEquals("water", rows.getString(1));
            assertNull(rows.getObject(2));
            assertEquals("water", rows.getString(3));
            assertTrue(rows.next());
            assertEquals("unknown", rows.getString(2));
            assertEquals("path", rows.getString(1));
        }
        assertEquals(List.of("north"), values(file, plan,
                "SELECT ENUM_NAME(cover) FROM Item GROUP BY ALL HAVING COUNT(*) == 2"));
        assertEquals(List.of("a"), values(file, plan, """
                SELECT TID(i) FROM Item i WHERE EXISTS(details[ENUM_DEPTH(art) > 1])
                    AND ALL(details WHERE ENUM_PARENT(art) == "park")
                """));
        assertEquals(List.of("1"), values(file, plan, """
                SELECT COUNT_IF(ENUM_LEVEL(cover, 1) <> ENUM_LEVEL(cover, 2) AND ENUM_DEPTH(cover) > 2) FROM Item
                """));
        for (String level : List.of("0", "-1", "1.1", "2147483648", "\"2\"")) {
            var query = "SELECT ENUM_LEVEL(cover, " + level + ") FROM Item";
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 5));
            assertEquals(level, query.substring(error.start(), error.end()));
        }
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT ENUM_LEVEL(cover, :n) FROM Item",
                5, Map.of("n", new BigDecimal("1.2"))));
        for (var fn : List.of("ENUM_PARENT", "ENUM_NAME", "ENUM_DEPTH", "ENUM_LEVEL")) {
            var fields = completionTexts(plan, "SELECT " + fn + "(i->|) FROM Item i");
            assertTrue(fields.contains("cover"));
            assertFalse(fields.contains("count"));
        }
    }

    @Test
    void ordersLargeDomainsByModelPositionWithoutSplittingGroups() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = COORD", "    Cover (FINAL) = (z,y,x,w,v,u,t,s,r,q,p,a);\n    P = COORD")
                .replace("      required :", "      art : Cover; required :"));
        var file = loadText(plan, Files.readString(fixture("simple.xtf")).replace("</Data>", """
                <Item i:tid="a1"><art>a</art></Item>
                <Item i:tid="a2"><art>a</art></Item>
                <Item i:tid="z"><art>z</art></Item>
                <Item i:tid="x"><art>x</art></Item>
                <Item i:tid="foreign"><art>other</art></Item>
                </Data>
                """));
        assertEquals(List.of("z", "x", "a", "a", "other"), values(file, plan,
                "SELECT art FROM Item WHERE DEFINED(art) ORDER BY art, TID(THIS)"));
        assertEquals(List.of("z", "x", "a", "other"), values(file, plan,
                "SELECT art AS category, COUNT(*) FROM Item WHERE DEFINED(art) GROUP BY ALL ORDER BY category"));
        assertEquals(List.of("a", "x", "z", "other"), values(file, plan,
                "SELECT DISTINCT art FROM Item WHERE DEFINED(art) ORDER BY art DESC"));
        for (var sort : List.of("COALESCE(category, #x)", "ENUM_ORDER(COALESCE(category, #x))")) {
            assertEquals(List.of("z", "x", "a", "other"), values(file, plan,
                    "SELECT art AS category, COUNT(*) FROM Item WHERE DEFINED(art) GROUP BY ALL ORDER BY " + sort));
        }
        assertEquals(List.of("z", "x", "a", "other"), values(file, plan,
                "SELECT DISTINCT COALESCE(art, #x) AS category FROM Item ORDER BY category"));
        assertEquals(List.of("z", "x", "a", "other"), values(file, plan, """
                SELECT art, COUNT(*) FROM Item WHERE DEFINED(art) GROUP BY ALL ORDER BY ENUM_ORDER(art)
                """));
        assertEquals(List.of("a", "x", "z", "other"), values(file, plan, """
                SELECT DISTINCT art FROM Item WHERE DEFINED(art) ORDER BY ENUM_ORDER(art) DESC
                """));
        assertEquals(List.of("2"), values(file, plan, """
                SELECT COUNT(*) FROM Item WHERE ENUM_ORDER(art) > 10 GROUP BY ENUM_ORDER(art)
                """));
        assertEquals(List.of("4"), values(file, plan, "SELECT COUNT(ENUM_ORDER(art)) FROM Item"));
        assertEquals(List.of("1", "3", "12", "12"), values(file, plan, """
                SELECT ENUM_ORDER(art) AS n FROM Item WHERE ENUM_ORDER(art) > 0 ORDER BY n
                """));
        assertEquals(List.of("a", "other", "x", "z"), values(file, plan, """
                SELECT art FROM Item WHERE DEFINED(art) GROUP BY ALL ORDER BY ENUM_NAME(art)
                """));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                "SELECT count FROM Item GROUP BY ALL ORDER BY ENUM_ORDER(art)", 5));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT ENUM_ORDER(count) FROM Item", 5));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT art FROM Item WHERE art < #x", 5));
        assertTrue(completionTexts(plan, "SELECT ENUM_ORDER(i->|) FROM Item i").contains("art"));
    }

    @Test
    void respectsDeclaredCircularAndOrderedEnumerationsInXtf23() throws Exception {
        var dir = fixture("Reference24.ili").getParent().resolveSibling("ili23");
        var plan = plan("Reference23", Files.readString(dir.resolve("Reference23.ili"))
                .replace("      UNIQUE code;", """
                            season : (winter, spring, summer, autumn) CIRCULAR;
                            priority : (high, medium, low) ORDERED;
                            UNIQUE code;"""));
        var xml = Files.readString(dir.resolve("identity.xtf")).replace("<parent REF=",
                "<season>autumn</season><priority>high</priority><parent REF=");
        var file = directory.resolve("order23.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf23Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        assertEquals(List.of("1"), values(file, plan,
                "SELECT COUNT(*) FROM Item WHERE priority < #low AND priority BETWEEN #high AND #medium"));
        assertEquals(List.of("0"), values(file, plan,
                "SELECT COUNT(*) FROM Item WHERE priority NOT BETWEEN #high AND #low"));
        assertEquals(List.of("1"), values(file, plan,
                "SELECT COUNT(*) FROM Item WHERE INTERLIS.inEnumRange(priority, #high, #medium)"));
        assertEquals(List.of("0"), values(file, plan,
                "SELECT COUNT(*) FROM Item WHERE INTERLIS.inEnumRange(priority, #low, #high)"));
        assertEquals(List.of("autumn"), values(file, plan,
                "SELECT season FROM Item WHERE DEFINED(season) ORDER BY season, priority"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT season > #winter FROM Item", 5));
        assertEquals(List.of("4"), values(file, plan, "SELECT ENUM_ORDER(season) FROM Item WHERE DEFINED(season)"));
        assertEquals(List.of("1"), values(file, plan, "SELECT ENUM_ORDER(priority) FROM Item WHERE DEFINED(priority)"));
    }

    @Test
    void sharesRowPositionsAndStatesWithoutTransferringConstantPaths() throws Exception {
        var plan = plan("Reference24");
        var file = loadText(plan, Files.readString(fixture("simple.xtf"))
                .replace("</Data>", "<Item i:tid=\"i2\"><required>abc</required></Item></Data>"));
        String query = "SELECT TID(i), i->required, i->count, i->count AS again FROM Item i";
        var program = Iql.prepare(plan, query, 100, Map.of());
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var connection = store.duplicateForQuery();
             var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery(program.cursorSql())) {
                // Four values, one position, two states. The repeated count shares its metadata.
                assertEquals(7, rows.getMetaData().getColumnCount());
            }
            try (var result = store.query(query, QueryOptions.defaults(), RUN)) {
                assertTrue(result.next());
                assertEquals(new ExplorerQueries.Occurrence(2, ""), result.occurrence().orElseThrow());
                assertTrue(result.occurrence(0).isEmpty());
                assertEquals(QueryCursor.State.VALUE, result.state(0));
                assertEquals(new ExplorerQueries.Occurrence(2, "/Reference24.Data.Item.count"),
                        result.occurrence(2).orElseThrow());
                assertEquals(result.occurrence(2), result.occurrence(3));
                assertEquals("3", assertInstanceOf(TransferValue.NumberValue.class, result.sourceValue(3).orElseThrow()).lexeme());
                assertTrue(result.next());
                assertEquals(new ExplorerQueries.Occurrence(3, "/Reference24.Data.Item.required"),
                        result.occurrence(1).orElseThrow());
                assertEquals(new TransferValue.Text("abc"), result.sourceValue(1).orElseThrow());
                assertEquals(QueryCursor.State.MISSING, result.state(2));
                assertEquals(QueryCursor.State.MISSING, result.state(3));
                assertTrue(result.sourceValue(2).isEmpty());
                assertTrue(result.occurrence(3).isEmpty());
                assertFalse(result.next());
            }
        }
    }

    @Test
    void readsTheEffectiveAttributePathForEachConcreteClass() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    ASSOCIATION Link =", """
                        CLASS Special EXTENDS Item =
                          count (EXTENDED) : 0..9;
                        END Special;
                        ASSOCIATION Link ="""));
        var file = loadText(plan, Files.readString(fixture("simple.xtf")).replace("</Data>", """
                <Special i:tid="sub"><required>abc</required><count>8</count></Special></Data>
                """));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var result = store.query("SELECT count FROM Item", QueryOptions.defaults(), RUN)) {
            assertTrue(result.next());
            assertEquals("/Reference24.Data.Item.count", result.occurrence(0).orElseThrow().valuePath());
            assertEquals("3", assertInstanceOf(TransferValue.NumberValue.class, result.sourceValue(0).orElseThrow()).lexeme());
            assertTrue(result.next());
            assertEquals("/Reference24.Data.Special.count", result.occurrence(0).orElseThrow().valuePath());
            assertEquals("8", assertInstanceOf(TransferValue.NumberValue.class, result.sourceValue(0).orElseThrow()).lexeme());
            assertFalse(result.next());
        }
    }

    @Test
    void preservesPreviewGeometryColumnsAndSharesCursorOriginsAcrossProjections() throws Exception {
        var plan = plan("Reference24");
        var file = loadText(plan, Files.readString(fixture("geometry.xtf"))
                .replace("</Data>", "<Item i:tid=\"empty\"/></Data>"));
        assertEquals(List.of("PROJECTION_ERROR", "MISSING"), values(file, plan, """
                SELECT STATE(trace) FROM Item WHERE STATE(trace) IN ("MISSING", "PROJECTION_ERROR")
                """));
        String query = "SELECT TID(i), i->shape, i->trace, i->shape AS again FROM Item i";
        var compiled = Iql.compile(plan, query, 100);
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var connection = store.duplicateForQuery();
             var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery(compiled.previewSql())) {
                assertEquals(List.of(1, 2, 3), compiled.geometryColumns());
                assertTrue(compiled.occurrenceColumns());
                assertEquals(18, rows.getMetaData().getColumnCount());
                assertTrue(rows.next());
                assertEquals("/Reference24.Data.Item.shape", rows.getString(6));
                assertEquals("/Reference24.Data.Item.trace", rows.getString(10));
                assertTrue(rows.getString(12).contains("explicit radius"));
                assertEquals(rows.getString(6), rows.getString(14));
                assertEquals(1, rows.getLong(17));
                assertEquals("", rows.getString(18));
            }
            try (var result = store.query(query, QueryOptions.defaults(), RUN)) {
                assertTrue(result.next());
                assertEquals(result.geometry(1), result.geometry(3));
                assertEquals("POLYGON", result.geometry(3).orElseThrow().geometryType().orElseThrow());
                assertEquals(QueryCursor.State.PROJECTION_ERROR, result.state(2));
                assertEquals(result.occurrence(2).orElseThrow().valuePath(), result.geometry(2).orElseThrow().valuePath());
                assertTrue(result.next());
                for (int i = 1; i < 4; i++) {
                    assertEquals(QueryCursor.State.MISSING, result.state(i));
                    assertTrue(result.geometry(i).isEmpty());
                    assertTrue(result.occurrence(i).isEmpty());
                }
                assertFalse(result.next());
            }
        }
    }

    @Test
    void keepsFullValuesBeyondPreviewLimitsAndSupportsEarlyCloseAndCancellation() throws Exception {
        var plan = plan("RelationsDemo");
        String longText = "ä".repeat(2048);
        var more = IntStream.rangeClosed(1, 1001).mapToObj(i -> "<Item i:tid=\"extra" + i + "\"/>")
                .collect(Collectors.joining());
        var db = loadText(plan, Files.readString(fixture("relations-demo.xtf"))
                .replace("Item with relationships", longText + "1")
                .replace("Item with an unresolved reference", longText + "2").replace("</Data>", more + "</Data>"));
        String text = "SELECT i->title, i->details->owner->title AS parent FROM Item i";
        try (var store = DuckDbStore.openReadOnly(db, plan)) {
            var options = QueryOptions.defaults();
            var preview = execute(new ExplorerQueries(store), text);
            assertEquals(1000, preview.rows().size());
            assertTrue(preview.truncated());
            assertEquals(preview.rows().get(0).getFirst(), preview.rows().get(1).getFirst());
            try (var result = store.query(text, options, RUN)) {
                assertEquals("parent", result.columns().get(1).label());
                assertEquals(QueryCursor.Kind.TEXT, result.columns().getFirst().kind());
                assertTrue(result.next());
                assertEquals(longText + "1", result.getString(0));
                assertEquals(1, result.occurrence(1).orElseThrow().sourcePosition());
                assertEquals(2, result.occurrence().orElseThrow().sourcePosition());
                assertTrue(result.next());
                assertEquals(longText + "2", result.getObject(0));
                assertEquals(QueryCursor.State.UNKNOWN, result.state(1));
                int count = 2;
                while (result.next()) count++;
                assertEquals(1003, count);
                assertFalse(result.truncated());
                assertThrows(IllegalStateException.class, () -> result.getString(0));
            }
            try (var result = store.query(text, new QueryOptions(1, 0, Map.of()), RUN)) {
                assertTrue(result.next());
                assertFalse(result.next());
                assertTrue(result.truncated());
            }
            var stop = new AtomicBoolean();
            try (var result = store.query(text, options, stop::get)) {
                assertTrue(result.next());
                stop.set(true);
                assertThrows(OperationCancelledException.class, () -> result.sourceValue(0));
                assertThrows(OperationCancelledException.class, result::next);
            }
            assertThrows(OperationCancelledException.class, () -> store.query(text, options, stop::get));
            try (var result = store.query("SELECT DISTINCT title FROM Item WHERE title == :value",
                    options.withParameters(Map.of("value", longText + "2")), RUN)) {
                assertTrue(result.next());
                assertEquals(longText + "2", result.getString(0));
                assertTrue(result.occurrence().isEmpty());
                assertFalse(result.next());
            }
        }
    }

    @Test
    void limitsInTransferOrderOnlyWhenNoOtherOperationDeterminesThePage() throws Exception {
        var plan = plan("Reference24");
        var db = loadText(plan, Files.readString(fixture("structures-and-link.xtf"))
                .replace("</Data>", """
                        <Item i:tid="i2"><count>8</count></Item>
                        <Item i:tid="i3"><count>8</count></Item>
                        </Data>
                        """));
        try (var store = DuckDbStore.openReadOnly(db, plan)) {
            var page = new QueryOptions(1, 0, Map.of());
            String query = "SELECT TID(i), i->count FROM Item i";
            try (var result = store.query(query, page, RUN)) {
                assertTrue(result.next());
                assertEquals("i1", result.getString(0));
                assertEquals(new BigDecimal("5"), result.getDecimal(1));
                assertFalse(result.next());
                assertTrue(result.truncated());
            }
            try (var result = store.query(query + " LIMIT 1", page, RUN)) {
                assertTrue(result.next());
                assertEquals("i1", result.getString(0));
                assertFalse(result.next());
                assertFalse(result.truncated());
            }
            try (var result = store.query(query + " LIMIT 0", page, RUN)) {
                assertFalse(result.next());
                assertFalse(result.truncated());
            }
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("i2", "8")), execute(queries, query + " WHERE count > 5 LIMIT 1").rows());
            assertEquals(List.of(List.of("i3", "8")), execute(queries, query + " ORDER BY TID(i) DESC LIMIT 1").rows());
            assertEquals(List.of(List.of("8", "2")), execute(queries,
                    "SELECT count, COUNT(*) AS n FROM Item GROUP BY count ORDER BY n DESC LIMIT 1").rows());
            assertEquals(List.of(List.of("8")), execute(queries,
                    "SELECT DISTINCT count FROM Item ORDER BY count DESC LIMIT 1").rows());
        }
    }

    @Test
    void readsOriginalFieldsFromTheCurrentObjectAndTheNavigatedTarget() throws Exception {
        var plan = plan("RelationsDemo");
        try (var store = DuckDbStore.openReadOnly(loadText(plan, Files.readString(fixture("relations-demo.xtf"))), plan);
             var result = store.query("SELECT title, details->owner->title, details->owner, parent FROM Item LIMIT 2",
                     QueryOptions.defaults(), RUN)) {
            assertTrue(result.next());
            assertEquals("Parent", assertInstanceOf(TransferValue.Text.class, result.sourceValue(1).orElseThrow()).value());
            assertEquals("Item with relationships",
                    assertInstanceOf(TransferValue.Text.class, result.sourceValue(0).orElseThrow()).value());
            assertEquals(result.sourceValue(2), result.sourceValue(3));
            assertEquals("p1", assertInstanceOf(TransferValue.Reference.class, result.sourceValue(2).orElseThrow())
                    .target().value());
            assertTrue(result.next());
            assertEquals("Item with an unresolved reference",
                    assertInstanceOf(TransferValue.Text.class, result.sourceValue(0).orElseThrow()).value());
            assertEquals(QueryCursor.State.UNKNOWN, result.state(1));
            assertTrue(result.occurrence(1).isEmpty());
            assertTrue(result.sourceValue(1).isEmpty());
            assertEquals("p404", assertInstanceOf(TransferValue.Reference.class, result.sourceValue(2).orElseThrow())
                    .target().value());
            assertTrue(result.sourceValue(3).isEmpty());
            assertFalse(result.next());
            assertThrows(IllegalStateException.class, () -> result.sourceValue(0));
        }
    }

    @Test
    void preservesMalformedLexemesAndSeparatesImpossibleDatesFromMissingDates() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("count : 0..10;", "count : 0..10;\n      day : INTERLIS.XMLDate;\n      active : BOOLEAN;"));
        var data = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<count>5</count>", "<count>abc</count><day>2026-02-30</day>")
                .replace("</Data>", """
                        <Item i:tid="empty"/>
                        <Item i:tid="ok"><count>5.10</count><day>2026-02-28</day><active>true</active></Item>
                        </Data>
                        """);
        var file = directory.resolve("inspect.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN, DuckDbStore.ImportMode.INSPECT);
        }
        assertEquals(List.of("1", "1", "1"), values(file, plan,
                "SELECT DISTINCT COUNT(*) AS n, day FROM Item GROUP BY day"));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            assertEquals(List.of(List.of("INVALID", "1"), List.of("MISSING", "1"), List.of("VALUE", "1")),
                    execute(new ExplorerQueries(store), """
                    SELECT STATE(day) AS status, COUNT(*) FROM Item GROUP BY STATE(day) ORDER BY status
                    """).rows());
            assertEquals(List.of(List.of("count", "1", "1", "1", "1"), List.of("day", "1", "1", "1", "1")),
                    execute(new ExplorerQueries(store), """
                            SELECT name, value_count, missing_count, invalid_count, distinct_count
                            FROM (PROFILE Item) WHERE name IN ("day", "count") ORDER BY name
                            """).rows());
            try (var result = store.query("SELECT day, count FROM Item WHERE day IS INVALID AND count IS INVALID",
                    QueryOptions.defaults(), RUN)) {
                assertTrue(result.next());
                assertEquals(QueryCursor.State.INVALID, result.state(0));
                assertNull(result.getDate(0));
                assertEquals("2026-02-30", assertInstanceOf(TransferValue.Text.class, result.sourceValue(0).orElseThrow()).value());
                assertEquals("abc", assertInstanceOf(TransferValue.Invalid.class, result.sourceValue(1).orElseThrow()).lexeme());
                assertFalse(result.next());
            }
            var day = LocalDate.of(2026, 2, 28);
            try (var result = store.query("SELECT day, count, active FROM Item WHERE day == :d AND count > :min AND active == :yes",
                    QueryOptions.defaults().withParameters(Map.of("d", day, "min", new BigDecimal("5.01"), "yes", true)), RUN)) {
                assertTrue(result.next());
                assertEquals(day, result.getDate(0));
                assertEquals(new BigDecimal("5.1"), result.getDecimal(1));
                assertTrue(result.columns().get(1).modelType().isPresent());
                assertEquals("5.10", assertInstanceOf(TransferValue.NumberValue.class, result.sourceValue(1).orElseThrow()).lexeme());
                assertEquals(true, result.getBoolean(2));
                assertFalse(result.next());
            }
            var queries = new ExplorerQueries(store);
            assertEquals(execute(queries, "SELECT day, COUNT(*) FROM Item GROUP BY day").rows(),
                    execute(queries, "SELECT day, COUNT(*) FROM Item GROUP BY ALL").rows());
            try (var result = store.query("SELECT day, COUNT(*) FROM Item GROUP BY day", QueryOptions.defaults(), RUN)) {
                var states = new ArrayList<QueryCursor.State>();
                while (result.next()) {
                    states.add(result.state(0));
                    assertEquals(BigDecimal.ONE, result.getDecimal(1));
                }
                assertEquals(3, states.size());
                assertTrue(states.containsAll(List.of(QueryCursor.State.MISSING, QueryCursor.State.INVALID, QueryCursor.State.VALUE)));
            }
        }
    }

    @Test
    void bindsPolymorphicSourcesAndReportsDecimalLimitsWithoutRoundingInputs() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    ASSOCIATION Link =", "    CLASS Special EXTENDS Item = END Special;\n    ASSOCIATION Link ="));
        var db = loadText(plan, Files.readString(fixture("structures-and-link.xtf"))
                .replace("</Data>", """
                        <Special i:tid="sub"><count>10.1</count></Special>
                        <Item i:tid="negative"><count>-2</count></Item>
                        <Item i:tid="tiny"><count>1e-25</count></Item>
                        </Data>
                        """));
        assertEquals(List.of("3"), values(db, plan, "SELECT COUNT(*) FROM ONLY Item"));
        assertEquals(List.of("Reference24.Data.Item", "Reference24.Data.Special"), values(db, plan,
                "SELECT DISTINCT CLASSNAME(i) AS type FROM Item i ORDER BY type"));
        var options = QueryOptions.defaults();
        try (var store = DuckDbStore.openReadOnly(db, plan)) {
            try (var result = store.query("""
                    SELECT MIN(count), MAX(count), SUM(count), AVG(count), COUNT(*)
                    FROM Item i WHERE TID(i) <> :except
                    """, options.withParameters(Map.of("except", "tiny")), RUN)) {
                assertTrue(result.next());
                assertEquals(new BigDecimal("-2"), result.getDecimal(0));
                assertEquals(new BigDecimal("10.1"), result.getDecimal(1));
                assertEquals(new BigDecimal("13.100000000000000000"), result.getDecimal(2));
                assertEquals(new BigDecimal("4.366666666666666667"), result.getDecimal(3));
                assertEquals(new BigDecimal("3"), result.getDecimal(4));
                assertFalse(result.next());
            }
            var error = assertThrows(Iql.QueryException.class, () -> store.query("SELECT SUM(count) FROM Item", options, RUN));
            assertEquals(Iql.Code.PRECISION, error.code());
            assertEquals(11, error.start());
            String having = "SELECT COUNT(*) FROM Item HAVING SUM(count) > 0";
            var precision = assertThrows(Iql.QueryException.class, () -> store.query(having, options, RUN));
            assertEquals(Iql.Code.PRECISION, precision.code());
            assertEquals(having.indexOf("count"), precision.start());
            assertEquals(Iql.Code.PARAMETER, assertThrows(Iql.QueryException.class, () ->
                    store.query("SELECT count FROM Item WHERE count == :missing", options, RUN)).code());
        }
    }

    @Test
    void queriesVariableWidthXtf23TimesAndPreservesTheOriginalLexeme() throws Exception {
        var dir = fixture("Reference24.ili").getParent().resolveSibling("ili23");
        var plan = plan("Reference23", Files.readString(dir.resolve("Reference23.ili"))
                .replace("      UNIQUE code;", "      stamp : INTERLIS.XMLDateTime; UNIQUE code;"));
        var xml = Files.readString(dir.resolve("identity.xtf")).replace("<parent REF=",
                "<stamp>2024-2-9T09:3:2.1</stamp><parent REF=");
        var file = directory.resolve("dates23.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf23Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query("SELECT stamp FROM Item WHERE DEFINED(stamp)", QueryOptions.defaults(), RUN)) {
            assertTrue(rows.next());
            assertEquals(java.time.LocalDateTime.parse("2024-02-09T09:03:02.100"), rows.getDateTime(0));
            assertEquals("2024-2-9T09:3:2.1", assertInstanceOf(TransferValue.Text.class, rows.sourceValue(0).orElseThrow()).value());
            assertFalse(rows.next());
        }
    }

    @Test
    void duplicateOrderPositionsAreInvalidAndRemainInspectableThroughExpand() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("subject --", "subject (ORDERED) --"));
        var xml = Files.readString(fixture("relations-demo.xtf"))
                .replace("<subject i:ref=\"i1\"/>", "<subject i:ref=\"i1\" i:order_pos=\"9\"/>")
                .replace("</Data>", """
                        <Review i:tid="r2"><subject i:ref="i2" i:order_pos="9"/><reviewer i:ref="p1"/></Review>
                        </Data>""");
        var file = loadText(plan, xml);
        assertEquals(List.of("INVALID"), values(file, plan,
                "SELECT STATE(subject[FIRST]) FROM Parent WHERE subject[9] IS INVALID"));
        assertEquals(List.of("9", "9"), values(file, plan, "SELECT pos FROM Parent EXPAND subject AS s AT pos"));
    }

    @Test
    void preservesTheOwnerOnlyForActualExpandedStructures() throws Exception {
        var dir = fixture("Reference24.ili").getParent().resolveSibling("ili23");
        var plan = plan("Reference23", Files.readString(dir.resolve("Reference23.ili")));
        var file = directory.resolve("parents.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf23Reader(plan, Files.newInputStream(dir.resolve("identity.xtf")))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query("""
                     SELECT TID(i), d->description, d->PARENT->code, d->PARENT == i,
                            TID(d->PARENT), pos, i->code
                     FROM Records.Item i LEFT EXPAND i->details AS d AT pos
                     """, QueryOptions.defaults(), RUN)) {
            for (int pos = 1; pos <= 2; pos++) {
                assertTrue(rows.next());
                assertEquals("item-1", rows.getString(0));
                assertEquals(pos == 1 ? "zéro & \\" : "alpha", rows.getString(1));
                assertEquals("same", rows.getString(2));
                assertEquals(rows.getString(6), rows.getString(2));
                assertEquals(Boolean.TRUE, rows.getObject(3));
                assertEquals("item-1", rows.getString(4));
                assertEquals(Integer.toString(pos), rows.getString(5));
                assertTrue(rows.occurrence(2).orElseThrow().valuePath().endsWith("Item.code"));
                assertEquals(new TransferValue.Text("same"), rows.sourceValue(2).orElseThrow());
            }
            assertTrue(rows.next());
            assertEquals("item-2", rows.getString(0));
            assertTrue(rows.occurrence().isPresent());
            for (int c = 1; c <= 5; c++) assertNull(rows.getObject(c));
            assertEquals("other", rows.getString(6));
            assertTrue(rows.occurrence(2).isEmpty());
            assertTrue(rows.sourceValue(2).isEmpty());
            assertFalse(rows.next());
        }
        assertEquals(List.of("item-2"), values(file, plan, """
                SELECT TID(i) FROM Item i WHERE (details[FIRST]->PARENT == i) IS UNKNOWN
                AND NOT(DEFINED(details[LAST]->PARENT->code))
                """));
    }

    @Test
    void followsTheImmediateParentAtEachListAndBagOccurrence() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("STRUCTURE Detail =", """
                        STRUCTURE Child = label : TEXT*20; END Child;
                        STRUCTURE Detail = children : BAG {0..*} OF Child;"""));
        var xml = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<Detail><label>", """
                        <Detail><children><Child><label>child</label></Child></children>
                        <children><Child><label>child</label></Child></children><label>""");
        var file = loadText(plan, xml);
        assertEquals(List.of("second", "second", "first", "first"), values(file, plan, """
                SELECT c->PARENT->label FROM Item i EXPAND i->details AS d EXPAND d->children AS c
                WHERE c->PARENT->PARENT == i AND c->PARENT->PARENT->parent->title == "Parent"
                """));
        assertEquals(List.of("i1"), values(file, plan, """
                SELECT TID(i) FROM Item i WHERE EXISTS(details[
                    label == "first" AND EXISTS(children[PARENT->label == "first" AND PARENT->PARENT == i])
                ]) AND ALL(details WHERE PARENT->count == 5)
                """));
        assertEquals(List.of("10"), values(file, plan,
                "SELECT ELEMENT_SUM(details[PARENT->required == \"yes\"]->PARENT->count) FROM Item"));
        assertEquals(List.of("2"), values(file, plan,
                "SELECT ELEMENT_COUNT(details[PARENT->parent->title == \"Parent\"]) FROM Item"));
        assertEquals(List.of("5"), values(file, plan,
                "SELECT d->PARENT->count FROM Item LEFT EXPAND details[label == \"first\"] AS d"));
        assertEquals(List.of("i1"), values(file, plan,
                "SELECT TID(PARENT) FROM Item AS PARENT WHERE (details[3]->PARENT == PARENT) IS UNKNOWN"));
    }

    @Test
    void preservesMissingAndInvalidSingleStructuresOnTheWayBack() throws Exception {
        var plan = plan("RelationsDemo");
        var xml = Files.readString(fixture("relations-demo.xtf")).replace("</Data>", """
                <Item i:tid="missing"><title>no child</title></Item>
                <Item i:tid="invalid"><title>bad child</title><details><Detail/></details></Item>
                <Item i:tid="undefined"><title>undefined child</title><details><Detail/></details></Item>
                </Data>""");
        var file = directory.resolve("single-parent.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
             var transfer = new TransferReader(plan) {
                 @Override protected Optional<TransferEvent> readEvent(CancellationToken token) {
                     return reader.readNext(token).map(event -> {
                         if (!(event instanceof TransferEvent.ObjectEvent row)) return event;
                         var item = row.object();
                         var fields = new java.util.LinkedHashMap<>(item.data().values());
                         fields.replaceAll((slot, value) -> {
                             if (!(value instanceof TransferValue.Structured child) || !child.values().isEmpty()) return value;
                             return fields.containsValue(new TransferValue.Text("bad child"))
                                     ? new TransferValue.Invalid("?", "bad detail", 1, 1) : TransferValue.Undefined.INSTANCE;
                         });
                         return new TransferEvent.ObjectEvent(new TransferObject(item.identity(),
                                 new TransferValue.Structured(item.type(), fields)), row.operation(), row.consistency());
                     });
                 }
                 @Override protected void release() { }
             }) {
            store.importTransfer(transfer, RUN, DuckDbStore.ImportMode.INSPECT);
        }
        assertEquals(List.of("i1", "i2"), values(file, plan,
                "SELECT TID(i) FROM Item i WHERE details->PARENT == i"));
        assertEquals(List.of("missing", "invalid", "undefined"), values(file, plan,
                "SELECT TID(i) FROM Item i WHERE (details->PARENT == i) IS UNKNOWN"));
        assertEquals(List.of("missing", "undefined"), values(file, plan,
                "SELECT TID(i) FROM Item i WHERE NOT(DEFINED(details->PARENT->title))"));
        assertEquals(List.of("invalid"), values(file, plan,
                "SELECT TID(i) FROM Item i WHERE DEFINED(details->PARENT->title) IS UNKNOWN"));
        assertEquals(List.of("3"), values(file, plan,
                "SELECT COUNT(*) FROM Item i WHERE STATE(details->PARENT->title) == \"UNKNOWN\""));
    }

    @Test
    void rejectsParentOutsideAnEmbeddedStructure() throws Exception {
        var plan = plan("Reference24");
        for (var path : List.of("PARENT", "parent->PARENT", "details[1]->PARENT->PARENT",
                "details[1]->PARENT[1]", "required->PARENT")) {
            String query = "SELECT /* 🏠 */ " + path + "->count FROM Item";
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 5));
            assertEquals(Iql.Code.BINDING, error.code());
            assertEquals(query.lastIndexOf("PARENT"), error.start(), query);
            assertEquals(error.start() + 6, error.end());
        }
    }

    @Test
    void limitsAndCancelsOwnerPathsWithoutLosingTheOuterAlias() throws Exception {
        var plan = plan("Reference24");
        for (var query : List.of(
                "SELECT i" + "->details[1]->PARENT".repeat(8) + "->count FROM Item i",
                "SELECT * FROM Item i WHERE " + "EXISTS(details[".repeat(17) + "PARENT == i" + "])".repeat(17))) {
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 5));
            assertEquals(Iql.Code.LIMIT, error.code(), query);
            assertTrue(error.start() > 0 && error.start() < error.end() && error.end() <= query.length());
        }

        var file = load(plan, "structures-and-link.xtf");
        String query = """
                SELECT TID(PARENT) FROM Item AS PARENT
                WHERE EXISTS(details[THIS->PARENT == PARENT AND label == "first"])
                """;
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            assertThrows(OperationCancelledException.class, () -> store.query(query, QueryOptions.defaults(), () -> true));
            try (var rows = store.query(query, QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                assertEquals("i1", rows.getString(0));
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void aFilteredOutChildHasNoReachableOwnerEvenWhenItsListIsPresent() throws Exception {
        var plan = plan("Reference24");
        var file = load(plan, "structures-and-link.xtf");
        assertEquals(List.of("i1"), values(file, plan, """
                SELECT TID(i) FROM Item i LEFT EXPAND details[PARENT->count > 5] AS d
                WHERE (d->PARENT == i) IS UNKNOWN AND DEFINED(d->PARENT->count) IS UNKNOWN
                  AND i->count == 5 AND ELEMENT_COUNT(i->details) == 2
                """));
    }

    @Test
    void reopensAndExportsTheOriginalXtf23Profile() throws Exception {
        var dir = fixture("Reference24.ili").getParent().resolveSibling("ili23");
        var plan = plan("Reference23", Files.readString(dir.resolve("Reference23.ili")));
        var file = directory.resolve("reference23.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(dir.resolve("identity.xtf"));
             var reader = new Xtf23Reader(plan, input)) {
            store.importTransfer(reader, RUN);
        }
        var output = new ByteArrayOutputStream();
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            assertEquals(TransferReader.XtfEncoding.XTF23, store.encoding().orElseThrow());
            assertEquals(List.of(List.of("same"), List.of("other")),
                    execute(new ExplorerQueries(store), "SELECT code FROM Item").rows());
            store.exportTransfer(output, RUN);
        }
        try (var reader = new Xtf23Reader(plan, new ByteArrayInputStream(output.toByteArray()))) {
            int objects = 0;
            for (var event = reader.readNext(RUN); event.isPresent(); event = reader.readNext(RUN)) {
                if (event.orElseThrow() instanceof guru.interlis.transfer.TransferEvent.ObjectEvent) objects++;
            }
            assertEquals(3, objects);
        }
    }

    @Test
    void resolvesDirectEmbeddedAndStandaloneRelationships() throws Exception {
        var plan = plan("RelationsDemo");
        Path database = load(plan, "relations-demo.xtf");
        assertEquals(List.of("Parent"), values(database, plan, """
                SELECT i->details->owner->title FROM RelationsDemo.Data.Item i WHERE i->parent->title == "Parent"
                """));
        assertEquals(List.of("Parent"), values(database, plan, """
                SELECT p->title FROM RelationsDemo.Data.Parent p
                WHERE EXISTS(p->items AS i WHERE i->title == "Item with relationships")
                """));
        assertEquals(List.of("linked"), values(database, plan, """
                SELECT l->note FROM RelationsDemo.Data.Link l WHERE l->parent->title == "Parent"
                """));
        assertEquals(List.of("reviewed"), values(database, plan, """
                SELECT r->remark FROM RelationsDemo.Data.Review r
                WHERE EXISTS(r->reviewer AS p WHERE p->title == "Parent")
                """));
        assertEquals(List.of("Item with an unresolved reference"), values(database, plan, """
                SELECT title FROM RelationsDemo.Data.Item WHERE details->owner IS UNRESOLVED
                """));
    }

    @Test
    void comparesExactNumbersAndBindsCollectionFiltersToTheirElement() throws Exception {
        var plan = plan("Reference24");
        Path database = load(plan, "structures-and-link.xtf");
        assertEquals(List.of("1"), values(database, plan, """
                SELECT COUNT(*) FROM Reference24.Data.Item i
                WHERE i->count > 4.99 AND EXISTS(i->details AS d WHERE d->label == "second")
                """));
        assertEquals(List.of("0"), values(database, plan, """
                SELECT COUNT(*) FROM Reference24.Data.Item i
                WHERE EXISTS(i->details AS d WHERE d->label == "second" AND d->label == "first")
                """));
        assertEquals(List.of("0"), values(database, plan, """
                SELECT COUNT(*) FROM Reference24.Data.Item i WHERE i->count == 5.0000000000000000001
                """));
        assertEquals(List.of("5"), values(database, plan, """
                SELECT count FROM Reference24.Data.Item WHERE count == 50e-1 ORDER BY count DESC
                """));
    }

    @Test
    void aggregatesOneCollectionStepPerOwnerWithoutMultiplyingSiblingValues() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("label : TEXT*20;", "label : TEXT*20; amount : 0..10;")
                .replace("count : 0..10;", "count : 0..10; scores : BAG {0..*} OF 0..10;"));
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf"))
                .replace("</label></Detail>", "</label><amount>1.5</amount></Detail>")
                .replace("</count>", "</count><scores>2</scores><scores>3</scores><scores>3</scores>")
                .replace("</Data>", """
                        <Parent i:tid="p2"/>
                        <Item i:tid="i2"><count>8</count><parent i:ref="p1"/></Item>
                        </Data>
                        """));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("3", "8", "2", "3")), execute(queries, """
                    SELECT ELEMENT_SUM(i->details->amount), ELEMENT_SUM(i->scores),
                           ELEMENT_MIN(i->scores), ELEMENT_MAX(i->scores)
                    FROM Item i WHERE ELEMENT_COUNT(i->scores) > 0
                    """).rows());
            assertEquals(List.of(List.of("p1", "13", "6.5", "5", "8")), execute(queries, """
                    SELECT TID(p), ELEMENT_SUM(p->items->count), ELEMENT_AVG(p->items->count),
                           ELEMENT_MIN(items->count), ELEMENT_MAX(items->count)
                    FROM Parent p WHERE ELEMENT_SUM(items->count) > 12.99
                    """).rows());
            assertEquals(List.of(List.of("13", "1")), execute(queries, """
                    SELECT ELEMENT_SUM(p->items->count) AS total, COUNT(*)
                    FROM Parent p GROUP BY total HAVING total == 13
                    """).rows());
            try (var rows = store.query("SELECT ELEMENT_SUM(items->count) FROM Parent p WHERE TID(p) == \"p2\"",
                    QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                assertEquals(QueryCursor.State.NULL, rows.state(0));
                assertFalse(rows.next());
            }
        }
        for (var path : List.of("title", "items.details.amount", "items.required")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT ELEMENT_SUM(" + path + ") FROM Parent", 10));
        }
        assertTrue(completionTexts(plan, "SELECT ELEMENT_SUM(p->items->co|) FROM Parent p").contains("count"));
        assertFalse(completionTexts(plan, "SELECT ELEMENT_SUM(i->|) FROM Item i").contains("count"));
        assertFalse(completionTexts(plan, "SELECT ELEMENT_SUM(p->items->|) FROM Parent p").contains("details"));
    }

    @Test
    void preservesDateAndDecimalExtremaAcrossRepeatedLinksAndRejectsLossySums() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("details : Detail;", "day : INTERLIS.XMLDate; amount : 0..10; details : Detail;"));
        var file = loadText(plan, Files.readString(fixture("relations-demo.xtf"))
                .replace("<details><Detail><owner i:ref=\"p1\"/>", """
                        <day>2026-02-12</day><amount>2.5</amount><details><Detail><owner i:ref="p1"/>""")
                .replace("</Data>", """
                        <Item i:tid="i3"><day>2026-02-10</day><amount>1e-22</amount></Item>
                        <Review i:tid="r2"><subject i:ref="i1"/><reviewer i:ref="p1"/></Review>
                        <Review i:tid="r3"><subject i:ref="i3"/><reviewer i:ref="p1"/></Review>
                        </Data>
                        """));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            try (var rows = store.query("""
                    SELECT ELEMENT_MIN(p->subject->day), ELEMENT_MAX(p->subject->day),
                           ELEMENT_MIN(p->subject->amount), ELEMENT_MAX(p->subject->amount),
                           ELEMENT_COUNT(p->subject) FROM Parent p
                    """, QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                assertEquals(LocalDate.of(2026, 2, 10), rows.getDate(0));
                assertEquals(LocalDate.of(2026, 2, 12), rows.getDate(1));
                assertEquals(new BigDecimal("1e-22"), rows.getDecimal(2));
                assertEquals(new BigDecimal("2.5"), rows.getDecimal(3));
                assertEquals("3", rows.getString(4));
                assertFalse(rows.next());
            }
            assertEquals(Iql.Code.PRECISION, assertThrows(Iql.QueryException.class, () -> execute(new ExplorerQueries(store),
                    "SELECT ELEMENT_SUM(p->subject->amount) FROM Parent p")).code());
        }
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT ELEMENT_AVG(subject->day) FROM Parent", 10));
    }

    @Test
    void evaluatesDecimalArithmeticInProjectionsPredicatesAndGroups() throws Exception {
        var plan = plan("Reference24");
        var file = loadText(plan, Files.readString(fixture("simple.xtf")).replace("</Data>", """
                <Item i:tid="b"><count>5.15</count></Item>
                <Item i:tid="c"/>
                </Data>
                """));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("1.65", "-5.2", "3", "10")), execute(queries, """
                    SELECT ABS((count-1)-2.5), ROUND(0-count, 1), ROUND(count+ -2e0), ROUND(count,-1)
                    FROM Item WHERE (count+1) > 5 AND (count < 6 OR count IS MISSING)
                    """).rows());
            assertEquals(List.of(List.of("4", "1")), execute(queries, """
                    SELECT count+1 AS n, COUNT(*) FROM Item GROUP BY n HAVING n == 4
                    """).rows());
            assertEquals(List.of(List.of("4", "1")), execute(queries, """
                    SELECT count + 1 AS n, COUNT(*) FROM Item GROUP BY count HAVING n - 1 == 3
                    """).rows());
            assertEquals(List.of(List.of("4", "1")), execute(queries, """
                    SELECT count + 1, COUNT(*) FROM Item GROUP BY count + 1 HAVING count + 1 == 4
                    """).rows());
            assertEquals(List.of(List.of("3.15")), execute(queries, """
                    SELECT ABS(SUM(count) - 5) FROM Item HAVING ABS(SUM(count) - 5) > 3
                    """).rows());
            try (var result = store.query("SELECT count - :delta FROM Item ORDER BY count",
                    QueryOptions.defaults().withParameters(Map.of("delta", new BigDecimal("0.001"))), RUN)) {
                assertTrue(result.next());
                assertEquals(new BigDecimal("2.999"), result.getDecimal(0));
                assertTrue(result.next());
                assertEquals(new BigDecimal("5.149"), result.getDecimal(0));
                assertTrue(result.next());
                assertEquals(QueryCursor.State.NULL, result.state(0));
            }
            for (var bad : List.of("count + 0.0000000000000000001", "count + 99999999999999999999")) {
                var problem = assertThrows(Iql.QueryException.class, () -> execute(queries, "SELECT " + bad + " FROM Item"));
                assertEquals(Iql.Code.PRECISION, problem.code());
            }
        }
        for (var bad : List.of("ABS(required)", "ROUND(count, 19)", "count + #true", "SUM(count) + count")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + bad + " FROM Item", 20));
        }
    }

    @Test
    void selectsQualifiedSlotsAndKeepsTheOwnerOfAnEmptyList() throws Exception {
        var plan = plan("Reference24");
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf"))
                .replace("</Data>", "<Item i:tid=\"empty\"/></Data>"));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            try (var rows = store.query("SELECT TID(i), i->* FROM Item i", QueryOptions.defaults(), RUN)) {
                assertEquals(List.of("TID", "required", "details", "count", "points", "trace", "traces", "shape", "shapes"),
                        rows.columns().stream().map(QueryCursor.Column::label).toList());
                assertTrue(rows.next());
                assertEquals("i1", rows.getString(0));
                assertEquals("yes", rows.getString(1));
            }
            try (var rows = store.query("""
                    SELECT TID(i), d->*, pos FROM Item i LEFT EXPAND i->details AS d AT pos
                    """, QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                assertEquals("second", rows.getString(1));
                assertEquals("1", rows.getString(2));
                assertEquals("/Reference24.Data.Item.details/0", rows.occurrence().orElseThrow().valuePath());
                assertTrue(rows.next());
                assertEquals("first", rows.getString(1));
                assertTrue(rows.next());
                assertEquals("empty", rows.getString(0));
                assertTrue(rows.occurrence(1).isEmpty());
                assertEquals(QueryCursor.State.UNKNOWN, rows.state(1));
                assertEquals(QueryCursor.State.UNKNOWN, rows.state(2));
                assertEquals(new ExplorerQueries.Occurrence(3, ""), rows.occurrence().orElseThrow());
                assertFalse(rows.next());
            }
        }
        assertEquals(List.of("first"), values(file, plan, """
                SELECT d->label FROM Item LEFT EXPAND details AS d WHERE d->label == "first"
                """));
        assertTrue(completionTexts(plan, "SELECT d->la| FROM Item LEFT EXPAND details AS d").contains("label"));
        assertTrue(completionTexts(plan, "SELECT d->| FROM Item LEFT EXPAND details AS d").contains("*"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT x->* FROM Item", 20));
    }

    @Test
    void resolvesNavigatedIdentitiesAndRetainsOwnersWithNoNavigableRoles() throws Exception {
        var plan = plan("RelationsDemo");
        var file = loadText(plan, Files.readString(fixture("relations-demo.xtf")).replace("</Data>", """
                <Parent i:tid="p2"/>
                <Review i:tid="r2"><subject i:ref="missing"/><reviewer i:ref="p2"/></Review>
                </Data>
                """));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("p1", "p1", "p1", "b1", "RelationsDemo.Data.Parent", "NULL"),
                    List.of("p404", "NULL", "NULL", "NULL", "NULL", "NULL")), execute(queries, """
                    SELECT i->details->owner, TID(i->details->owner), TID(i->parent), BID(i->parent),
                           CLASSNAME(i->parent), OID(i->parent) FROM Item i
                    """).rows());
            assertEquals(List.of(List.of("p1", "i1"), List.of("p2", "NULL")), execute(queries, """
                    SELECT TID(p), TID(i) FROM Parent p LEFT EXPAND p->subject AS i
                    """).rows());
        }
        assertTrue(completionTexts(plan, "SELECT TID(i->details->ow|) FROM Item i").contains("owner"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT TID(p->subject) FROM Parent p", 10));
    }

    @Test
    void testsClassFamiliesAndExactTypesOnAliasesAndNavigatedReferences() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("END Parent;", """
                        END Parent;
                        CLASS Child EXTENDS Parent = END Child;
                        CLASS Grandchild EXTENDS Child = END Grandchild;
                        """));
        var file = loadText(plan, Files.readString(fixture("relations-demo.xtf"))
                .replace("<Parent i:tid=", "<Grandchild i:tid=").replace("</Parent>", "</Grandchild>")
                .replace("</Data>", "<Parent i:tid=\"p2\"/><Child i:tid=\"p3\"/></Data>"));
        String select = "SELECT TID(p) FROM Parent p WHERE p IS ";
        assertEquals(List.of("p1", "p3"), values(file, plan, select + "OF Child"));
        assertEquals(List.of("p3"), values(file, plan, select + "OF ONLY RelationsDemo.Data.Child"));
        assertEquals(List.of("p2"), values(file, plan, select + "NOT OF Child"));
        assertEquals(List.of("i1"), values(file, plan, """
                SELECT TID(i) FROM Item i WHERE i->parent IS OF Child AND i->details->owner IS OF ONLY Grandchild
                """));
        assertEquals(List.of(), values(file, plan, "SELECT TID(i) FROM Item i WHERE i->details->owner IS NOT OF Child"));
        assertEquals(List.of("Grandchild"), completionTexts(plan, select + "OF ONLY Grand|"));
        assertFalse(completionTexts(plan, select + "OF |").contains("Item"));
        for (var wrong : List.of("Item", "Unknown")) {
            var statement = select + "OF " + wrong;
            var failure = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, statement, 20));
            assertEquals(Iql.Code.BINDING, failure.code());
            assertEquals(wrong, statement.substring(failure.start(), failure.end()));
        }
    }

    @Test
    void findsEverySourceOccurrenceWithACompleteDuplicateKeyBeforeExpansionAndFiltering() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    ASSOCIATION Link =", "    CLASS Special EXTENDS Item = END Special; ASSOCIATION Link ="));
        var file = loadText(plan, Files.readString(fixture("structures-and-link.xtf")).replace("</Data>", """
                <Item i:tid="b"><required>no</required><count>5.000</count></Item>
                <Special i:tid="c"><required>no</required><count>5</count></Special>
                <Item i:tid="d"><required>no</required></Item>
                <Item i:tid="e"><required>no</required></Item>
                <Item i:tid="f"><required>no</required><count>8</count></Item>
                </Data>
                """));
        String select = "SELECT TID(i) FROM Item i WHERE ";
        assertEquals(List.of("i1", "b", "c"), values(file, plan, select + "IS_DUPLICATE(count)"));
        assertEquals(List.of("b", "c"), values(file, plan, select + "IS_DUPLICATE(i->count, required)"));
        assertEquals(List.of("b"), values(file, plan, select + "TID(i) == \"b\" AND IS_DUPLICATE(count,required)"));
        assertEquals(List.of("f"), values(file, plan, select + "NOT(IS_DUPLICATE(count))"));
        assertEquals(List.of(), values(file, plan, """
                SELECT TID(i) FROM ONLY Item i WHERE IS_DUPLICATE(i->required, i->count)
                """));
        assertEquals(List.of(), values(file, plan, """
                SELECT TID(i) FROM Item i EXPAND i->details AS d WHERE IS_DUPLICATE(i->required)
                """));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query("SELECT i->* FROM Item i WHERE IS_DUPLICATE(i->count) LIMIT 1", QueryOptions.defaults(), RUN)) {
            assertTrue(rows.next());
            assertEquals(2, rows.occurrence().orElseThrow().sourcePosition());
            assertEquals("yes", rows.getString(0));
            assertFalse(rows.next());
        }
        for (var bad : List.of("IS_DUPLICATE()", "IS_DUPLICATE(details)", "IS_DUPLICATE(d->label)",
                "EXISTS(details AS x WHERE IS_DUPLICATE(x->label))")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                    "SELECT i->* FROM Item i EXPAND i->details AS d WHERE " + bad, 20));
        }
    }

    @Test
    void expandsListEntriesAndPreservesOriginalPositions() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("LIST {0..2} OF Detail", "LIST {0..12} OF Detail"));
        var positions = IntStream.rangeClosed(1, 12).boxed().toList();
        var entries = positions.stream().map(position -> "<details><Detail><label>piece-" + position
                + "</label></Detail></details>").collect(Collectors.joining("\n"));
        var input = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<details><Detail><label>second</label></Detail></details>", entries)
                .replace("<details><Detail><label>first</label></Detail></details>", "")
                .replace("</Data>", "<Item i:tid=\"empty\"><required>yes</required></Item></Data>");
        var database = loadText(plan, input);
        assertEquals(positions.stream().map(Object::toString).toList(), values(database, plan, """
                SELECT pos FROM Reference24.Data.Item EXPAND details AS d AT pos
                """));
        assertEquals(List.of("10", "2"), values(database, plan, """
                SELECT pos FROM Reference24.Data.Item AS i EXPAND i->details AS d AT pos
                WHERE required == "yes" AND (d->label == "piece-10" OR pos == 2)
                ORDER BY pos DESC LIMIT 2
                """));
        assertEquals(List.of("piece-1"), values(database, plan, """
                SELECT d->label FROM Reference24.Data.Item i EXPAND i->details AS d LIMIT 1
                """));
        assertEquals(List.of("12"), values(database, plan, """
                SELECT COUNT(*) FROM Reference24.Data.Item AS i EXPAND i->details AS d WHERE i->required == "yes"
                """));
        assertEquals(List.of("5"), values(database, plan, """
                SELECT expand->count FROM Reference24.Data.Item expand WHERE expand->count == 5
                """));
    }

    @Test
    void expandsBagDuplicatesAndRejectsPositionsOnBags() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("LIST {0..2} OF Detail", "BAG {0..2} OF Detail"));
        var transfer = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<label>first</label>", "<label>second</label>");
        var database = loadText(plan, transfer);
        assertEquals(List.of("2"), values(database, plan, """
                SELECT ELEMENT_COUNT(i->details AS d WHERE d->label == "second") FROM Item i WHERE EXISTS(i->details)
                """));
        assertEquals(List.of("second", "second"), values(database, plan, """
                SELECT d->label FROM Reference24.Data.Item i EXPAND i->details AS d
                """));
        var problem = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT pos FROM Reference24.Data.Item i EXPAND i->details AS d AT pos
                """, 100));
        assertTrue(problem.getMessage().contains("LIST"), problem::getMessage);
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT d FROM Reference24.Data.Item i EXPAND i->count AS d
                """, 100));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT i FROM Reference24.Data.Item i EXPAND i->details AS i
                """, 100));
    }

    @Test
    void bindsTypedFiltersAndTreatsAbsentValuesAsUnknown() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("count : 0..10;", """
                        count : 0..10;
                        note : TEXT*20;
                        state : (open, closed);
                        day : INTERLIS.XMLDate;
                        """));
        var data = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<count>5</count>", """
                        <count>5</count><note>Ab%_cd</note><state>open</state><day>2026-01-02</day>
                        """)
                .replace("</Data>", """
                        <Item i:tid="empty"><required>yes</required></Item>
                        <Item i:tid="other"><required>yes</required><count>7</count><note>abXYcd</note>
                          <state>closed</state><day>2026-01-05</day>
                        </Item>
                        </Data>
                        """);
        var database = loadText(plan, data);
        assertEquals(List.of("i1"), values(database, plan, """
                SELECT TID(i) FROM Item i
                WHERE i->state IN (#open, #closed) AND i->count BETWEEN 4.99 AND 5.1
                  AND i->day BETWEEN "2026-01-02" AND "2026-01-04"
                  AND CONTAINS(i->note, "%_") AND STARTS_WITH(i->note, "Ab")
                """));
        assertEquals(List.of("other"), values(database, plan, """
                SELECT TID(i) FROM Item i
                WHERE i->state NOT IN (#open) AND i->count NOT BETWEEN 4.99 AND 5.1
                  AND NOT(CONTAINS(i->note, "%_")) AND NOT(STARTS_WITH(i->note, "Ab"))
                """));
        assertEquals(List.of(), values(database, plan, """
                SELECT TID(i) FROM Item i WHERE i->count IN (5.0000000000000000001)
                """));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT TID(i) FROM Item i WHERE i->state IN (#unknown)
                """, 100));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT TID(i) FROM Item i WHERE i->day BETWEEN "tomorrow" AND "2026-01-05"
                """, 100));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT TID(i) FROM Item i WHERE CONTAINS(i->count, "5")
                """, 100));
    }

    @Test
    void returnsIndividualIdentitiesAndExpandsEachResolvedRoleOccurrence() throws Exception {
        var plan = plan("RelationsDemo");
        var data = Files.readString(fixture("relations-demo.xtf")).replace("</Data>", """
                <Review i:tid="r2"><subject i:ref="i1"/><reviewer i:ref="p1"/></Review>
                <Review i:tid="r3"><subject i:ref="missing"/><reviewer i:ref="p1"/></Review>
                </Data>
                """);
        var database = loadText(plan, data);
        try (var store = DuckDbStore.openReadOnly(database, plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("i1", "NULL", "b1")), execute(queries, """
                    SELECT TID(i), OID(i), BID(i) FROM Item i WHERE TID(i) == "i1" ORDER BY BID(i)
                    """).rows());
            assertEquals(List.of(List.of("NULL", "NULL", "b1")), execute(queries, """
                    SELECT TID(a), OID(a), BID(a) FROM Link a
                    """).rows());
            assertEquals(List.of(List.of("r1")), execute(queries, """
                    SELECT TID(r) FROM Review r WHERE r->remark == "reviewed"
                    """).rows());
            var related = execute(queries, """
                    SELECT TID(i) FROM Parent p EXPAND p->subject AS i WHERE TID(p) == "p1"
                    """);
            assertEquals(List.of(List.of("i1"), List.of("i1")), related.rows());
            assertEquals("i1", store.objectAt(related.occurrence(0).orElseThrow().sourcePosition())
                    .orElseThrow().object().identity().tid().orElseThrow().value());
        }
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT TID(i) FROM Parent p EXPAND p->subject AS i AT pos
                """, 100));
    }

    @Test
    void chainsCollectionsAndGroupsTheFilteredOccurrences() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("  STRUCTURE Detail =", "  STRUCTURE Mark =\n    label: TEXT;\n  END Mark;\n  STRUCTURE Detail =")
                .replace("label : TEXT*20;", "label : TEXT*20;\n    marks : LIST {0..*} OF Mark;"));
        var data = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<label>second</label>", """
                        <label>second</label><marks><Mark><label>a</label></Mark></marks>
                        <marks><Mark><label>b</label></Mark></marks>
                        """)
                .replace("<label>first</label>", "<label>first</label><marks><Mark><label>b</label></Mark></marks>")
                .replace("</Data>", "<Item i:tid=\"empty\"><required>yes</required></Item></Data>");
        var database = loadText(plan, data);
        String expansion = """
                FROM Item i EXPAND i->details AS d AT pos EXPAND d->marks AS m AT mark
                """;
        try (var store = DuckDbStore.openReadOnly(database, plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("i1", "1"), List.of("empty", "0")), execute(queries, """
                    SELECT TID(i), ELEMENT_COUNT(i->details AS d WHERE
                        EXISTS(d->marks) AND ELEMENT_COUNT(d->marks AS m WHERE m->label == "b") == 1
                        AND d->label == "second") FROM Item i
                    """).rows());
            assertEquals(List.of(List.of("empty")), execute(queries,
                    "SELECT TID(i) FROM Item i WHERE NOT(EXISTS(i->details))").rows());
            assertEquals(List.of(List.of("i1", "1"), List.of("empty", "0")), execute(queries, """
                    SELECT TID(i), ELEMENT_COUNT(i->details[EXISTS(marks[label == "a"]) AND
                        ELEMENT_COUNT(marks[label == "b"]) == 1 AND i->required == "yes"]) FROM Item i
                    """).rows());
            assertTrue(completionTexts(plan, "SELECT * FROM Item i WHERE EXISTS(details[EXISTS(marks[i->|])])")
                    .contains("required"));
            assertEquals(List.of(List.of("i1")), execute(queries, """
                    SELECT TID(i) FROM Item i WHERE ALL(details WHERE EXISTS(marks[label == "b"]))
                      AND NOT(ALL(details AS d WHERE ALL(d->marks WHERE label == "b")))
                    """).rows());
            String count = "ELEMENT_COUNT(i->details AS d WHERE d->label == :label)";
            try (var result = store.query("SELECT " + count + ", COUNT(*) FROM Item i WHERE i->required == :required AND "
                    + count + " > 0 GROUP BY " + count, new QueryOptions(50, 10,
                    Map.of("label", "first", "required", "yes")), RUN)) {
                assertTrue(result.next());
                assertEquals(BigDecimal.ONE, result.getDecimal(0));
                assertEquals(BigDecimal.ONE, result.getDecimal(1));
                assertFalse(result.next());
            }
            var details = execute(queries, "SELECT pos, mark, m->label " + expansion);
            assertEquals(List.of(List.of("1", "1", "a"), List.of("1", "2", "b"), List.of("2", "1", "b")), details.rows());
            assertTrue(details.occurrence(1).orElseThrow().valuePath().endsWith("/Reference24.Detail.marks/1"));
            try (var result = store.query("SELECT m->label, d->label " + expansion, QueryOptions.defaults(), RUN)) {
                for (var label : List.of("a", "b", "b")) {
                    assertTrue(result.next());
                    assertEquals(new TransferValue.Text(label), result.sourceValue(0).orElseThrow());
                    assertEquals(new TransferValue.Text(result.getString(1)), result.sourceValue(1).orElseThrow());
                }
                assertFalse(result.next());
            }
            var groups = execute(queries, "SELECT m->label, COUNT(*) AS n " + expansion + """
                    WHERE pos IN (1, 2) GROUP BY m->label ORDER BY n DESC
                    """);
            assertEquals(List.of(List.of("b", "2"), List.of("a", "1")), groups.rows());
            assertTrue(groups.occurrence(0).isEmpty());
            assertEquals(List.of(List.of("2"), List.of("1")), execute(queries, "SELECT COUNT(*) AS n " + expansion
                    + "GROUP BY m->label ORDER BY n DESC").rows());
            assertEquals(List.of(List.of("empty", "0"), List.of("i1", "2")), execute(queries, """
                    SELECT TID(i), ELEMENT_COUNT(i->details) FROM Item i ORDER BY TID(i)
                    """).rows());
            assertEquals(List.of(List.of("1", "1"), List.of("2", "1")), execute(queries, """
                    SELECT ELEMENT_COUNT(d->marks) AS size, COUNT(*) FROM Item i EXPAND i->details AS d
                    GROUP BY ELEMENT_COUNT(d->marks) ORDER BY size
                    """).rows());
            assertEquals(List.of(List.of("5", "1"), List.of("NULL", "1")), execute(queries, """
                    SELECT i->count, COUNT(*) AS n FROM Item i GROUP BY count ORDER BY i->count
                    """).rows());
        }
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT pos FROM Item i EXPAND i->details AS d AT pos EXPAND i->details AS another
                """, 100));
    }

    @Test
    void countsProjectedValuesAndFiltersGroupsUsingModelPathsAliasesAndAggregates() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("count : 0..10;", "count : 0..10; day : INTERLIS.XMLDate;"));
        var data = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<count>5</count>", "<count>5.10</count><day>2026-02-02</day>")
                .replace("</Data>", """
                        <Item i:tid="i2"><required>yes</required><count>5.1</count><day>2025-12-31</day></Item>
                        <Item i:tid="i3"><required>yes</required></Item>
                        <Item i:tid="i4"><required>no</required><count>10</count></Item>
                        </Data>
                        """);
        try (var store = DuckDbStore.openReadOnly(loadText(plan, data), plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("yes", "3", "2", "1", "2025-12-31", "2026-02-02")),
                    execute(queries, """
                    SELECT required AS category, COUNT(*) AS n, COUNT(count), COUNT(DISTINCT count) AS different,
                           MIN(day) AS firstDay, MAX(day) FROM Item i
                    GROUP BY category HAVING n > 1 AND different == 1 AND COUNT(i->count) == 2
                    AND category == "yes" AND firstDay < "2026-01-01" AND AVG(count) == 5.10
                    ORDER BY n DESC
                    """).rows());
            assertEquals(List.of(List.of("no"), List.of("yes")), execute(queries, """
                    SELECT required FROM Item GROUP BY required
                    HAVING SUM(count) BETWEEN 10 AND 10.2 OR COUNT(*) > 10
                    """).rows());
            assertEquals(List.of(List.of("0", "0", "0", "NULL", "NULL")), execute(queries, """
                    SELECT COUNT(*), COUNT(count), COUNT(DISTINCT count), MIN(day), MAX(day)
                    FROM Item WHERE required == "unknown" HAVING COUNT(*) == 0
                    """).rows());
            assertTrue(execute(queries, "SELECT COUNT(*) FROM Item HAVING COUNT(*) < 1").rows().isEmpty());
            assertEquals(List.of(List.of("yes", "3")), execute(queries, """
                    SELECT required, COUNT(*) AS required FROM Item GROUP BY required HAVING COUNT(*) == 3
                    """).rows());
            try (var cursor = store.query("""
                    SELECT MAX(day), COUNT(day), COUNT(DISTINCT count), COUNT(*), COUNT(*) FROM Item
                    HAVING COUNT(DISTINCT count) >= :minimum
                    """, new QueryOptions(20, 10, Map.of("minimum", 2)), RUN)) {
                assertTrue(cursor.next());
                assertEquals(LocalDate.of(2026, 2, 2), cursor.getDate(0));
                assertEquals(QueryCursor.Kind.NUMBER, cursor.columns().get(1).kind());
                assertTrue(cursor.columns().get(1).modelType().isEmpty());
                assertEquals(BigDecimal.TWO, cursor.getDecimal(1));
                assertEquals(BigDecimal.TWO, cursor.getDecimal(2));
                assertEquals(BigDecimal.valueOf(4), cursor.getDecimal(3));
                assertEquals(cursor.getDecimal(3), cursor.getDecimal(4));
                assertFalse(cursor.next());
            }
        }
        for (String sql : List.of("SELECT required FROM Item HAVING required == \"yes\"",
                "SELECT COUNT(*) FROM Item HAVING required == \"yes\"",
                "SELECT COUNT(*) AS n FROM Item GROUP BY n",
                "SELECT day AS d, required AS d FROM Item GROUP BY d",
                "SELECT COUNT(*) AS n, MAX(count) AS n FROM Item HAVING n > 1",
                "SELECT COUNT(details) FROM Item", "SELECT SUM(day) FROM Item",
                "SELECT MAX(required) FROM Item", "SELECT COUNT(*) FROM Item HAVING MAX(day) > 0")) {
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, sql, 10), sql);
            assertEquals(Iql.Code.BINDING, error.code(), sql);
        }
    }

    @Test
    void keepsDeliveredDecimalPrecisionAcrossProjectionComparisonAndOrdering() throws Exception {
        var plan = plan("Reference24");
        var data = Files.readString(fixture("structures-and-link.xtf")).replace("<count>5</count>", """
                <count>5.1</count>
                """).replace("</Data>", """
                <Item i:tid="other"><count>10</count></Item>
                <Item i:tid="small"><count>-2.001</count></Item>
                <Item i:tid="tiny"><count>1e-25</count></Item>
                <Item i:tid="less"><count>-2.01</count></Item>
                </Data>
                """);
        var db = loadText(plan, data);
        assertEquals(List.of("5.1"), values(db, plan, "SELECT count FROM Item WHERE count == 5.1"));
        assertEquals(List.of("5.1", "10"), values(db, plan, "SELECT count FROM Item WHERE count > 5 ORDER BY count"));
        assertEquals(List.of("less", "small", "tiny", "i1", "other"), values(db, plan,
                "SELECT TID(i) FROM Item i ORDER BY i->count"));
        assertEquals(List.of("tiny"), values(db, plan, "SELECT TID(i) FROM Item i WHERE count BETWEEN 1e-26 AND 1e-24"));
    }

    @Test
    void groupsRepeatedNavigationsOnlyOnce() throws Exception {
        var plan = plan("RelationsDemo");
        try (var store = DuckDbStore.openReadOnly(load(plan, "relations-demo.xtf"), plan)) {
            var result = execute(new ExplorerQueries(store), """
                    SELECT i->details->owner->title AS first, details->owner->title AS second, COUNT(*)
                    FROM Item i GROUP BY i->details->owner->title
                    """);
            assertEquals(List.of(List.of("Parent", "Parent", "1"), List.of("NULL", "NULL", "1")), result.rows());
        }
    }

    @Test
    void comparesObjectOccurrencesAcrossReferencesAndRoles() throws Exception {
        var plan = plan("RelationsDemo");
        var file = load(plan, "relations-demo.xtf");
        var query = """
                SELECT TID(i), i->details->owner == i->parent AS same,
                       i->parent != i->details->owner, i->details->owner <> i,
                       NOT(i->details->owner == i->details->owner)
                FROM Item i ORDER BY TID(i)
                """;
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var rows = store.query(query, QueryOptions.defaults(), RUN)) {
            assertTrue(rows.next());
            assertEquals("i1", rows.getString(0));
            assertEquals(Boolean.TRUE, rows.getObject(1));
            assertEquals(Boolean.FALSE, rows.getObject(2));
            assertEquals(Boolean.TRUE, rows.getObject(3));
            assertEquals(Boolean.FALSE, rows.getObject(4));
            assertTrue(rows.occurrence(1).isEmpty());
            assertTrue(rows.next());
            for (int col = 1; col <= 4; col++) assertNull(rows.getObject(col));
            assertFalse(rows.next());
        }
        assertEquals(List.of("i2"), values(file, plan,
                "SELECT TID(i) FROM Item i WHERE (details->owner == details->owner) IS UNKNOWN"));
        assertEquals(List.of("1"), values(file, plan, """
                SELECT COUNT_IF(i->parent == p) FROM Parent p EXPAND p->items AS i
                """));
        assertEquals(List.of("p1"), values(file, plan,
                "SELECT TID(p) FROM Parent p WHERE EXISTS(items[THIS->parent == p]) AND ALL(items WHERE parent == p)"));
        assertEquals(List.of("1"), values(file, plan, """
                SELECT COUNT(*) FROM Item i GROUP BY details->owner == parent HAVING i->details->owner == i->parent
                """));
        assertEquals(List.of("i1"), values(file, plan,
                "SELECT TID(i), parent == details->owner AS same FROM Item i WHERE same"));
    }

    @Test
    void comparesTheResolvedBasketOccurrenceRatherThanTheTransferredKey() throws Exception {
        var dir = fixture("Reference24.ili").getParent().resolveSibling("ili23");
        var plan = plan("Reference23", Files.readString(dir.resolve("Reference23.ili"))
                .replace("END Detail;", "owner : REFERENCE TO (EXTERNAL) ANYCLASS; END Detail;"));
        var xml = Files.readString(dir.resolve("identity.xtf"))
                .replace("</description>", "</description><owner REF='parent-2' BID='records-2'/>")
                .replace("BID=\"records-2\">", "BID=\"records-2\"><Reference23.Records.Parent TID='parent-2'/>");
        var file = directory.resolve("identity23.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf23Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        // FULL requires unique TIDs. Simulate a collision only in the displayed keys
        // after resolution, without changing either occurrence or its basket.
        try (var db = DriverManager.getConnection("jdbc:duckdb:" + file);
             var sql = db.createStatement()) {
            assertEquals(1, sql.executeUpdate("UPDATE object SET tid = 'parent-1' WHERE tid = 'parent-2'"));
        }
        assertEquals(List.of("item-1"), values(file, plan, """
                SELECT TID(i) FROM Item i
                WHERE TID(details[FIRST]->owner) == TID(parent) AND details[FIRST]->owner <> parent
                """));
    }

    @Test
    void resolvesWildcardTargetsWithoutACommonPathType() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("REFERENCE TO Parent", "REFERENCE TO ANYCLASS"));
        var file = load(plan, "relations-demo.xtf");
        assertEquals(List.of("i2"), values(file, plan,
                "SELECT TID(i) FROM Item i WHERE i->details->owner IS UNRESOLVED"));
        assertEquals(List.of("i1"), values(file, plan,
                "SELECT TID(i) FROM Item i WHERE i->details->owner == i->parent"));
        assertEquals(List.of("p1"), values(file, plan,
                "SELECT TID(i->details->owner) FROM Item i WHERE i->details->owner IS OF Parent"));
    }

    @Test
    void distinguishesKeyMatchesFromIncompatibleTargets() throws Exception {
        var plan = plan("RelationsDemo");
        var file = loadText(plan, Files.readString(fixture("relations-demo.xtf"))
                .replace("<owner i:ref=\"p1\"/>", "<owner i:ref=\"i2\"/>"));
        assertEquals(List.of("i2"), values(file, plan, "SELECT TID(i) FROM Item i WHERE details->owner IS UNRESOLVED"));
        assertEquals(List.of("i1"), values(file, plan, "SELECT TID(i) FROM Item i WHERE details->owner IS INCOMPATIBLE"));
        assertEquals(List.of("2"), values(file, plan,
                "SELECT COUNT(*) FROM Item i WHERE (details->owner <> i) IS UNKNOWN"));
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var cursor = store.query("""
                     SELECT details->owner, STATE(details->owner), details->owner->title, STATE(details->owner->title)
                     FROM Item ORDER BY STATE(details->owner)
                     """, QueryOptions.defaults(), RUN)) {
            for (String state : List.of("INCOMPATIBLE", "UNRESOLVED")) {
                assertTrue(cursor.next());
                assertEquals(state, cursor.getString(1));
                assertEquals(cursor.state(0).name(), cursor.getString(1));
                assertEquals("UNKNOWN", cursor.getString(3));
                assertEquals(cursor.state(2).name(), cursor.getString(3));
                assertTrue(cursor.sourceValue(1).isEmpty());
            }
            assertFalse(cursor.next());
        }
        var problem = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT STATE(i) FROM Item i", 10));
        assertEquals(Iql.Code.BINDING, problem.code());
    }

    @Test
    void countsNavigableRoleOccurrencesOnEachOwnerIncludingInheritedRoles() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("END Parent;", "END Parent; CLASS Child EXTENDS Parent = END Child;"));
        var file = loadText(plan, Files.readString(fixture("relations-demo.xtf"))
                .replace("<Parent i:tid=", "<Child i:tid=").replace("</Parent>", "</Child>")
                .replace("</Data>", """
                        <Parent i:tid="p2"/>
                        <Parent i:tid="p3"/>
                        <Review i:tid="r2"><subject i:ref="i1"/><reviewer i:ref="p1"/></Review>
                        <Review i:tid="r3"><subject i:ref="missing"/><reviewer i:ref="p1"/></Review>
                        <Review i:tid="r4"><subject i:ref="p1"/><reviewer i:ref="p2"/></Review>
                        </Data>
                        """));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("p1")), execute(queries, """
                    SELECT TID(p) FROM Parent p EXPAND p->items AS i
                    WHERE p IS OF ONLY Child AND i->parent == p AND i->details->owner == p
                    """).rows());
            assertEquals(List.of(List.of("2", "1")), execute(queries, """
                    SELECT COUNT(*) - COUNT(INTERLIS.objectCount(subject)),
                           COUNT_IF(INTERLIS.objectCount(subject[title == "missing"]) == 0) FROM Parent
                    """).rows());
            assertEquals(List.of(List.of("p1", "2")), execute(queries, """
                    SELECT TID(p), ELEMENT_COUNT(p->subject AS s WHERE s->title == "Item with relationships")
                    FROM Parent p WHERE EXISTS(p->subject)
                    """).rows());
            assertEquals(List.of(List.of("p1", "2")), execute(queries, """
                    SELECT TID(p), ELEMENT_COUNT(p->subject[title == "Item with relationships"])
                    FROM Parent p WHERE EXISTS(p->subject[title == "Item with relationships"])
                    """).rows());
            assertEquals(List.of(List.of("p2")), execute(queries,
                    "SELECT TID(p) FROM Parent p WHERE p->subject IS EMPTY AND p->subject IS NOT MISSING").rows());
            assertEquals(List.of(List.of("p1")), execute(queries,
                    "SELECT TID(p) FROM Parent p WHERE subject[DEFINED(title)] IS NOT EMPTY").rows());
            assertEquals(List.of(List.of("p2"), List.of("p3")), execute(queries,
                    "SELECT TID(p) FROM Parent p WHERE ALL(p->subject WHERE #false)").rows());
            assertEquals(List.of(List.of("3")), execute(queries, """
                    SELECT COUNT_IF(ALL(subject AS s WHERE s->title == "Item with relationships")) FROM Parent
                    """).rows());
            assertTrue(completionTexts(plan, "SELECT * FROM Parent p WHERE p->subject IS |").contains("EMPTY"));
            assertEquals(List.of(List.of("p2"), List.of("p3")), execute(queries,
                    "SELECT TID(p) FROM Parent p WHERE NOT(EXISTS(p->subject))").rows());
            assertEquals(List.of(List.of("p1", "2", "2", "1"), List.of("p2", "0", "0", "0"),
                    List.of("p3", "0", "0", "0")), execute(queries, """
                    SELECT TID(p), p->subject, ELEMENT_COUNT(p->subject) AS n, ELEMENT_COUNT(p->items)
                    FROM Parent p ORDER BY n DESC
                    """).rows());
            assertEquals(List.of(List.of("2", "1"), List.of("0", "2")), execute(queries, """
                    SELECT ELEMENT_COUNT(p->subject), COUNT(*) FROM Parent p
                    WHERE ELEMENT_COUNT(subject) >= 0 GROUP BY ELEMENT_COUNT(subject)
                    ORDER BY ELEMENT_COUNT(p->subject) DESC
                    """).rows());
            assertEquals(List.of(List.of("2.000000000000000000")), execute(queries, """
                    SELECT SUM(ELEMENT_COUNT(i->details->owner->subject)) FROM Item i WHERE i->details->owner->title == "Parent"
                    """).rows());
            assertEquals(List.of(List.of("2")), execute(queries, """
                    SELECT COUNT(*) FROM Parent p EXPAND p->subject AS s
                    """).rows());
        }
        for (var input : List.of("SELECT ELEMENT_COUNT(i->parent) FROM Item i",
                "SELECT ELEMENT_COUNT(r->subject) FROM Review r")) {
            var problem = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, input, 100));
            assertEquals(Iql.Code.BINDING, problem.code());
            assertEquals(input.substring(input.indexOf("->") + 2, input.indexOf(')')),
                    input.substring(problem.start(), problem.end()));
        }
    }

    @Test
    void navigatesLinkEndsAndExpandsInDeclaredRoleOrder() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("subject --", "subject (ORDERED) --"));
        var data = Files.readString(fixture("relations-demo.xtf"))
                .replace("<subject i:ref=\"i1\"/>", "<subject i:ref=\"i1\" i:order_pos=\"2\"/>")
                .replace("</Data>", """
                        <Review i:tid="r2"><subject i:ref="i2" i:order_pos="1"/><reviewer i:ref="p1"/></Review>
                        <Review i:tid="r3"><subject i:ref="lost" i:order_pos="3"/><reviewer i:ref="p1"/></Review>
                        </Data>
                        """);
        try (var store = DuckDbStore.openReadOnly(loadText(plan, data), plan)) {
            var queries = new ExplorerQueries(store);
            assertEquals(List.of(List.of("i1", "p1", "Parent")), execute(queries,
                    "SELECT subject, reviewer, reviewer->title FROM Review r WHERE TID(r) == \"r1\"").rows());
            assertEquals(List.of(List.of("i2", "1"), List.of("i1", "2")), execute(queries,
                    "SELECT TID(s), pos FROM Parent p EXPAND p->subject AS s AT pos").rows());
            assertEquals(List.of(List.of("i2", "i1", "i1", "MISSING")), execute(queries, """
                    SELECT TID(p->subject[FIRST]), TID(p->subject[LAST]), TID(p->subject[2]), STATE(p->subject[3])
                    FROM Parent p""").rows());
            assertEquals(List.of(List.of("r2", "1"), List.of("r1", "2")), execute(queries,
                    "SELECT TID(r), pos FROM Parent p EXPAND p->subject AS s VIA Review AS r AT pos").rows());
            assertEquals(List.of(List.of("2")), execute(queries, "SELECT p->subject FROM Parent p").rows());
            assertEquals(List.of(List.of("r1", "2")), execute(queries, """
                    SELECT TID(r), pos FROM Parent p LEFT EXPAND p->subject[TID(THIS) == "i1"] AS s VIA Review AS r AT pos
                    """).rows());
            assertTrue(completionTexts(plan, "SELECT * FROM Parent p WHERE EXISTS(p->subject[|])").contains("title"));
            assertEquals(List.of(List.of("r3", "lost")), execute(queries,
                    "SELECT TID(r), subject FROM Review r WHERE subject IS UNRESOLVED").rows());
        }
    }

    @Test
    void retainsInvalidGeometryComponentsAlongsideValidCoordinates() throws Exception {
        var plan = plan("Reference24");
        var data = Files.readString(fixture("geometry.xtf"))
                .replaceFirst("<g:c1>1[.]00</g:c1>", "<g:c1>bad</g:c1>");
        var file = directory.resolve("bad-coordinate.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN, DuckDbStore.ImportMode.INSPECT);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var profile = store.query("SELECT invalid_count, projection_error_count FROM (PROFILE Item) WHERE name == \"points\"",
                     QueryOptions.defaults(), RUN)) {
            assertTrue(profile.next());
            assertEquals(1, profile.getDecimal(0).intValueExact());
            assertEquals(0, profile.getDecimal(1).intValueExact());
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var cursor = store.query("SELECT points, STATE(points) FROM Item WHERE points IS INVALID", QueryOptions.defaults(), RUN)) {
            assertTrue(cursor.next());
            assertEquals(QueryCursor.State.INVALID, cursor.state(0));
            assertEquals(cursor.state(0).name(), cursor.getString(1));
            var parts = assertInstanceOf(TransferValue.InvalidGeometry.class, cursor.sourceValue(0).orElseThrow()).parts();
            assertEquals("bad", assertInstanceOf(TransferValue.Invalid.class, parts.getFirst().value()).lexeme());
            assertEquals("2.00", assertInstanceOf(TransferValue.NumberValue.class, parts.get(1).value()).lexeme());
            assertTrue(cursor.geometry(0).orElseThrow().projectionError().isPresent());
            assertFalse(cursor.next());
        }
    }

    @Test
    void spatialFiltersDistinguishDisjointAndContainedSurfacesOrReportUnavailableSpatial() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = ", "    !!@CRS=EPSG:2056\n    P = "));
        try (var store = DuckDbStore.openReadOnly(load(plan, "geometry.xtf"), plan)) {
            var queries = new ExplorerQueries(store);
            String inside = "SELECT TID(i) FROM Item i WHERE WITHIN(shape, BOX(-1,-1,20,20))";
            if (store.spatialAvailable()) {
                assertEquals(List.of(List.of("i1")), execute(queries, inside).rows());
                assertEquals(List.of(), execute(queries, inside.replace("WITHIN", "DISJOINT")).rows());
                assertEquals(List.of(List.of("i1")), execute(queries,
                        "SELECT TID(i) FROM Item i WHERE DISJOINT(shape, BOX(50,50,60,60))").rows());
            } else {
                assertEquals(Iql.Code.SPATIAL, assertThrows(Iql.QueryException.class, () -> execute(queries, inside)).code());
            }
        }
    }

    @Test
    void retainsMalformedOrderedLinkPositionsWithoutLosingTheTarget() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("subject --", "subject (ORDERED) --"));
        var data = Files.readString(fixture("relations-demo.xtf"))
                .replace("<subject i:ref=\"i1\"/>", "<subject i:ref=\"i1\" i:order_pos=\"bad\"/>")
                .replace("</Data>", """
                        <Review i:tid="badref"><subject i:ref="bad id"/><reviewer i:ref="p1"/></Review>
                        </Data>
                        """);
        var file = directory.resolve("bad-order.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN, DuckDbStore.ImportMode.INSPECT);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            try (var cursor = store.query("SELECT subject, subject->title FROM Review WHERE subject IS INVALID",
                    QueryOptions.defaults(), RUN)) {
                assertTrue(cursor.next());
                assertEquals("i1", cursor.getObject(0));
                assertEquals(QueryCursor.State.INVALID, cursor.state(0));
                assertEquals("Item with relationships", cursor.getString(1));
                var ref = assertInstanceOf(TransferValue.Reference.class, cursor.sourceValue(0).orElseThrow());
                assertEquals("bad", ref.invalidOrderPosition().orElseThrow().lexeme());
                assertTrue(cursor.occurrence(0).orElseThrow().valuePath().endsWith("/RelationsDemo.Data.Review.subject"));
                assertTrue(cursor.next());
                assertEquals(QueryCursor.State.INVALID, cursor.state(0));
                var invalid = assertInstanceOf(TransferValue.InvalidReference.class, cursor.sourceValue(0).orElseThrow());
                assertEquals("bad id", invalid.components().get("ref").lexeme());
                assertFalse(cursor.next());
            }
            try (var cursor = store.query("SELECT TID(s), pos FROM Parent p EXPAND p->subject AS s AT pos WHERE pos IS INVALID",
                    QueryOptions.defaults(), RUN)) {
                assertTrue(cursor.next());
                assertEquals("i1", cursor.getString(0));
                assertNull(cursor.getDecimal(1));
                assertEquals(QueryCursor.State.INVALID, cursor.state(1));
                assertFalse(cursor.next());
            }
        }
    }

    @Test
    void bindsParametersAndClassifiesSyntaxModelAndPrecisionFailures() throws Exception {
        var plan = plan("Reference24");
        assertEquals(Iql.Code.SYNTAX, assertThrows(Iql.QueryException.class,
                () -> Iql.compile(plan, "SELECT count FROM", 1)).code());
        assertEquals(Iql.Code.BINDING, assertThrows(Iql.QueryException.class,
                () -> Iql.compile(plan, "SELECT i->unknown FROM Item i", 1)).code());
        assertEquals(Iql.Code.LIMIT, assertThrows(Iql.QueryException.class,
                () -> Iql.compile(plan, " ".repeat(32769), 1)).code());
        assertEquals(Iql.Code.PARAMETER, assertThrows(Iql.QueryException.class, () ->
                Iql.compile(plan, "SELECT count FROM Item", 1, Map.of("unused", 1))).code());
        assertEquals(Iql.Code.PRECISION, assertThrows(Iql.QueryException.class, () ->
                Iql.compile(plan, "SELECT count FROM Item WHERE count == :n", 1, Map.of("n", new BigDecimal("1E+70000")))).code());
        for (var predicate : List.of("WITHIN", "DISJOINT")) {
            var compiled = Iql.compile(plan, "SELECT count FROM Item WHERE " + predicate
                    + "(shape, BOX(:x, 0, 1, 1))", 1, Map.of("x", 0));
            assertEquals(List.of(0.0, 0.0, 1.0, 1.0), compiled.parameters());
            assertEquals(1, compiled.checks().size());
        }
    }

    @Test
    void spatialGuardsAreIndependentOfParentheses() throws Exception {
        var plan = plan("Reference24");
        var first = "INTERSECTS(i->shape, BOX(0,0,1,1))";
        var last = "INTERSECTS(i->trace, BOX(0,0,1,1))";
        try (var db = DriverManager.getConnection("jdbc:duckdb:" + load(plan, "geometry.xtf"))) {
            for (var expression : List.of("(%s OR #true) OR %s", "%s OR (#true OR %s)",
                    "(%s AND #false) AND %s", "%s AND (#false AND %s)")) {
                var query = Iql.compile(plan, "SELECT TID(i) FROM Item i WHERE " + expression.formatted(first, last), 100);
                for (var check : query.checks()) {
                    assertNull(runCheck(db, new Iql.Compiled(query.sql(), query.parameters(), List.of(check))));
                }
            }
        }
    }

    private static ExplorerQueries.Result execute(ExplorerQueries queries, String text) throws Exception {
        return queries.execute(ExplorerQueries.Mode.IQL, text, new ExplorerQueries.Cancellation());
    }

    @Test
    void keepsValuesAsParametersAndPointsAtInvalidPaths() throws Exception {
        var plan = plan("RelationsDemo");
        var query = Iql.compile(plan, "SELECT title FROM RelationsDemo.Data.Item WHERE title == \"O'Neil\"", 20);
        assertEquals(List.of("O'Neil"), query.parameters());
        assertFalse(query.sql().contains("Neil"));
        assertTrue(query.sql().endsWith(" LIMIT 21"));
        String invalid = "SELECT i->nonexistent FROM RelationsDemo.Data.Item AS i";
        var failure = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, invalid, 20));
        assertEquals("nonexistent", invalid.substring(failure.start(), failure.end()));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT title FROM RelationsDemo.Data.Item; SELECT title", 20));
    }

    @Test
    void completesQualifiedSourcesAliasesAndStructuresAtTheCaret() throws Exception {
        var plan = plan("RelationsDemo");
        String source = "SELECT * FROM RelationsDemo.Data.I";
        assertTrue(Iql.complete(plan, source, source.length()).stream().anyMatch(match -> match.text().equals("Item")));
        String nested = "SELECT i->details->owner FROM RelationsDemo.Data.Item AS i";
        int tokenStart = nested.indexOf("owner");
        for (int caret : List.of(tokenStart, tokenStart + 2, tokenStart + "owner".length())) {
            var matches = Iql.complete(plan, nested, caret);
            var expected = caret == tokenStart ? List.of("PARENT", "owner") : List.of("owner");
            assertEquals(expected, matches.stream().map(Iql.Completion::text).toList());
            var match = matches.getLast();
            assertEquals(tokenStart, match.start());
            assertEquals("owner", nested.substring(match.start(), match.end()));
        }
        String inner = "SELECT p->title FROM RelationsDemo.Data.Parent p WHERE EXISTS(p->items AS i WHERE i->det";
        assertEquals(List.of("details"), Iql.complete(plan, inner, inner.length()).stream().map(Iql.Completion::text).toList());
    }

    @Test
    void completesExpansionPathsBindingsAndListPositions() throws Exception {
        var model = Files.readString(fixture("Reference24.ili"))
                .replace("label : TEXT*20;", "label : TEXT*20; marker : P;");
        var list = plan("Reference24", model);
        var bag = plan("Reference24", model.replace("LIST {0..2}", "BAG {0..2}"));
        String source = " FROM Reference24.Data.Item AS i";
        String expand = source + " EXPAND i->details AS d";
        String withPosition = expand + " AT pos";

        assertEquals(List.of("EXPAND"), completionTexts(list, "SELECT *" + source + " EXPA|"));
        assertEquals(List.of("details"), completionTexts(list, "SELECT *" + source + " EXPAND i->de|tails AS d"));
        assertEquals(List.of("details"), completionTexts(bag, "SELECT *" + source + " EXPAND i->det|"));
        assertFalse(completionTexts(list, "SELECT *" + source + " EXPAND i->|").contains("count"));
        assertEquals(List.of("AT"), completionTexts(list, "SELECT *" + expand + " A|"));
        assertTrue(completionTexts(bag, "SELECT *" + expand + " A|").isEmpty());

        String selection = "SELECT d->label" + withPosition;
        int nameStart = selection.indexOf("label");
        var label = Iql.complete(list, selection, nameStart + 2).getFirst();
        assertEquals("label", label.text());
        assertEquals(nameStart, label.start());
        assertEquals("label", selection.substring(label.start(), label.end()));
        assertEquals(List.of("GEOMETRY"), completionTexts(list, "SELECT GEOM|" + withPosition));
        assertEquals(List.of("PARENT", "marker"), completionTexts(list, "SELECT GEOMETRY(d->|)" + withPosition));
        assertTrue(completionTexts(list, "SELECT po|s" + withPosition).contains("pos"));
        assertTrue(completionTexts(list, selection + " ORDER BY po|").contains("pos"));
        assertTrue(completionTexts(list, selection + " WHERE po|s > 1").contains("pos"));
        assertEquals(List.of("pos"), completionTexts(list,
                selection + " WHERE EXISTS(i->details AS inner WHERE po|s > 1)"));
        assertEquals(List.of("label"), completionTexts(list,
                selection + " WHERE EXISTS(i->details AS pos WHERE pos->la|bel == \"x\")"));
        assertTrue(completionTexts(list, selection + " WHERE pos->|").isEmpty());
    }

    static List<String> completionTexts(TransferPlan plan, String marked) {
        int caret = marked.indexOf('|');
        return Iql.complete(plan, marked.replace("|", ""), caret).stream().map(Iql.Completion::text).toList();
    }

    @Test
    void spatialPreflightChecksOnlyTheGeometryNamedByTheQuery() throws Exception {
        var plan = plan("Reference24");
        Path database = load(plan, "geometry.xtf");
        var query = Iql.compile(plan, """
                SELECT count FROM Reference24.Data.Item i WHERE INTERSECTS(i->shape, BOX(0, 0, 1, 1)) ORDER BY count
                """, 100);
        assertEquals(List.of(0.0, 0.0, 1.0, 1.0), query.parameters());
        var check = query.checks().getFirst();
        assertFalse(check.sql().contains("JOIN scalar"));
        var failedGeometry = Iql.compile(plan, """
                SELECT COUNT(*) FROM Reference24.Data.Item i WHERE INTERSECTS(i->trace, BOX(0, 0, 1, 1))
                """, 100).checks().getFirst();
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + database);
             var statement = connection.createStatement()) {
            try (var result = statement.executeQuery(check.sql())) {
                assertTrue(result.next());
                assertTrue(result.getString(1).contains("coordinate reference system is unknown"));
            }
            try (var result = statement.executeQuery(failedGeometry.sql())) {
                assertTrue(result.next());
                assertTrue(result.getString(1).contains("no native projection"));
            }
        }
    }

    @Test
    void spatialPreflightKeepsTheCollectionOccurrence() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("label : TEXT*20;", "label : TEXT*20; marker : P;"));
        var input = Files.readString(fixture("structures-and-link.xtf")).replace("<label>first</label>", """
                <label>first</label><marker xmlns:g="http://www.interlis.ch/geometry/1.0">
                  <g:coord><g:c1>1.00</g:c1><g:c2>2.00</g:c2></g:coord>
                </marker>
                """);
        Path database = directory.resolve("nested.duckdb");
        try (var store = DuckDbStore.open(database, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        String query = """
                SELECT COUNT(*) FROM Reference24.Data.Item i
                WHERE EXISTS(i->details AS d WHERE INTERSECTS(d->marker, BOX(0, 0, 3, 3)))
                """;
        var check = Iql.compile(plan, query, 100).checks().getFirst();
        assertEquals("d->marker", query.substring(check.start(), check.end()));
        var count = Iql.compile(plan, """
                SELECT ELEMENT_COUNT(i->details AS d WHERE d->label == "second"
                       AND INTERSECTS(d->marker, BOX(0, 0, 3, 3))) FROM Item i
                """, 100);
        assertEquals(List.of("second"), count.checks().getFirst().parameters());
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + database)) {
            assertNull(runCheck(connection, count));
        }
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + database);
             var statement = connection.createStatement();
             var result = statement.executeQuery(check.sql())) {
            assertTrue(result.next());
            assertTrue(result.getString(1).contains("coordinate reference system is unknown"));
        }
    }

    @Test
    void spatialPreflightRespectsBooleanBranches() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = ", "    !!@CRS=EPSG:2056\n    P = "));
        var input = Files.readString(fixture("geometry.xtf")).replace("    </Data>", """
                    <Item i:tid="i2">
                      <required>geo</required>
                      <count>5</count>
                      <trace><g:polyline>
                        <g:coord><g:c1>0</g:c1><g:c2>0</g:c2></g:coord>
                        <g:coord><g:c1>1</g:c1><g:c2>1</g:c2></g:coord>
                      </g:polyline></trace>
                    </Item>
                  </Data>
                """);
        var database = loadText(plan, input);
        String select = "SELECT COUNT(*) FROM Reference24.Data.Item i WHERE ";
        String spatial = "INTERSECTS(i->trace, BOX(0, 0, 1, 1))";
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + database)) {
            var filtered = Iql.compile(plan, select + "i->count == 5 AND " + spatial, 100);
            assertEquals(List.of("5", 0.0, 0.0, 1.0, 1.0), filtered.parameters());
            assertEquals(List.of("5"), filtered.checks().getFirst().parameters());
            assertNull(runCheck(connection, filtered));
            assertNull(runCheck(connection, Iql.compile(plan, select +
                    "CASE WHEN #true THEN #true ELSE " + spatial + " END", 100)));
            assertNull(runCheck(connection, Iql.compile(plan, select + "#false AND " + spatial, 100)));
            assertNull(runCheck(connection, Iql.compile(plan, select + spatial + " OR #true", 100)));
            assertTrue(runCheck(connection, Iql.compile(plan, select + "#false OR " + spatial, 100))
                    .contains("no native projection"));
            assertTrue(runCheck(connection, Iql.compile(plan, select + "NOT (i->count == 5 AND " + spatial + ")", 100))
                    .contains("no native projection"));
        }
    }

    @Test
    void spatialPreflightCombinesOuterAndSameOccurrenceFilters() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = ", "    !!@CRS=EPSG:2056\n    P = ")
                .replace("label : TEXT*20;", "label : TEXT*20; marker : POLYLINE WITH (STRAIGHTS, ARCS) VERTEX P;"));
        var input = Files.readString(fixture("structures-and-link.xtf")).replace("<label>second</label>", """
                <label>second</label>
                <marker xmlns:g="http://www.interlis.ch/geometry/1.0"><g:polyline>
                  <g:coord><g:c1>0</g:c1><g:c2>0</g:c2></g:coord>
                  <g:arc><g:c1>2</g:c1><g:c2>0</g:c2><g:a1>1</g:a1><g:a2>1</g:a2><g:r>1</g:r></g:arc>
                </g:polyline></marker>
                """).replace("<label>first</label>", """
                <label>first</label>
                <marker xmlns:g="http://www.interlis.ch/geometry/1.0"><g:polyline>
                  <g:coord><g:c1>0</g:c1><g:c2>0</g:c2></g:coord>
                  <g:coord><g:c1>1</g:c1><g:c2>1</g:c2></g:coord>
                </g:polyline></marker>
                """);
        var database = loadText(plan, input);
        String source = """
                SELECT COUNT(*) FROM Reference24.Data.Item i WHERE i->count == %d
                  AND EXISTS(i->details AS d WHERE INTERSECTS(d->marker, BOX(0, 0, 1, 1)) AND d->label == "%s")
                """;
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + database)) {
            var valid = Iql.compile(plan, source.formatted(5, "first"), 100);
            assertEquals(List.of("5", 0.0, 0.0, 1.0, 1.0, "first"), valid.parameters());
            assertEquals(List.of("first", "5"), valid.checks().getFirst().parameters());
            assertNull(runCheck(connection, valid));
            assertNull(runCheck(connection, Iql.compile(plan, source.formatted(4, "second"), 100)));
            assertTrue(runCheck(connection, Iql.compile(plan, source.formatted(5, "second"), 100))
                    .contains("no native projection"));

            String expansion = """
                    SELECT pos, GEOMETRY(d->marker) FROM Reference24.Data.Item i EXPAND i->details AS d AT pos
                    WHERE i->count == 5 AND d->label == "%s" AND INTERSECTS(d->marker, BOX(0, 0, 1, 1))
                    """;
            String all = """
                    SELECT ALL(details[label == "%s"] WHERE INTERSECTS(marker, BOX(0,0,1,1))) AS ok,
                           COUNT(*) FROM Item GROUP BY ALL""";
            assertNull(runCheck(connection, Iql.compile(plan, all.formatted("first"), 100)));
            assertTrue(runCheck(connection, Iql.compile(plan, all.formatted("second"), 100))
                    .contains("no native projection"));
            String filtered = """
                    SELECT COUNT(*) FROM Item i LEFT EXPAND i->details[
                        INTERSECTS(marker, BOX(0, 0, 1, 1)) AND label == "%s"] AS d WHERE DEFINED(d->label)
                    """;
            assertNull(runCheck(connection, Iql.compile(plan, filtered.formatted("first"), 100)));
            assertTrue(runCheck(connection, Iql.compile(plan, filtered.formatted("second"), 100))
                    .contains("no native projection"));
            var expanded = Iql.compile(plan, expansion.formatted("first"), 100);
            assertNull(runCheck(connection, expanded));
            assertTrue(runCheck(connection, Iql.compile(plan, expansion.formatted("second"), 100))
                    .contains("no native projection"));
        }
    }

    private static String runCheck(Connection connection, Iql.Compiled compiled) throws Exception {
        var check = compiled.checks().getFirst();
        try (var statement = connection.prepareStatement(check.sql())) {
            for (int i = 0; i < check.parameters().size(); i++) statement.setObject(i + 1, check.parameters().get(i));
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getString(1);
            }
        }
    }

    private Path loadText(TransferPlan plan, String text) throws Exception {
        var database = directory.resolve("spatial-scope.duckdb");
        try (var store = DuckDbStore.open(database, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        return database;
    }

    private Path load(TransferPlan plan, String file) throws Exception {
        Path database = directory.resolve("test.duckdb");
        try (var store = DuckDbStore.open(database, plan);
             var input = Files.newInputStream(fixture(file));
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, RUN);
        }
        return database;
    }

    private static List<String> values(Path database, TransferPlan plan, String text) throws Exception {
        var query = Iql.compile(plan, text, 100);
        var values = new ArrayList<String>();
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + database);
             var statement = connection.prepareStatement(query.sql())) {
            for (int i = 0; i < query.parameters().size(); i++) statement.setObject(i + 1, query.parameters().get(i));
            try (var result = statement.executeQuery()) {
                while (result.next()) values.add(result.getString(1));
            }
        }
        return values;
    }

    static TransferPlan plan(String name) throws Exception {
        return plan(name, Files.readString(fixture(name + ".ili")));
    }

    static TransferPlan plan(String name, String text) {
        return plan(List.of(name), text);
    }

    static TransferPlan plan(List<String> roots, String text) {
        var source = new SourceText(new SourceId("fixture:/" + roots.getFirst() + ".ili"), new SourceRevision(1),
                text);
        var selectors = roots.stream().<ModelSelector>map(name ->
                new ModelSelector.ByName(name, Optional.empty(), Optional.empty())).toList();
        var request = new CompilationRequest(selectors,
                SourceSet.of(Map.of(source.id(), source)), CompilerOptions.defaults());
        var compiled = assertInstanceOf(CompilationOutcome.Succeeded.class, CompilerEngines.create().compile(request, RUN));
        return assertInstanceOf(TransferPlanningResult.Ready.class,
                TransferPlanner.plan(compiled.schema(), TransferPlanner.Names.DECLARED)).plan();
    }

    static Path fixture(String name) {
        return Path.of(System.getProperty("testdata.dir"), "reference", "iox", "ili24", name);
    }
}
