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
import guru.interlis.xtf24.Xtf24Reader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IqlSpatialTest {
    private static final CancellationToken RUN = CancellationToken.none();
    private static final Path FIXTURES = Path.of(System.getProperty("testdata.dir"), "reference", "iox", "ili24");
    private static final String SOURCE = "SELECT COUNT(*) FROM Reference24.Data.Item i WHERE ";

    @TempDir Path directory;

    @Test
    void correlatesOneSpatialPairAndFiltersTheIndependentSideBeforeCheckingCrs() throws Exception {
        var plan = plan("EPSG:2056");
        var file = load(plan, "correlation.duckdb");
        String condition = "EXISTS(FROM Item j WHERE j->required == :label AND WITHIN(j->traces, i->shape))";
        var parameters = Map.of("label", "geo");
        assertEquals(Iql.compile(plan, SOURCE + condition, 5, parameters).sql(),
                Iql.compile(plan, SOURCE + condition.replace("FROM Item", "FROM Data.Item"), 5, parameters).sql());
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            if (store.spatialAvailable()) {
                for (var label : List.of("geo", "none")) {
                    var options = QueryOptions.defaults().withParameters(Map.of("label", label));
                    try (var rows = store.query(SOURCE + condition, options, RUN)) {
                        assertTrue(rows.next());
                        assertEquals(label.equals("geo") ? BigDecimal.ONE : BigDecimal.ZERO, rows.getDecimal(0));
                    }
                    try (var rows = store.query(SOURCE + "NOT(" + condition + ")", options, RUN)) {
                        assertTrue(rows.next());
                        assertEquals(label.equals("geo") ? BigDecimal.ZERO : BigDecimal.ONE, rows.getDecimal(0));
                    }
                }
            }
        }
        for (var invalid : List.of("FROM Item i WHERE INTERSECTS(i->shape, i->shape)",
                "FROM Item j WHERE INTERSECTS(j->shape, j->shape)", "FROM Item j WHERE j->required == \"geo\"",
                "FROM Item j WHERE DISJOINT(i->shape, j->shape)", "FROM Item j WHERE INTERSECTS(j->shape, i->shape) OR #true")) {
            assertEquals(Iql.Code.BINDING, assertThrows(Iql.QueryException.class,
                    () -> Iql.compile(plan, SOURCE + "EXISTS(" + invalid + ")", 10)).code());
        }
        String query = SOURCE + "EXISTS(FROM Item j WHERE INTERSECTS(i->shape, j->sh";
        assertTrue(Iql.complete(plan, query, query.length()).stream().anyMatch(s -> s.text().equals("shape")));
        var unknown = plan(null);
        var other = load(unknown, "unknown-correlation.duckdb");
        assertNull(preflight(other, Iql.compile(unknown, SOURCE + condition, 10, Map.of("label", "none"))));
        assertTrue(preflight(other, Iql.compile(unknown, SOURCE + condition, 10, Map.of("label", "geo"))).contains("unknown"));
    }

    @Test
    void bindsAnIndexedNativeSearchAndChecksTheCrsOnlyOnRelevantOccurrences() throws Exception {
        var lv95 = plan("EPSG:2056");
        var lv03 = plan("EPSG:21781");
        var unknown = plan(null);
        String radius = "WITHIN_DISTANCE(i->shape, POINT(2600000,1200000),500)";
        var compiled = Iql.compile(lv95, SOURCE + radius, 100);
        assertEquals(List.of(2600000.0, 1200000.0, 500.0), compiled.parameters());
        assertTrue(compiled.sql().contains("crs = 'EPSG:2056' AND ST_DWithin(geom, ST_Point(?, ?), ?)"));
        assertNull(preflight(load(lv95, "lv95.duckdb"), compiled));

        Path foreignGrid = load(lv03, "lv03.duckdb");
        var wrongCrs = Iql.compile(lv03, SOURCE + radius, 100);
        assertTrue(preflight(foreignGrid, wrongCrs).contains("requires LV95 (EPSG:2056)"));
        assertNull(preflight(foreignGrid, Iql.compile(lv03, SOURCE + "i->count == 5 AND " + radius, 100)));
        assertTrue(preflight(load(unknown, "unknown.duckdb"), Iql.compile(unknown, SOURCE + radius, 100))
                .contains("reference system is unknown"));

        var invalid = assertThrows(Iql.QueryException.class, () -> Iql.compile(lv95,
                SOURCE + radius.replace("i->shape", "i->required"), 100));
        assertTrue(invalid.getMessage().contains("requires a geometry attribute"));
    }

    @Test
    void measuresNativeSurfacesLinesAndDistancesAndComparesGeometriesInOneRow() throws Exception {
        var plan = plan("EPSG:2056");
        var file = load(plan, "measure.duckdb");
        String query = """
                SELECT AREA(shape) AS area, AREA(shapes), LENGTH(traces), DISTANCE(shape, POINT(:x, :y)) AS distance
                FROM Item WHERE INTERSECTS(shape, traces) AND WITHIN(traces, shape) AND DISJOINT(shape, shapes)
                AND AREA(shape) == 100 AND LENGTH(traces) BETWEEN 2 AND 3 ORDER BY distance
                """;
        var options = QueryOptions.defaults().withParameters(Map.of("x", 13, "y", 14));
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            if (!store.spatialAvailable()) {
                assertEquals(Iql.Code.SPATIAL, assertThrows(Iql.QueryException.class,
                        () -> store.query(query, options, RUN)).code());
                return;
            }
            try (var result = store.query("""
                    SELECT shape AS geom, AREA(geom) AS measured FROM Item
                    WHERE measured == 100 AND INTERSECTS(geom, traces)
                    """, QueryOptions.defaults(), RUN)) {
                assertTrue(result.next());
                assertTrue(result.occurrence(0).isPresent());
                assertTrue(result.sourceValue(0).isPresent());
                assertEquals(new BigDecimal("100"), result.getDecimal(1));
                assertFalse(result.next());
            }
            try (var result = store.query(query, options, RUN)) {
                assertTrue(result.next());
                assertEquals(new BigDecimal("100"), result.getDecimal(0));
                assertEquals(new BigDecimal("200"), result.getDecimal(1));
                assertEquals(2 * Math.sqrt(2), result.getDecimal(2).doubleValue(), 1e-12);
                assertEquals(new BigDecimal("5"), result.getDecimal(3));
                assertTrue(result.occurrence().isPresent());
                assertTrue(result.occurrence(0).isEmpty());
                assertFalse(result.next());
            }
            try (var result = store.query("""
                    SELECT DISTANCE(shape, POINT(13,14)) AS d, COUNT(*) FROM Item
                    GROUP BY d HAVING d == 5 ORDER BY d
                    """, QueryOptions.defaults(), RUN)) {
                assertTrue(result.next());
                assertEquals(new BigDecimal("5"), result.getDecimal(0));
                assertEquals(BigDecimal.ONE, result.getDecimal(1));
                assertFalse(result.next());
            }
            try (var result = store.query("""
                    SELECT DISTANCE(shape, POINT(-0.1, 0)) FROM Item
                    WHERE DISTANCE(shape, POINT(-0.1, 0)) == 0.1
                    """, QueryOptions.defaults(), RUN)) {
                assertTrue(result.next());
                assertEquals(new BigDecimal("0.1"), result.getDecimal(0));
            }
            var overflow = assertThrows(Iql.QueryException.class, () -> store.query(
                    "SELECT DISTANCE(shape, POINT(1e24, 1)) FROM Item", QueryOptions.defaults(), RUN));
            assertEquals(Iql.Code.PRECISION, overflow.code());
            var failure = assertThrows(Iql.QueryException.class,
                    () -> store.query("SELECT LENGTH(trace) FROM Item", QueryOptions.defaults(), RUN));
            assertEquals(Iql.Code.SPATIAL, failure.code());
            assertTrue(failure.getMessage().contains("no native projection"));
            try (var rows = store.query("SELECT LENGTH(trace) FROM Item WHERE required == \"other\"",
                    QueryOptions.defaults(), RUN)) {
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void usesPlanarXyForThreeDimensionalLinesAndPreservesUnknownSpatialResults() throws Exception {
        String text = Files.readString(FIXTURES.resolve("Reference24.ili"))
                .replace("    P = ", "    !!@CRS=EPSG:2056\n    P3 = COORD 0.00..100.00, 0.00..100.00, 0.00..100.00;\n    P = ")
                .replace("      trace :", "      route : POLYLINE WITH (STRAIGHTS) VERTEX P3;\n      trace :");
        var plan = compile(text);
        String xml = Files.readString(FIXTURES.resolve("geometry.xtf"))
                .replace("<trace>", """
                        <route><g:polyline>
                          <g:coord><g:c1>0</g:c1><g:c2>0</g:c2><g:c3>0</g:c3></g:coord>
                          <g:coord><g:c1>3</g:c1><g:c2>4</g:c2><g:c3>12</g:c3></g:coord>
                        </g:polyline></route><trace>
                        """).replace("</Data>", "<Item i:tid=\"empty\"/></Data>");
        var file = directory.resolve("route.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            String query = "SELECT LENGTH(route), DISTANCE(route, POINT(3,4)) FROM Item";
            if (!store.spatialAvailable()) {
                assertThrows(Iql.QueryException.class, () -> store.query(query, QueryOptions.defaults(), RUN));
                return;
            }
            try (var result = store.query(query, QueryOptions.defaults(), RUN)) {
                assertTrue(result.next());
                assertEquals(new BigDecimal("5"), result.getDecimal(0));
                assertEquals(BigDecimal.ZERO, result.getDecimal(1));
                assertTrue(result.next());
                assertNull(result.getDecimal(0));
                assertNull(result.getDecimal(1));
                assertFalse(result.next());
            }
            try (var result = store.query(SOURCE + "NOT(INTERSECTS(i->route, i->route))", QueryOptions.defaults(), RUN)) {
                assertTrue(result.next());
                assertEquals(BigDecimal.ZERO, result.getDecimal(0));
            }
        }
    }

    @Test
    void rejectsUnknownAndMismatchedGridsAndIncompatibleSpatialOperands() throws Exception {
        var mixed = compile(Files.readString(FIXTURES.resolve("Reference24.ili"))
                .replace("    P = ", "    !!@CRS=EPSG:21781\n    Old = COORD 0.00..100.00, 0.00..100.00;\n"
                        + "    !!@CRS=EPSG:2056\n    P = ")
                .replace("traces : MULTIPOLYLINE WITH (STRAIGHTS, ARCS) VERTEX P;",
                        "traces : MULTIPOLYLINE WITH (STRAIGHTS, ARCS) VERTEX Old;"));
        var file = load(mixed, "mixed.duckdb");
        assertTrue(preflight(file, Iql.compile(mixed, SOURCE + "WITHIN(i->traces, i->shape)", 10))
                .contains("matching coordinate reference systems"));
        assertTrue(preflight(file, Iql.compile(mixed, "SELECT LENGTH(traces) FROM Item", 10))
                .contains("LENGTH requires LV95"));
        assertTrue(preflight(file, Iql.compile(mixed, "SELECT DISTANCE(points, POINT(0, 0)) FROM Item", 10))
                .contains("reference system is unknown"));
        assertNull(preflight(file, Iql.compile(mixed, SOURCE + "required == \"n\" AND WITHIN(traces, shape)", 10)));
        for (String expression : List.of("AREA(i->traces) > 0", "LENGTH(i->shape) > 0", "AREA(shape) == LENGTH(trace)",
                "DISTANCE(i->shape, POINT(0, 0)) == count", "DISJOINT(shape, required)")) {
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(mixed, SOURCE + expression, 100));
            assertEquals(Iql.Code.BINDING, error.code(), expression);
        }
    }

    private Path load(TransferPlan plan, String name) throws Exception {
        var file = directory.resolve(name);
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(FIXTURES.resolve("geometry.xtf"));
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, RUN);
        }
        return file;
    }

    private static String preflight(Path file, Iql.Compiled compiled) throws Exception {
        var check = compiled.checks().getFirst();
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + file);
             var query = connection.prepareStatement(check.sql())) {
            for (int index = 0; index < check.parameters().size(); index++) {
                query.setObject(index + 1, check.parameters().get(index));
            }
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getString(1);
            }
        }
    }

    private static TransferPlan plan(String crs) throws Exception {
        String model = Files.readString(FIXTURES.resolve("Reference24.ili"));
        if (crs != null) {
            model = model.replace("    P = ", "    !!@CRS=" + crs + "\n    P = ");
        }
        return compile(model);
    }

    private static TransferPlan compile(String model) {
        var source = new SourceText(new SourceId("fixture:/Reference24.ili"), new SourceRevision(1), model);
        var root = new ModelSelector.ByName("Reference24", Optional.empty(), Optional.empty());
        var request = new CompilationRequest(List.of(root), SourceSet.of(Map.of(source.id(), source)),
                CompilerOptions.defaults());
        var compilation = assertInstanceOf(CompilationOutcome.Succeeded.class,
                CompilerEngines.create().compile(request, RUN));
        return assertInstanceOf(TransferPlanningResult.Ready.class,
                TransferPlanner.plan(compilation.schema(), TransferPlanner.Names.DECLARED)).plan();
    }
}
