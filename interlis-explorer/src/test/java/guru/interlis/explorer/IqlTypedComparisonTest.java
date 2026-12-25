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
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;

class IqlTypedComparisonTest {
    private static final String SELECT = "SELECT COUNT(*) FROM TypedComparison.Data.Item WHERE ";
    private static final CancellationToken RUN = CancellationToken.none();
    private static final String MODEL = """
            INTERLIS 2.4;
            MODEL TypedComparison AT "https://example.org" VERSION "1" =
              XMLNS "urn:typed-comparison";
              UNIT Kilometre [km] = 1000 [INTERLIS.m];
                SquareMetre [m2] = (INTERLIS.m * INTERLIS.m);
                Hectare [ha] = 10000 [m2];
                TripleMetre [tm] = 3 [INTERLIS.m];
              DOMAIN P = COORD 0.00..100.00, 0.00..100.00;
              DOMAIN State = (active, open);
                ExtendedState EXTENDS State = (waiting);
                UnrelatedState = (active, closed);
              TOPIC Data =
                UNIT LocalMetre [lm] = 2 [INTERLIS.m];
                CLASS Item =
                  area : 0..100 [m2];
                  shape : SURFACE WITH (STRAIGHTS) VERTEX P WITHOUT OVERLAPS > 0.01;
                  length : 0..100 [INTERLIS.m];
                  width : 0..200 [INTERLIS.m];
                  duration : 0..100 [INTERLIS.s];
                  distances : LIST {0..*} OF 0..100 [INTERLIS.m];
                  lengthKm : 0.000..1.000 [km];
                  unitless : 0..100;
                  primaryState : State;
                  secondaryState : State;
                  extendedState : ExtendedState;
                  unrelatedState : UnrelatedState;
                END Item;
              END Data;
            END TypedComparison.
            """;

    @TempDir Path temp;

    @Test
    void rejectsIncompatibleAttributesBeforeSqlExecution() {
        var plan = plan();
        Iql.compile(plan, SELECT + "AREA(shape) == area AND DISTANCE(shape, POINT(0,0)) == length", 10);
        assertComparisonError(plan, "AREA(shape) == length", "matching units (m or m²). Left operand [m²], right operand [m]");
        assertComparisonError(plan, "lengthKm == DISTANCE(shape, POINT(0,0))", "matching units");
        Iql.compile(plan, SELECT + "length * 2 == width AND length / width == 1 AND length / 2 == width", 10);
        for (String bad : List.of("length * width", "length / duration", "1 / width")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + bad + " FROM Item", 1));
        }
        assertComparisonError(plan, "length == duration", "matching units");
        Iql.compile(plan, SELECT + "area > 2 [TypedComparison.m2] AND length + 1 [INTERLIS.m] > 2 [m]", 10);
        Iql.compile(plan, SELECT + "area > :minimum [TypedComparison.m2]", 10, java.util.Map.of("minimum", 5));
        for (var unit : List.of("km", "INTERLIS.s", "unknown")) {
            String input = SELECT + "length > 2 [" + unit + "]";
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, input, 10));
            assertEquals(unit.substring(unit.lastIndexOf('.') + 1), input.substring(error.start(), error.end()));
            if (unit.equals("km")) assertTrue(error.getMessage().contains("requires unit conversion"));
        }
        assertComparisonError(plan, "length == lengthKm", "requires unit conversion");
        assertComparisonError(plan, "unitless == length", "matching units");
        assertComparisonError(plan, "primaryState == unrelatedState", "related enumeration types");
    }

    @Test
    void requiresExplicitConversionAndCompatibleUnits() {
        var plan = plan();
        for (var expression : List.of("INTERLIS.convertUnit(length)", "CONVERT_UNIT(length, INTERLIS.s)",
                "CONVERT_UNIT(unitless, km)", "CONVERT_UNIT(length, missing)",
                "INTERLIS.convertUnit(length) == INTERLIS.convertUnit(width)", "CONVERT_UNIT(width, km) == length")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + expression + " FROM Item", 5));
        }
        for (var prefix : List.of("Data.", "TypedComparison.Data.")) {
            assertEquals(List.of("lm"), IqlTest.completionTexts(plan, "SELECT CONVERT_UNIT(length, " + prefix + "l|) FROM Item"));
        }
        assertTrue(IqlTest.completionTexts(plan, "SELECT CONVERT_UNIT(length, TypedComparison.k|) FROM Item").contains("km"));
        assertEquals(List.of("km"), IqlTest.completionTexts(plan, "SELECT CONVERT_UNIT(length, k|) FROM Item"));
        assertEquals(List.of("km"), IqlTest.completionTexts(plan, SELECT + "length > 2 [k|]"));
    }

    @Test
    void qualifiesAmbiguousUnitNamesUnlessUsingResolvesTheShortName() {
        var plan = plan(MODEL + """
                MODEL OtherUnits AT "https://example.org" VERSION "1" =
                  XMLNS "urn:other-units";
                  UNIT Kilometre [km] = 1000 [INTERLIS.m];
                END OtherUnits.
                """, "TypedComparison", "OtherUnits");
        String query = "SELECT CONVERT_UNIT(length, k|m) FROM TypedComparison.Data.Item";
        assertEquals(List.of("OtherUnits.km", "TypedComparison.km"), IqlTest.completionTexts(plan, query));
        assertEquals(List.of("km"), IqlTest.completionTexts(plan, "USING TypedComparison " + query));
    }

    @Test
    void checksElementUnitsInsideAndAfterFiltering() {
        var plan = plan();
        Iql.compile(plan, SELECT + "ELEMENT_SUM(distances[THIS + Item->width > Item->length]) == width", 10);
        assertComparisonError(plan, "EXISTS(distances[THIS == Item->duration])", "matching units");
        assertComparisonError(plan, "ELEMENT_SUM(distances[THIS >= 1]) == duration", "matching units");
    }

    @Test
    void keepsUnitsThroughArithmeticAndRejectsIncompatibleOperands() {
        var plan = plan();
        Iql.compile(plan, SELECT + "ABS(AREA(shape) - area) > 1 AND ROUND(length + width) > length", 10);
        for (var invalid : List.of("area - width", "length + lengthKm", "ABS(length - width) + duration",
                "ROUND(AREA(shape)) + DISTANCE(shape, POINT(0,0))")) {
            assertEquals(Iql.Code.BINDING, assertThrows(Iql.QueryException.class,
                    () -> Iql.compile(plan, SELECT + invalid + " > 1", 10)).code());
        }
    }

    @Test
    void comparesEqualUnitsAndRelatedEnumerationsWithTheUsualLiterals() throws Exception {
        var plan = plan();
        Path database = temp.resolve("typed.duckdb");
        String transfer = """
                <i:transfer xmlns:i="http://www.interlis.ch/xtf/2.4/INTERLIS" xmlns="urn:typed-comparison">
                  <i:headersection><i:models><i:model>TypedComparison</i:model></i:models><i:sender>Fixture</i:sender></i:headersection>
                  <i:datasection><Data i:bid="b1">
                    <Item i:tid="one"><length>5</length><width>5</width><primaryState>active</primaryState>
                      <secondaryState>active</secondaryState><extendedState>active</extendedState></Item>
                    <Item i:tid="two"><length>5</length><width>4</width><primaryState>active</primaryState>
                      <secondaryState>active</secondaryState><extendedState>waiting</extendedState></Item>
                  </Data></i:datasection>
                </i:transfer>
                """;
        try (var store = DuckDbStore.open(database, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(transfer.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(database, plan)) {
            var queries = new ExplorerQueries(store);
            try (var grouped = store.query("""
                    SELECT CONVERT_UNIT(length, Data.lm) AS distance, COUNT(*)
                    FROM Data.Item WHERE CONVERT_UNIT(length, Data.lm) > 1 [Data.lm]
                    GROUP BY CONVERT_UNIT(length, TypedComparison.Data.lm)
                    """, QueryOptions.defaults(), RUN)) {
                assertTrue(grouped.next());
                assertEquals(new java.math.BigDecimal("2.5"), grouped.getDecimal(0));
                assertEquals(java.math.BigDecimal.TWO, grouped.getDecimal(1));
                assertFalse(grouped.next());
            }
            try (var cursor = store.query("""
                    SELECT CONVERT_UNIT(length, TypedComparison.km) AS km, CONVERT_UNIT(km, INTERLIS.m)
                    FROM Item WHERE INTERLIS.convertUnit(length) == 0.005 [km]
                    AND 5 [INTERLIS.m] == INTERLIS.convertUnit(km) AND INTERLIS.convertUnit(width) > 0
                    """, QueryOptions.defaults(), RUN)) {
                assertTrue(cursor.next());
                assertEquals(new java.math.BigDecimal("0.005"), cursor.getDecimal(0));
                assertEquals(new java.math.BigDecimal("5"), cursor.getDecimal(1));
                var result = assertInstanceOf(guru.interlis.model.NumericType.class, cursor.columns().getFirst().modelType().orElseThrow());
                assertTrue(result.range().unit().isPresent());
            }
            assertEquals(List.of(List.of("0.01")), queries.execute(ExplorerQueries.Mode.IQL,
                    "SELECT ROUND(CONVERT_UNIT(SUM(length), km), 3) FROM Item", new ExplorerQueries.Cancellation()).rows());
            try (var cursor = store.query("""
                    SELECT CONVERT_UNIT(:value [INTERLIS.m], tm), CONVERT_UNIT(1375 [m2], ha),
                           CONVERT_UNIT(lengthKm, INTERLIS.m)
                    FROM Item WHERE INTERLIS.convertUnit(length) == width
                    """, QueryOptions.defaults().withParameters(java.util.Map.of("value", 1)), RUN)) {
                assertTrue(cursor.next());
                assertEquals(new java.math.BigDecimal("0.333333333333333333"), cursor.getDecimal(0));
                assertEquals(new java.math.BigDecimal("0.1375"), cursor.getDecimal(1));
                assertNull(cursor.getObject(2));
                assertFalse(cursor.next());
            }
            var numeric = queries.execute(ExplorerQueries.Mode.IQL, SELECT + "length == width AND length > 4.5 AND 5 == length",
                    new ExplorerQueries.Cancellation());
            assertEquals(List.of(List.of("1")), numeric.rows());
            var enumeration = queries.execute(ExplorerQueries.Mode.IQL,
                    SELECT + "primaryState == secondaryState AND primaryState == extendedState AND #active == primaryState",
                    new ExplorerQueries.Cancellation());
            assertEquals(List.of(List.of("1")), enumeration.rows());
        }
    }

    private static void assertComparisonError(TransferPlan plan, String comparison, String message) {
        String query = SELECT + comparison;
        var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 100));
        assertEquals("==", query.substring(error.start(), error.end()));
        assertTrue(error.getMessage().contains(message), error::getMessage);
    }

    private static TransferPlan plan() {
        return plan(MODEL, "TypedComparison");
    }

    private static TransferPlan plan(String model, String... roots) {
        var source = new SourceText(new SourceId("fixture:/TypedComparison.ili"), new SourceRevision(1), model);
        var selected = java.util.Arrays.stream(roots).<ModelSelector>map(
                name -> new ModelSelector.ByName(name, Optional.empty(), Optional.empty())).toList();
        var request = new CompilationRequest(selected, SourceSet.of(Map.of(source.id(), source)), CompilerOptions.defaults());
        var outcome = CompilerEngines.create().compile(request, RUN);
        var schema = assertInstanceOf(CompilationOutcome.Succeeded.class, outcome, outcome::toString).schema();
        return assertInstanceOf(TransferPlanningResult.Ready.class,
                TransferPlanner.plan(schema, TransferPlanner.Names.DECLARED)).plan();
    }
}
