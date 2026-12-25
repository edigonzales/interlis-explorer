package guru.interlis.explorer;

import guru.interlis.execution.CancellationToken;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.xtf24.Xtf24Reader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static guru.interlis.explorer.IqlTest.completionTexts;
import static guru.interlis.explorer.IqlTest.fixture;
import static guru.interlis.explorer.IqlTest.plan;
import static org.junit.jupiter.api.Assertions.*;

class Iql2Test {
    @TempDir Path directory;

    @Test
    void checksClassValuesOnNavigatedObjectsAndStructures() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "structures-and-link.xtf")) {
            assertEquals(List.of(List.of("Reference24.Data.Item", "1")), rows(store,
                    "SELECT >Item AS typ, COUNT(*) FROM Item GROUP BY ALL HAVING typ == >Item"));
            assertEquals(List.of(List.of("Reference24.Data.Item", "true", "true", "false")), rows(store, """
                    SELECT INTERLIS.myClass(THIS) AS actual, INTERLIS.isOfClass(i->parent, >Parent),
                           INTERLIS.isSubClass(actual, >Reference24.Data.Item), INTERLIS.isSubClass(>Parent, actual)
                    FROM Item i EXPAND details AS d
                    WHERE actual == >Item AND INTERLIS.isOfClass(d, >Detail) AND d->label == "first"
                    """));
        }
        assertTrue(completionTexts(plan, "SELECT INTERLIS.isSubClass(INTERLIS.myClass(THIS), |) FROM Item").contains(">"));
        assertTrue(completionTexts(plan, "SELECT INTERLIS.isOfClass(THIS, >It|) FROM Item").contains("Item"));
        for (var condition : List.of("INTERLIS.myClass(THIS) == \"Item\"", "INTERLIS.myClass(THIS) == >Oops",
                "INTERLIS.isOfClass(count, >Item)", "INTERLIS.isSubClass(required, >Parent)")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + condition + " FROM Item", 5));
        }
    }

    @Test
    void groupsByModelIdentityAcrossSpellingsAndNestedPredicates() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "structures-and-link.xtf")) {
            assertEquals(List.of(List.of("true", "1")), rows(store, """
                    SELECT i IS OF Data.Item AS ok, COUNT(*) FROM Data.Item i
                    GROUP BY i IS OF Reference24.Data.Item ORDER BY ok"""));
            assertEquals(List.of(List.of("true", "1")), rows(store, """
                    SELECT INTERLIS.isOfClass(i, >Item), COUNT(*) FROM Data.Item i
                    GROUP BY INTERLIS.isOfClass(i, >Reference24.Data.Item)
                    HAVING INTERLIS.isOfClass(i, >Data.Item)"""));
            assertEquals(List.of(List.of("1", "true")), rows(store, """
                    SELECT ELEMENT_COUNT(items[THIS IS OF Data.Item]), ALL(items WHERE THIS IS OF Item)
                    FROM Data.Parent GROUP BY ELEMENT_COUNT(items[THIS IS OF Reference24.Data.Item]),
                    ALL(items WHERE THIS IS OF Data.Item)"""));
            assertEquals(List.of(List.of("Reference24.Data.Item")), rows(store, "SELECT >Data.Item FROM Data.Item"));
        }
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT i IS OF ONLY Data.Item FROM Item i GROUP BY i IS OF Item""", 5));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, """
                SELECT ELEMENT_COUNT(items[count > :a]) FROM Parent GROUP BY ELEMENT_COUNT(items[count > :b])""",
                5, Map.of("a", 2, "b", 2)));
    }

    @Test
    void missingReferenceHasNoKnownClass() throws Exception {
        try (var store = open(plan("Reference24"), "simple.xtf")) {
            assertEquals(List.of(List.of("true")), rows(store,
                    "SELECT INTERLIS.isOfClass(parent, >Parent) IS UNKNOWN FROM Item"));
        }
    }

    @Test
    void measuresCanonicalStartersAndTrimsOnlySpaces() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "simple.xtf")) {
            assertEquals(List.of(List.of("3", "1", "3", "2", "false", "false", " yes ")), rows(store, """
                    SELECT INTERLIS.len(required), INTERLIS.len(INTERLIS.trim(" é ")),
                           INTERLIS.lenM("한"), INTERLIS.len("🇨🇭"),
                           DEFINED(INTERLIS.trimM("   ")), DEFINED(INTERLIS.len("́")),
                           INTERLIS.trim("  yes  ") FROM Item WHERE INTERLIS.len(required) == 3
                    """));
        }
        for (var argument : List.of("count", "INTERLIS.trimM(required)")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                    "SELECT INTERLIS.len(" + argument + ") FROM Item", 5));
        }
        assertTrue(completionTexts(plan, "SELECT INTERLIS.len(|) FROM Item").contains("required"));
        assertFalse(completionTexts(plan, "SELECT INTERLIS.len(|) FROM Item").contains("count"));
    }

    private DuckDbStore open(TransferPlan plan, String file) throws Exception {
        var path = directory.resolve("example.duckdb");
        try (var store = DuckDbStore.open(path, plan);
             var input = Files.newInputStream(fixture(file));
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, CancellationToken.none());
        }
        return DuckDbStore.openReadOnly(path, plan);
    }

    private static List<List<String>> rows(DuckDbStore store, String text) throws Exception {
        return new ExplorerQueries(store).execute(ExplorerQueries.Mode.IQL, text,
                new ExplorerQueries.Cancellation()).rows();
    }

    @Test
    void preservesOriginalSlotsThroughAliasesAndRejectsInventedProvenance() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "simple.xtf")) {
            try (var cursor = store.query("""
                    SELECT count AS original, original AS copied, STATE(copied),
                           DEFINED(copied), copied + 2 AS total, total * 2 AS twice
                    FROM Item WHERE copied IS NOT MISSING AND twice == 10
                    """, QueryOptions.defaults(), CancellationToken.none())) {
                assertTrue(cursor.next());
                assertTrue(cursor.occurrence(0).isPresent());
                assertEquals(cursor.occurrence(0), cursor.occurrence(1));
                assertEquals(cursor.sourceValue(0), cursor.sourceValue(1));
                assertEquals("VALUE", cursor.getString(2));
                assertEquals(true, cursor.getObject(3));
                assertTrue(cursor.occurrence(4).isEmpty());
                assertEquals(BigDecimal.TEN, cursor.getDecimal(5));
                assertFalse(cursor.next());
            }
            assertEquals(List.of(List.of("yes")), rows(store, """
                    SELECT COALESCE(required, "fallback") AS label FROM Item WHERE STARTS_WITH(label, "y")
                    """));
        }
        String query = "SELECT count + 1 AS n, STATE(n) FROM Item";
        var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 5));
        assertTrue(error.getMessage().contains("original attribute"));
        assertEquals(query.indexOf("(n)") + 1, error.start());
    }

    @Test
    void testsCalculatedResultsWithoutInventingTransferStates() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "simple.xtf")) {
            try (var result = store.query("""
                    SELECT count / 0 AS quotient, DEFINED(quotient), DEFINED(count - count),
                           DEFINED(#false), DEFINED(CASE WHEN count > 0 THEN "" END),
                           DEFINED(" "), DEFINED(CASE WHEN count < 0 THEN count END),
                           DEFINED(COALESCE(quotient, 0)), DEFINED(quotient > 0),
                           DEFINED(INTERLIS.objectCount(parent->items)),
                           DEFINED(ELEMENT_COUNT(details))
                    FROM Item WHERE quotient == UNDEFINED AND count / 1 != UNDEFINED
                    """, QueryOptions.defaults(), CancellationToken.none())) {
                assertTrue(result.next());
                assertNull(result.getObject(0));
                var expected = List.of(false, true, true, false, true, false, true, false, false, true);
                for (int i = 0; i < expected.size(); i++) assertEquals(expected.get(i), result.getBoolean(i + 1));
                assertFalse(result.next());
            }
            assertEquals(List.of(List.of("0")), rows(store, """
                    SELECT COUNT(*) AS n FROM Item WHERE count < 0
                    HAVING DEFINED(n) AND NOT(DEFINED(AVG(count))) AND SUM(count) == UNDEFINED
                    """));
            assertEquals(List.of(List.of("1")), rows(store, """
                    SELECT COUNT(*) FROM (PROFILE Item) WHERE DEFINED(maximum)
                    """));
            assertEquals(List.of(List.of("1")), rows(store, """
                    SELECT COUNT(*) FROM Item GROUP BY DEFINED(count / 0) HAVING NOT(DEFINED(count / 0))
                    """));
        }
        for (var state : List.of("MISSING", "UNDEFINED", "INVALID")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                    "SELECT count + 1 AS n FROM Item WHERE n IS " + state, 10));
        }
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                "SELECT SUM(count) AS n FROM Item WHERE DEFINED(n)", 10));
    }

    @Test
    void completesOnlyCompatibleArgumentsAndAliasesAtTheUseSite() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("count : 0..10;", "count : 0..10; scores : BAG OF 0..10; art : (red, blue);"));
        assertEquals(List.of("details"), completionTexts(plan, "SELECT INTERLIS.elementCount(|) FROM Item"));
        assertEquals(List.of("items", "\\items", "parent[Link]"),
                completionTexts(plan, "SELECT INTERLIS.objectCount(|) FROM Parent"));
        assertTrue(completionTexts(plan, "SELECT INTERLIS.objectCount(|) FROM Item").isEmpty());
        assertTrue(completionTexts(plan, "SELECT ELEMENT_COUNT(|) FROM Item").containsAll(List.of("details", "scores")));
        assertEquals(List.of("category"), completionTexts(plan, "SELECT art AS category, ENUM_ROOT(cat|) FROM Item"));
        assertEquals(List.of("red"), completionTexts(plan, "SELECT art AS category FROM Item WHERE category == #r|"));
        assertEquals(List.of("geom"), completionTexts(plan, "SELECT shape AS geom, AREA(ge| FROM Item"));
        assertTrue(completionTexts(plan, "SELECT shape AS geom, LENGTH(ge|) FROM Item").isEmpty());
        assertEquals(List.of("copied"), completionTexts(plan, "SELECT count AS copied, STATE(cop|) FROM Item"));
        assertTrue(completionTexts(plan, "SELECT count / 2 AS half FROM Item WHERE half IS |").isEmpty());
        assertTrue(completionTexts(plan, "SELECT count / 2 AS half, STATE(hal|) FROM Item").isEmpty());
        assertEquals(List.of("half"), completionTexts(plan, "SELECT count / 2 AS half FROM Item WHERE DEFINED(hal|)"));
        String text = "SELECT cou FROM Item";
        var count = Iql.complete(plan, text, text.indexOf(" FROM")).stream()
                .filter(c -> c.text().equals("count")).findFirst().orElseThrow();
        assertTrue(count.description().contains("0..10"), count.description());
        assertEquals("cou", text.substring(count.start(), count.end()));
        for (var fn : List.of("AREA", "ENUM_ROOT", "INTERLIS.objectCount")) {
            var query = "SELECT count AS copied, " + fn + "(copied) FROM Item";
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 5));
            assertEquals(query.lastIndexOf("copied"), error.start());
            assertEquals("copied", query.substring(error.start(), error.end()));
        }
    }

    @Test
    void enforcesInterlisSpellingAndDecodesTextBeforeBinding() throws Exception {
        var plan = plan("Reference24");
        var query = Iql.compile(plan, """
                SELECT i->* FROM Reference24.Data.Item i !! comment
                WHERE NOT(i->required == "A\\"B\\\\C\\u00FC") AND #true
                """, 10);
        assertTrue(query.parameters().contains("A\"B\\Cü"));
        for (String condition : List.of("i.count > 1", "count = 1", "title == 'x'", "TRUE",
                "NOT count > 0", "#false -- old")) {
            var error = assertThrows(Iql.QueryException.class, () ->
                    Iql.compile(plan, "SELECT * FROM Item i WHERE " + condition, 10));
            assertEquals(Iql.Code.SYNTAX, error.code());
            assertFalse(error.corrections().isEmpty(), condition);
        }
    }

    @Test
    void contextualThisAndDefinedFollowTheSelectedOccurrence() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "structures-and-link.xtf")) {
            assertEquals(List.of(List.of("i1", "true", "false", "true")), rows(store, """
                    SELECT TID(THIS), DEFINED(THIS->count), count == UNDEFINED, count <> UNDEFINED
                    FROM Item i EXPAND details AS d
                    WHERE d->label == "first" AND EXISTS(details AS e WHERE THIS->label == e->label)
                    """));
        }
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT count FROM Item AS THIS", 10));
    }

    @Test
    void checksAllTruthValuesAndImplicationPrecedence() throws Exception {
        var plan = plan("Reference24");
        var values = List.of("#true", "#false", "details[3]->label == \"abc\"");
        var states = List.of("TRUE", "FALSE", "UNKNOWN");
        try (var store = open(plan, "structures-and-link.xtf")) {
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 3; j++) {
                    int result = i == 1 || j == 0 ? 0 : i == 0 ? j : 2;
                    String query = "SELECT (" + values.get(i) + " => " + values.get(j) + ") IS "
                            + states.get(result) + ", " + values.get(i) + " IS NOT " + states.get(j)
                            + " FROM Item";
                    assertEquals(List.of(List.of("true", Boolean.toString(i != j))), rows(store, query));
                }
            }
            assertEquals(List.of(List.of("false")), rows(store,
                    "SELECT #true OR #false => #false AS ok FROM Item WHERE ok IS FALSE"));
        }
        assertThrows(Iql.QueryException.class, () ->
                Iql.compile(plan, "SELECT #true => #true => #false FROM Item", 1));
    }

    @Test
    void separatesStructureObjectAndDistinctCounts() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "structures-and-link.xtf")) {
            assertEquals(List.of(List.of("2", "1", "1")), rows(store, """
                    SELECT INTERLIS.elementCount(details),
                           ELEMENT_COUNT(DISTINCT details[label == "first"]->label),
                           INTERLIS.objectCount(parent->items) FROM Item
                    """));
        }
        for (var function : List.of("INTERLIS.elementCount(parent->items)", "INTERLIS.objectCount(details)",
                "ELEMENT_COUNT(DISTINCT details)")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + function + " FROM Item", 10));
        }
    }

    @Test
    void bindsPriorColumnsOnceAndPreservesOnlyDirectOrigins() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "structures-and-link.xtf")) {
            try (var cursor = store.query("""
                    SELECT count AS original, original AS copy, original + 1 AS n, n + n AS twice
                    FROM Item WHERE twice > 10
                    """, QueryOptions.defaults(), CancellationToken.none())) {
                assertTrue(cursor.next());
                assertEquals(cursor.sourceValue(0).orElseThrow(), cursor.sourceValue(1).orElseThrow());
                assertTrue(cursor.sourceValue(2).isEmpty());
                assertEquals(12, cursor.getDecimal(3).intValueExact());
            }
            assertEquals(1, rows(store, "SELECT COUNT(*) AS n, n + 1 AS total FROM Item HAVING total == 2").size());
        }
        for (String columns : List.of("x AS x", "x, count AS x", "COUNT(*) AS n, SUM(n)")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + columns + " FROM Item", 1));
        }
    }

    @Test
    void evaluatesOnlyTheFirstTrueCaseBranchAndChecksAllBranchTypes() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "structures-and-link.xtf")) {
            assertEquals(List.of(List.of("ok", "1")), rows(store, """
                    SELECT CASE WHEN details[3]->label == "x" THEN "unknown"
                           WHEN count > 1 THEN "ok" ELSE "bad" END AS label, COUNT(*)
                    FROM Item GROUP BY ALL HAVING label == "ok"
                    """));
            assertEquals(List.of(List.of("0")), rows(store,
                    "SELECT COUNT(CASE WHEN #false THEN count + 1e40 END) FROM Item"));
        }
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                "SELECT CASE WHEN #true THEN count ELSE required END FROM Item", 10));
    }

    @Test
    void multipliesAndDividesWithoutFloatingPointOrPrematureOverflow() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "structures-and-link.xtf")) {
            for (String expression : List.of("1000 * 1000", "-1 / 3", "1 / 6", "-0.000000000000000001 / 2",
                    "99999999999999999999 / 99999999999999999998", "0.000000000000000001 * 0.5",
                    "99999999999999999999.999999999999999999 * 1", "2 / -7", "0 * 0")) {
                var parts = expression.split(" ");
                var x = new BigDecimal(parts[0]);
                var y = new BigDecimal(parts[2]);
                var rounding = RoundingMode.HALF_UP;
                var expected = parts[1].equals("*") ? x.multiply(y).setScale(18, rounding) : x.divide(y, 18, rounding);
                try (var row = store.query("SELECT " + expression + " FROM Item",
                        QueryOptions.defaults(), CancellationToken.none())) {
                    assertTrue(row.next());
                    assertEquals(0, expected.compareTo(row.getDecimal(0)), expression);
                }
            }
            assertEquals(List.of(List.of("1", "100")), rows(store,
                    "SELECT COUNT(*) AS Item, ROUND(100 * COUNT(count) / Item, 2) FROM Item"));
            assertEquals(List.of(List.of("0")), rows(store, "SELECT COUNT(count / 0) FROM Item"));
            assertEquals(List.of(List.of("1")), rows(store, "SELECT COUNT(*) FROM Item WHERE 1 + count * 2 == 11"));
            assertEquals(Iql.Code.PRECISION, assertThrows(Iql.QueryException.class, () ->
                    store.query("SELECT 1e19 * 10 FROM Item", QueryOptions.defaults(), CancellationToken.none())).code());
        }
    }

    @Test
    void queriesTheEntireCatalogBeforeApplyingHostLimits() throws Exception {
        var plan = plan("Reference24");
        try (var store = open(plan, "structures-and-link.xtf")) {
            try (var row = store.query("SELECT COUNT(*) FROM (SHOW CLASSES)",
                    new QueryOptions(1, 60, Map.of()), CancellationToken.none())) {
                assertTrue(row.next());
                assertEquals(2, row.getDecimal(0).intValueExact());
                assertTrue(row.occurrence().isEmpty());
                assertFalse(row.next());
                assertFalse(row.truncated());
            }
            assertEquals(rows(store, "SHOW CLASSES"), rows(store, "SELECT c->* FROM (SHOW CLASSES) c"));
            assertEquals(List.of(List.of("Item")), rows(store, """
                    SELECT name FROM (SHOW CLASSES) WHERE transferable AND attribute_count > 2 LIMIT 1
                    """));
            assertEquals(List.of(List.of("required")), rows(store,
                    "SELECT name FROM (DESCRIBE Item) WHERE mandatory"));
        }
        for (var column : List.of("TID(THIS)", "STATE(name)", "name IS MISSING", "name->x")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + column + " FROM (SHOW CLASSES)", 5));
        }
        assertTrue(IqlTest.completionTexts(plan, "SELECT c->| FROM (SHOW CLASSES) AS c").contains("attribute_count"));
    }

    @Test
    void distinguishesDirectAndInheritedClassPopulations() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("CLASS Parent =", "CLASS Base = END Base; CLASS Parent EXTENDS Base =")
                .replace("END Parent;", "END Parent; CLASS Child EXTENDS Parent = END Child;"));
        try (var store = open(plan, "structures-and-link.xtf")) {
            assertEquals(List.of(List.of("Base", "0", "1"), List.of("Child", "0", "0"),
                    List.of("Item", "1", "1"), List.of("Parent", "1", "1")), rows(store, """
                    SELECT name, direct_count, total_count FROM (SHOW CLASSES WITH COUNTS) ORDER BY name
                    """));
        }
    }

}
