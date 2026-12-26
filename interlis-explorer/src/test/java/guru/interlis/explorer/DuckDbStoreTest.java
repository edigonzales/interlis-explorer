package guru.interlis.explorer;

import guru.interlis.explorer.projection.internal.GeometryProjection;

import guru.interlis.explorer.projection.Projection;
import guru.interlis.explorer.projection.Projection.*;
import guru.interlis.explorer.projection.ProjectionSchema;
import guru.interlis.explorer.projection.internal.StoreCodec;

import guru.interlis.compiler.CompilationOutcome;
import guru.interlis.compiler.CompilationRequest;
import guru.interlis.compiler.CompilerEngines;
import guru.interlis.compiler.CompilerOptions;
import guru.interlis.compiler.ModelSelector;
import guru.interlis.compiler.SourceSet;
import guru.interlis.execution.CancellationToken;
import guru.interlis.model.CollectionKind;
import guru.interlis.model.QualifiedName;
import guru.interlis.model.SymbolRef;
import guru.interlis.source.SourceId;
import guru.interlis.source.SourceRevision;
import guru.interlis.source.SourceText;
import guru.interlis.transfer.TransferEvent;
import guru.interlis.transfer.TransferGeometry;
import guru.interlis.transfer.TransferGeometry.Arc;
import guru.interlis.transfer.TransferGeometry.Coordinate;
import guru.interlis.transfer.TransferGeometry.CurvePart;
import guru.interlis.transfer.TransferGeometry.Polyline;
import guru.interlis.transfer.TransferIdentity.BasketId;
import guru.interlis.transfer.TransferIdentity.IdOrigin;
import guru.interlis.transfer.TransferIdentity.ObjectOid;
import guru.interlis.transfer.TransferIdentity.TransferId;
import guru.interlis.transfer.TransferObject;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferPlanner;
import guru.interlis.transfer.TransferPlanningResult;
import guru.interlis.transfer.TransferReader;
import guru.interlis.transfer.TransferValue.*;
import guru.interlis.xtf24.Xtf24Exception;
import guru.interlis.xtf24.Xtf24Reader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DuckDbStoreTest {
    private static final CancellationToken RUN = CancellationToken.none();
    private static final QualifiedName ITEM = QualifiedName.of("Reference24", "Data", "Item");
    private static final QualifiedName PARENT_ROLE = QualifiedName.of("Reference24", "Data", "Link", "parent");
    private static final BasketId BASKET = new BasketId("b1", IdOrigin.SOURCE);
    private static final SourceId SOURCE = new SourceId("fixture:/Reference24.xtf");

    @TempDir Path temp;

    @Test
    void portableRowsMatchThePhysicalStoreAndCompletionCatalog() throws Exception {
        var plan = compile();
        var file = temp.resolve("portable.duckdb");
        var xml = fixture("structures-and-link.xtf");
        var rows = new ArrayList<Row>();
        try (var input = Files.newInputStream(xml);
             var reader = new Xtf24Reader(plan, input)) {
            var projection = new Projection(reader, RUN, rows::add);
            assertTrue(projection.advance());
            assertEquals(1, rows.size());
            assertInstanceOf(TransferRow.class, rows.getFirst());
            while (projection.advance()) RUN.throwIfCancellationRequested();
        }
        assertEquals(List.of("Parent", "yes", "second", "first", "5", "linked"), rows.stream()
                .filter(Scalar.class::isInstance).map(Scalar.class::cast)
                .map(s -> s.text() == null ? s.plain() : s.text()).toList());
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(xml);
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, RUN);
        }
        try (var db = DriverManager.getConnection("jdbc:duckdb:" + file);
             var sql = db.createStatement()) {
            for (var table : ProjectionSchema.catalog(List.of()).sources()) {
                var type = switch (table.name()) {
                    case "transfer" -> TransferRow.class;
                    case "basket" -> BasketRow.class;
                    case "object" -> ObjectRow.class;
                    case "scalar" -> Scalar.class;
                    case "reference" -> ReferenceRow.class;
                    default -> throw new AssertionError(table.name());
                };
                var columns = type.getRecordComponents();
                try (var result = sql.executeQuery("SELECT * FROM " + table.name() + " ORDER BY rowid")) {
                    assertEquals(columns.length, result.getMetaData().getColumnCount());
                    assertEquals(columns.length, table.columns().size());
                    for (var row : rows.stream().filter(type::isInstance).toList()) {
                        assertTrue(result.next(), table.name());
                        for (int i = 0; i < columns.length; i++) {
                            var name = result.getMetaData().getColumnName(i + 1);
                            assertEquals(table.columns().get(i), name);
                            var expected = columns[i].getAccessor().invoke(row);
                            if (name.equals("target_position")) {
                                assertNull(expected);
                                assertEquals(1, result.getLong(i + 1));
                            } else {
                                assertEquals(java.util.Objects.toString(expected, null), result.getString(i + 1), name);
                            }
                        }
                    }
                    assertFalse(result.next(), table.name());
                }
            }
        }
    }

    @Test
    void resolvesOnlyUniqueKeysInTheRequestedNamespaceAndBasket() throws Exception {
        // Two stable candidates share an OID. A local TID has the same spelling.
        try (var db = DriverManager.getConnection("jdbc:duckdb:");
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE basket AS SELECT * FROM (VALUES (1,'local'),(2,'other')) b(position,bid)");
            sql.execute("""
                    CREATE TABLE object AS SELECT * FROM (VALUES
                        (1,1,'source',NULL), (2,1,'key',NULL), (3,1,'a','key'), (4,2,'b','key'), (5,2,'foreign',NULL)
                    ) o(position,basket_position,tid,oid)
                    """);
            sql.execute("""
                    CREATE TABLE reference AS SELECT * FROM (VALUES
                        (1,1,false,'key',    false,NULL,   NULL::INTEGER),
                        (1,2,true, 'key',    false,NULL,   NULL),
                        (1,3,true, 'key',    true, NULL,   NULL),
                        (1,4,true, 'key',    true, 'other',NULL),
                        (1,5,true, 'key',    false,'other',NULL),
                        (1,6,false,'foreign',false,NULL,   NULL),
                        (1,7,false,'foreign',true, NULL,   NULL),
                        (1,8,false,'key',    true, 'other',NULL)
                    ) r(source_position,position,stable,target_key,external,target_basket,target_position)
                    """);
            StoreProjection.resolveReferences(db);
            try (var targets = sql.executeQuery("SELECT target_position FROM reference ORDER BY position")) {
                for (Integer expected : new Integer[]{2, 3, null, 4, null, null, 5, null}) {
                    assertTrue(targets.next());
                    assertEquals(expected, targets.getObject(1));
                }
                assertFalse(targets.next());
            }
        }
    }

    @Test
    void storesTheOidOfAnInheritedObjectOnlyInTheStableTopic() throws Exception {
        var plan = compile("""
                INTERLIS 2.4;
                MODEL Identity AT "https://example.org" VERSION "1" =
                  TOPIC Base = CLASS Item = END Item; END Base;
                  TOPIC Local EXTENDS Base =
                    BASKET OID AS INTERLIS.NOOID;
                    OID AS INTERLIS.NOOID;
                  END Local;
                  TOPIC Stable EXTENDS Base = OID AS INTERLIS.UUIDOID; END Stable;
                END Identity.
                """, "Identity");
        String uuid = "a9b02ef8-8761-4aa8-8843-1f2b7daaf423";
        var wire = """
                <i:transfer xmlns:i="http://www.interlis.ch/xtf/2.4/INTERLIS"
                            xmlns="http://www.interlis.ch/xtf/2.4/Identity">
                  <i:headersection><i:models><i:model>Identity</i:model></i:models></i:headersection>
                  <i:datasection>
                    <Local i:bid="local"><Item i:tid="one"/></Local>
                    <Stable i:bid="stable"><Item i:tid="%s"/></Stable>
                  </i:datasection>
                </i:transfer>
                """.formatted(uuid).getBytes(StandardCharsets.UTF_8);
        try (var store = DuckDbStore.open(temp.resolve("identity.duckdb"), plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(wire), Optional.of(SOURCE))) {
            store.importTransfer(reader, RUN);
            var localBasket = new BasketId("local", IdOrigin.SOURCE);
            var local = store.find(localBasket, new TransferId("one", IdOrigin.SOURCE)).orElseThrow();
            assertTrue(local.object().identity().oid().isEmpty());
            assertTrue(store.find(localBasket, new ObjectOid("one")).isEmpty());
            assertTrue(store.objectContext(local.position()).orElseThrow().basket().stableOid().isEmpty());
            var stable = store.find(new BasketId("stable", IdOrigin.SOURCE), new ObjectOid(uuid)).orElseThrow();
            assertEquals(Optional.of(new ObjectOid(uuid)), stable.object().identity().oid());
            assertEquals(local.object().type(), stable.object().type());
            var exported = new ByteArrayOutputStream();
            store.exportTransfer(exported, RUN);
            assertEquals(read(plan, new ByteArrayInputStream(wire)),
                    read(plan, new ByteArrayInputStream(exported.toByteArray())));
        }
    }

    @Test
    void rebindsObjectsAndNavigatesEmbeddedAssociation() throws Exception {
        var file = temp.resolve("objects.duckdb");
        var inputPlan = compile();
        try (var store = DuckDbStore.open(file, inputPlan);
             var input = Files.newInputStream(fixture("structures-and-link.xtf"));
             var reader = new Xtf24Reader(inputPlan, input, Optional.of(SOURCE))) {
            store.importTransfer(reader, RUN);
        }

        var plan = compile("!! New source revision with the same declarations.\n" + model());
        assertNotEquals(inputPlan.snapshotId(), plan.snapshotId());
        try (var store = DuckDbStore.open(file, plan)) {
            var basketTopics = store.basketTopics();
            assertEquals(Set.of(symbol(plan, QualifiedName.of("Reference24", "Data"))), basketTopics);
            assertThrows(UnsupportedOperationException.class, basketTopics::clear);
            var items = store.objects(ITEM);
            assertEquals(1, items.size());
            var item = store.find(BASKET, new TransferId("i1", IdOrigin.SOURCE)).orElseThrow();
            assertEquals(items.getFirst(), item);
            assertEquals(plan.snapshotId(), item.object().type().snapshot());
            assertEquals(Optional.of(SOURCE), item.object().identity().source());

            var details = assertInstanceOf(Repeated.class, item.object().value(symbol(plan, ITEM.child("details"))).orElseThrow());
            assertEquals(CollectionKind.LIST, details.kind());
            var detail = QualifiedName.of("Reference24", "Detail");
            assertEquals(List.of(new Text("second"), new Text("first")), details.values().stream()
                    .map(Structured.class::cast)
                    .peek(value -> assertEquals(symbol(plan, detail), value.type()))
                    .map(value -> value.value(symbol(plan, detail.child("label"))).orElseThrow()).toList());

            var relation = assertInstanceOf(Structured.class,
                    item.object().value(symbol(plan, PARENT_ROLE)).orElseThrow());
            assertEquals(new Text("linked"), relation.value(symbol(plan, QualifiedName.of("Reference24", "Data", "Link", "note")))
                    .orElseThrow());
            var parent = store.find(BASKET, new TransferId("p1", IdOrigin.SOURCE)).orElseThrow();
            var outgoing = store.outgoing(item.position());
            assertEquals(1, outgoing.size());
            var link = outgoing.getFirst();
            assertEquals(PARENT_ROLE, link.slot());
            assertEquals(relation.value(symbol(plan, PARENT_ROLE)).orElseThrow(), link.reference());
            assertEquals(Optional.of(parent), link.target());
            assertEquals(List.of(new DuckDbStore.ResolvedReference(item.position(), PARENT_ROLE, link.reference(),
                            parent.position())),
                    store.resolvedReferences(Set.of(item.position(), parent.position()), Set.of(PARENT_ROLE)));
            assertTrue(store.resolvedReferences(Set.of(item.position()), Set.of(ITEM.child("required"))).isEmpty());
            assertEquals(List.of(item), store.incoming(parent.position()));
            var related = store.relationships(parent, 1);
            assertFalse(related.limited());
            assertEquals(1, related.associations().size());
            var association = related.associations().getFirst();
            assertEquals(item, association.source());
            assertEquals("items", association.embeddedOwner().name().declared().last());
            assertEquals(parent.position(), association.targets().get(link.reference()));
            assertEquals(related.associations(), store.relationships(item, 1).associations());
            assertTrue(store.relationships(parent, 0).limited());
            assertThrows(UnsupportedOperationException.class, related.associations()::clear);

            var output = new ByteArrayOutputStream();
            store.exportTransfer(output, RUN);
            try (var original = Files.newInputStream(fixture("structures-and-link.xtf"))) {
                assertEquals(read(plan, original), read(plan, new ByteArrayInputStream(output.toByteArray())));
            }
        }

        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + file);
             var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT tid FROM object
                     WHERE type_name = 'Reference24.Data.Item'
                       AND CAST(json_extract_string(fields, '$."Reference24.Data.Item.count"[2]') AS INTEGER) = 5
                     """)) {
            assertTrue(rows.next());
            assertEquals("i1", rows.getString("tid"));
            assertFalse(rows.next());
        }
        var incompatible = compile(model().replace("count : ", "quantity : "));
        var failure = assertThrows(IllegalArgumentException.class, () -> DuckDbStore.open(file, incompatible));
        assertTrue(failure.getMessage().contains("Incompatible transfer plan"));
        assertTrue(failure.getMessage().contains("Reference24.Data.Item.count"));
    }

    @Test
    void refusesToGuessAnExportEncodingForNeutralEvents() throws Exception {
        var plan = compile();
        var file = temp.resolve("neutral.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(fixture("structures-and-link.xtf"));
             var reader = new Xtf24Reader(plan, input);
             var neutral = new TransferReader(plan) {
                 @Override protected Optional<TransferEvent> readEvent(CancellationToken token) {
                     return reader.readNext(token);
                 }

                 @Override protected void release() {}
             }) {
            store.importTransfer(neutral, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            assertTrue(store.hasTransfer());
            assertTrue(store.encoding().isEmpty());
            assertEquals(1, store.objects(ITEM).size());
            var output = new ByteArrayOutputStream();
            assertThrows(IllegalStateException.class, () -> store.exportTransfer(output, RUN));
            assertEquals(0, output.size());
        }
    }

    @Test
    void requiresReimportBeforeUsingAnUnsignedStore() throws Exception {
        var plan = compile();
        var file = temp.resolve("unsigned.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(fixture("structures-and-link.xtf"));
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, RUN);
        }
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + file);
             var statement = connection.createStatement()) {
            statement.execute("UPDATE transfer SET metadata = json_array(metadata->0, metadata->1, metadata->2, metadata->3)");
        }
        var failure = assertThrows(IllegalArgumentException.class, () -> DuckDbStore.openReadOnly(file, plan));
        assertTrue(failure.getMessage().contains("Reimport"));
        assertThrows(IllegalArgumentException.class, () -> DuckDbStore.open(file, plan));
    }

    @Test
    void rejectsSameNamedButIncompatibleProjectionsOnOpen() throws Exception {
        var file = temp.resolve("schema.duckdb");
        var plan = compile();
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(fixture("structures-and-link.xtf"));
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, RUN);
        }
        for (String changed : List.of(model().replace("count : 0..10", "count : TEXT"),
                model().replace("parent -- {0..1}", "parent (EXTERNAL) -- {0..1}"),
                model().replace("    P = ", "    !!@CRS=EPSG:2056\n    P = "),
                model().replace("count : 0..10", "count : 0..10 [INTERLIS.m]"))) {
            var other = compile(changed);
            assertThrows(IllegalArgumentException.class, () -> DuckDbStore.openReadOnly(file, other));
            assertThrows(IllegalArgumentException.class, () -> DuckDbStore.open(file, other));
        }
    }

    @Test
    void committedTransferWithoutBasketsHasNoBasketTopics() throws Exception {
        var plan = compile();
        var transfer = """
                <i:transfer xmlns:i="http://www.interlis.ch/xtf/2.4/INTERLIS">
                  <i:headersection>
                    <i:models><i:model>Reference24</i:model></i:models>
                    <i:sender>test</i:sender>
                  </i:headersection>
                  <i:datasection/>
                </i:transfer>
                """;
        try (var store = DuckDbStore.open(temp.resolve("no-baskets.duckdb"), plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(transfer.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
            assertTrue(store.hasTransfer());
            assertEquals(Set.of(), store.basketTopics());
        }
    }

    @Test
    void limitsExactTypeInTransferOrder() throws Exception {
        var plan = compile();
        try (var store = DuckDbStore.open(temp.resolve("limited.duckdb"), plan);
             var input = Files.newInputStream(fixture("objects-in-transfer-order.xtf"));
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, RUN);

            var items = store.objects(ITEM, 2);
            assertEquals(List.of("i2", "i1"), items.stream()
                    .map(item -> item.object().identity().tid().orElseThrow().value())
                    .toList());
            assertEquals(List.of(items.getFirst()), store.objects(ITEM, 1));
            assertEquals(List.of(), store.objects(ITEM, 0));
            assertThrows(IllegalArgumentException.class, () -> store.objects(ITEM, -1));
        }
    }

    @Test
    void readsIndexedPositionsAndOnlyIncomingAssociationSources() throws Exception {
        var plan = compile(Files.readString(fixture("RelationsDemo.ili")), "RelationsDemo");
        var xml = Files.readString(fixture("relations-demo.xtf")).replace("</Data>", """
                <Item i:tid="only-attribute">
                  <details><Detail><owner i:ref="p1"/></Detail></details>
                </Item>
                <Item i:tid="plain-embedded"><parent i:ref="p1"/></Item>
                </Data>
                """);
        try (var store = DuckDbStore.open(temp.resolve("relations.duckdb"), plan);
             var input = new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, RUN);
            var parent = store.find(BASKET, new TransferId("p1", IdOrigin.SOURCE)).orElseThrow();
            var item = store.find(BASKET, new TransferId("i1", IdOrigin.SOURCE)).orElseThrow();
            assertEquals(Optional.of(parent), store.objectAt(parent.position()));
            assertTrue(store.objectAt(999).isEmpty());
            assertEquals(List.of(OptionalLong.of(parent.position()), OptionalLong.of(parent.position())),
                    store.referencePositions(item.position()).stream()
                            .map(DuckDbStore.ReferencePosition::targetPosition).toList());
            var missing = store.find(BASKET, new TransferId("i2", IdOrigin.SOURCE)).orElseThrow();
            var unresolved = store.referencePositions(missing.position()).getFirst();
            assertEquals("p404", unresolved.reference().target().value());
            assertTrue(unresolved.targetPosition().isEmpty());

            assertEquals(List.of("i1", "r1", "plain-embedded"),
                    store.incomingRoleSources(parent.position(), 10).stream()
                            .map(source -> source.object().identity().tid().orElseThrow().value()).toList());
            assertEquals(List.of(item), store.incomingRoleSources(parent.position(), 1));
            assertEquals(List.of(), store.incomingRoleSources(parent.position(), 0));
            assertThrows(IllegalArgumentException.class, () -> store.incomingRoleSources(parent.position(), -1));
        }
    }

    @Test
    void exportsExactGeometryAfterReopening() throws Exception {
        var file = temp.resolve("geometry.duckdb");
        var plan = compile();
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(fixture("geometry.xtf"));
             var reader = new Xtf24Reader(plan, input, Optional.of(SOURCE))) {
            store.importTransfer(reader, RUN);
        }

        var rebound = compile("!! New source revision with the same declarations.\n" + model());
        var output = new ByteArrayOutputStream();
        try (var store = DuckDbStore.open(file, rebound)) {
            var object = store.find(BASKET, new TransferId("i1", IdOrigin.SOURCE)).orElseThrow().object();
            var line = assertInstanceOf(Polyline.class, object.value(symbol(rebound, ITEM.child("trace"))).orElseThrow());
            var arc = assertInstanceOf(Arc.class, line.parts().getFirst().segments().getFirst());
            var one = new NumberValue("1.00", new BigDecimal("1.00"));
            assertEquals(List.of(one, one), arc.support().ordinates());
            assertEquals(one, arc.radius().orElseThrow().sourceValue());
            assertEquals("2.00", arc.end().ordinates().getFirst().lexeme());
            store.exportTransfer(output, RUN);
        }
        try (var original = Files.newInputStream(fixture("geometry.xtf"))) {
            assertEquals(read(rebound, original), read(rebound, new ByteArrayInputStream(output.toByteArray())));
        }

        try (var store = DuckDbStore.openReadOnly(file, rebound);
             var connection = store.duplicateForQuery();
             var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT value_path, CAST(geom AS VARCHAR), projection_error
                     FROM geometry ORDER BY value_path
                     """)) {
            assertTrue(rows.next());
            assertEquals("/Reference24.Data.Item.points", rows.getString(1));
            assertTrue(rows.getString(2).startsWith("MULTIPOINT"));
            assertNull(rows.getString(3));
            assertTrue(rows.next());
            assertTrue(rows.getString(2).startsWith("POLYGON"));
            assertTrue(rows.next());
            assertTrue(rows.getString(2).startsWith("MULTIPOLYGON"));
            assertTrue(rows.next());
            assertEquals("/Reference24.Data.Item.trace", rows.getString(1));
            assertNull(rows.getString(2));
            assertTrue(rows.getString(3).contains("explicit radius"));
            assertTrue(rows.next());
            assertTrue(rows.getString(2).startsWith("MULTILINESTRING"));
            assertFalse(rows.next());
        }
        try (var store = DuckDbStore.openReadOnly(file, rebound);
             var cursor = store.query("SELECT points, trace FROM Item", QueryOptions.defaults(), RUN)) {
            assertTrue(cursor.next());
            assertEquals(QueryCursor.State.VALUE, cursor.state(0));
            var wkb = assertInstanceOf(byte[].class, cursor.getObject(0));
            assertEquals("MULTIPOINT", cursor.geometry(0).orElseThrow().geometryType().orElseThrow());
            assertEquals(51, wkb.length);
            assertEquals(QueryCursor.State.PROJECTION_ERROR, cursor.state(1));
            assertNull(cursor.getObject(1));
            assertInstanceOf(Polyline.class, cursor.sourceValue(1).orElseThrow());
            assertTrue(cursor.geometry(1).orElseThrow().projectionError().orElseThrow().contains("explicit radius"));
            assertFalse(cursor.next());
        }
    }

    @Test
    void flushesNativeGeometriesAndDiagnosticsWithinTheImportTransaction() throws Exception {
        var plan = compile();
        try (var connection = DriverManager.getConnection("jdbc:duckdb:");
             var statement = connection.createStatement();
             var input = Files.newInputStream(fixture("geometry.xtf"))) {
            StoreProjection.createSchema(connection, false);
            connection.setAutoCommit(false);
            // Start the transaction with a query, as the import does when checking the transfer header.
            try (var rows = statement.executeQuery("SELECT * FROM geometry")) {
                assertFalse(rows.next());
            }
            try (var projection = new StoreProjection(connection, plan, new StoreCodec(plan), RUN)) {
                long position = 0;
                for (var event : read(plan, input)) {
                    if (event instanceof TransferEvent.StartBasket basket) projection.startBasket(basket);
                    if (event instanceof TransferEvent.ObjectEvent item) projection.project(++position, item.object().data());
                }
                projection.flush();
                // The native rows must already be visible before finish builds the indexes.
                try (var rows = statement.executeQuery("""
                        SELECT count(geom), count(projection_error), min(projection_error)
                        FROM geometry
                        """)) {
                    assertTrue(rows.next());
                    assertEquals(4, rows.getInt(1));
                    assertEquals(1, rows.getInt(2));
                    assertTrue(rows.getString(3).contains("explicit radius"));
                }
            }
            connection.rollback();
            try (var rows = statement.executeQuery("SELECT * FROM geometry")) {
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void preservesMixed2dAnd3dWkbAfterReopening() throws Exception {
        var file = temp.resolve("mixed-dimensions.duckdb");
        var plan = compile(model().replace("    P = ", "    !!@CRS=EPSG:2056\n    P = ")
                .replace("DOMAIN", """
                        DOMAIN
                          !!@CRS=EPSG:4979
                          P3 = COORD 0.00..100.00, 0.00..100.00, 0.00..100.00;""")
                .replace("points :", """
                        point : P;
                        point3 : P3;
                        line3 : POLYLINE WITH (STRAIGHTS) VERTEX P3;
                        points :"""));
        var xml = Files.readString(fixture("geometry.xtf")).replace("<points>", """
                <point><g:coord><g:c1>1.00</g:c1><g:c2>2</g:c2></g:coord></point>
                <point3><g:coord><g:c1>1.00E0</g:c1><g:c2>2</g:c2><g:c3>3.25</g:c3></g:coord></point3>
                <line3><g:polyline>
                  <g:coord><g:c1>1</g:c1><g:c2>2</g:c2><g:c3>3.25</g:c3></g:coord>
                  <g:coord><g:c1>4</g:c1><g:c2>5</g:c2><g:c3>6.75</g:c3></g:coord>
                </g:polyline></line3>
                <points>""");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var cursor = store.query("SELECT point[1], point3[3] FROM Item WHERE point[2] == 2 AND point3[1] == 1",
                     QueryOptions.defaults(), RUN)) {
            assertTrue(cursor.next());
            assertEquals("1", cursor.getDecimal(0).toPlainString());
            assertEquals("3.25", cursor.getDecimal(1).toPlainString());
            assertInstanceOf(TransferGeometry.class, cursor.sourceValue(1).orElseThrow());
        }
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                "SELECT point[1] == point3[1] FROM Item", 5));
        for (var axis : List.of("point3[4]", "point[FIRST]", "points[1]")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT " + axis + " FROM Item", 5));
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var cursor = store.query("SELECT point, point3, line3, points, traces, shape, shapes FROM Item",
                     QueryOptions.defaults(), RUN)) {
            assertTrue(cursor.next());
            assertEquals("EPSG:4979", cursor.geometry(1).orElseThrow().crs().orElseThrow());
            assertEquals("POINT Z (1 2 3.25)", cursor.getString(1));
            assertEquals("LINESTRING Z (1 2 3.25, 4 5 6.75)", cursor.getString(2));
            for (int i = 0; i < cursor.columns().size(); i++) {
                var original = assertInstanceOf(TransferGeometry.class, cursor.sourceValue(i).orElseThrow());
                assertArrayEquals(GeometryProjection.encode(original, 0.005),
                        assertInstanceOf(byte[].class, cursor.getObject(i)), cursor.columns().get(i).label());
            }
            assertFalse(cursor.next());
        }
    }

    @Test
    void splitsImportedObjectsAndProjectionsAfter16384Rows() throws Exception {
        var file = temp.resolve("explorer's data.duckdb");
        var plan = compile();
        // The fixture already contains one object, one scalar and five geometry occurrences.
        var items = new StringBuilder();
        for (int i = 1; i <= 16_384; i++) {
            items.append("<Item i:tid=\"point").append(i).append("\"><required>geo</required>")
                    .append("<points><g:multicoord><g:coord><g:c1>1</g:c1><g:c2>2</g:c2></g:coord>")
                    .append("</g:multicoord></points></Item>");
        }
        var xml = Files.readString(fixture("geometry.xtf")).replace("</Data>", items + "</Data>");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var connection = store.duplicateForQuery();
             var statement = connection.createStatement()) {
            assertEquals(List.of(16_384L, 1L), rowGroupSizes(statement, "object"));
            assertEquals(List.of(16_384L, 1L), rowGroupSizes(statement, "scalar"));
            assertEquals(List.of(16_384L, 5L), rowGroupSizes(statement, "geometry"));
            var last = store.objectAt(16_385).orElseThrow();
            assertEquals("point16384", last.object().identity().tid().orElseThrow().value());
        }
    }

    private static List<Long> rowGroupSizes(Statement statement, String table) throws SQLException {
        try (var rows = statement.executeQuery("""
                SELECT sum(count) FROM pragma_storage_info('%s')
                WHERE column_name IN ('position', 'source_position') AND segment_type = 'BIGINT'
                GROUP BY row_group_id ORDER BY row_group_id
                """.formatted(table))) {
            var sizes = new ArrayList<Long>();
            while (rows.next()) sizes.add(rows.getLong(1));
            return sizes;
        }
    }

    @Test
    void enablesShreddingForSmallGeometryGroupsOnImportConnections() throws Exception {
        var file = temp.resolve("geometry-storage.duckdb");
        try (var store = DuckDbStore.open(file, compile());
             var connection = store.duplicateForImport();
             var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT current_setting('geometry_minimum_shredding_size')")) {
            assertFalse(store.hasTransfer());
            assertTrue(rows.next());
            assertEquals(0L, rows.getLong(1));
            assertFalse(rows.wasNull());
        }
    }

    @Test
    void avoidsZstdForMixedGeometriesAndKeepsShreddedLinesCompressed() throws Exception {
        var plan = compile();
        assertEquals(Set.of("ALP", "BitPacking"), geometryCompression(plan, 32, false));
        assertEquals(Set.of("DICT_FSST"), geometryCompression(plan, 32, true));
        // Long lines exceed the dictionary's entry size. DuckDB would choose ZSTD for this mixed group.
        assertEquals(Set.of("Uncompressed"), geometryCompression(plan, 1024, true));
    }

    private Set<String> geometryCompression(TransferPlan plan, int vertices, boolean mixed) throws Exception {
        var file = temp.resolve((mixed ? "mixed-" : "lines-") + vertices + ".duckdb");
        var items = new StringBuilder();
        for (int line = 0; line < 8; line++) {
            items.append("<Item i:tid=\"line").append(line).append("\"><required>geo</required>");
            if (mixed && line == 0) {
                items.append("""
                        <points><g:multicoord><g:coord><g:c1>1</g:c1><g:c2>2</g:c2></g:coord></g:multicoord></points>
                        """);
            }
            items.append("<trace><g:polyline>");
            for (int x = 0; x < vertices; x++) {
                items.append("<g:coord><g:c1>").append(BigDecimal.valueOf(x, 2))
                        .append("</g:c1><g:c2>").append(BigDecimal.valueOf(x + line, 2)).append("</g:c2></g:coord>");
            }
            items.append("</g:polyline></trace></Item>");
        }
        var xml = Files.readString(fixture("simple.xtf"))
                .replace("<Data ", "<Data xmlns:g=\"http://www.interlis.ch/geometry/1.0\" ")
                .replace("</Data>", items + "</Data>");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var connection = store.duplicateForQuery();
             var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT count(geom) FROM geometry")) {
                assertTrue(rows.next());
                assertEquals(mixed ? 9 : 8, rows.getInt(1));
            }
            assertEquals(Set.of("ZSTD"), compression(statement, "object", "fields"));
            return compression(statement, "geometry", "geom");
        }
    }

    private static Set<String> compression(Statement statement, String table, String column) throws SQLException {
        try (var rows = statement.executeQuery("""
                SELECT compression FROM pragma_storage_info('%s')
                WHERE column_name = '%s' AND segment_type <> 'VALIDITY'
                """.formatted(table, column))) {
            var methods = new HashSet<String>();
            while (rows.next()) methods.add(rows.getString(1));
            return methods;
        }
    }

    @Test
    void derivesGeometryAtTheExactCollectionOccurrenceAndUsesModelCrs() throws Exception {
        var file = temp.resolve("nested-geometry.duckdb");
        var plan = compile(model().replace("    P = ", "    !!@CRS=EPSG:2056\n    P = ")
                .replace("    label : TEXT*20;", "    label : TEXT*20;\n    point : P;"));
        var xml = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<label>second</label>",
                        "<label>second</label><point><g:coord><g:c1>1.00</g:c1><g:c2>2.00</g:c2></g:coord></point>")
                .replace("<label>first</label>",
                        "<label>first</label><point><g:coord><g:c1>3.00</g:c1><g:c2>4.00</g:c2></g:coord></point>")
                .replace("xmlns=\"urn:reference24\"", "xmlns=\"urn:reference24\" xmlns:g=\"http://www.interlis.ch/geometry/1.0\"");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var connection = store.duplicateForQuery();
             var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT s.text_value, g.crs, CAST(g.geom AS VARCHAR)
                     FROM scalar s JOIN geometry g ON g.source_position = s.source_position
                       AND replace(g.value_path, '/Reference24.Detail.point', '/Reference24.Detail.label') = s.value_path
                     ORDER BY g.value_path
                     """)) {
            assertTrue(rows.next());
            assertEquals("second", rows.getString(1));
            assertEquals("EPSG:2056", rows.getString(2));
            assertEquals("POINT (1 2)", rows.getString(3));
            assertTrue(rows.next());
            assertEquals("first", rows.getString(1));
            assertEquals("POINT (3 4)", rows.getString(3));
            assertFalse(rows.next());
        }
    }

    @Test
    void segmentsSharedArcsIdenticallyInEitherDirection() {
        var start = coordinate(0, 0);
        var support = coordinate(1, 1);
        var end = coordinate(2, 0);
        var forward = new Polyline(List.of(new CurvePart(start, List.of(new Arc(support, end, Optional.empty())))));
        var reverse = new Polyline(List.of(new CurvePart(end, List.of(new Arc(support, start, Optional.empty())))));
        double tolerance = 0.001;
        var points = linePoints(GeometryProjection.encode(forward, tolerance));
        assertEquals(points.reversed(), linePoints(GeometryProjection.encode(reverse, tolerance)));
        assertEquals(List.of(0.0, 0.0), points.getFirst());
        assertTrue(points.contains(List.of(1.0, 1.0)));
        assertEquals(List.of(2.0, 0.0), points.getLast());
        for (int index = 1; index < points.size(); index++) {
            var a = points.get(index - 1);
            var b = points.get(index);
            double radiusAtMidpoint = Math.hypot((a.get(0) + b.get(0)) / 2 - 1, (a.get(1) + b.get(1)) / 2);
            assertTrue(1 - radiusAtMidpoint <= tolerance);
        }
    }

    private static Coordinate coordinate(int x, int y) {
        return new Coordinate(List.of(new NumberValue(Integer.toString(x), BigDecimal.valueOf(x)),
                new NumberValue(Integer.toString(y), BigDecimal.valueOf(y))));
    }

    private static List<List<Double>> linePoints(byte[] wkb) {
        var data = ByteBuffer.wrap(wkb).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(1, data.get());
        assertEquals(2, data.getInt());
        int size = data.getInt();
        var points = new ArrayList<List<Double>>(size);
        for (int index = 0; index < size; index++) {
            points.add(List.of(data.getDouble(), data.getDouble()));
        }
        assertFalse(data.hasRemaining());
        return points;
    }

    @Test
    void rebuildsVersionTwoProjectionsWithoutDuplicatingRowsOrLosingExceptionalValues() throws Exception {
        var file = temp.resolve("version-two.duckdb");
        var plan = compile();
        var xml = Files.readString(fixture("structures-and-link.xtf")).replace("</Data>", """
                <Item i:tid="missing"/>
                <Item i:tid="invalid"><count>abc</count></Item>
                <Item i:tid="undefined"><count>4</count></Item>
                </Data>
                """);
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
             var transfer = new TransferReader(plan) {
                 @Override protected Optional<TransferEvent> readEvent(CancellationToken token) {
                     return reader.readNext(token).map(event -> {
                         if (!(event instanceof TransferEvent.ObjectEvent object)
                                 || !object.object().type().equals(symbol(plan, ITEM))) return event;
                         var item = object.object();
                         var count = symbol(plan, ITEM.child("count"));
                         if (!(item.data().values().get(count) instanceof NumberValue n)
                                 || !n.lexeme().equals("4")) return event;
                         var fields = new LinkedHashMap<>(item.data().values());
                         fields.put(count, Undefined.INSTANCE);
                         return new TransferEvent.ObjectEvent(
                                 new TransferObject(item.identity(), new Structured(item.type(), fields)),
                                 object.operation(), object.consistency());
                     });
                 }
                 @Override protected void release() { }
             }) {
            store.importTransfer(transfer, RUN, DuckDbStore.ImportMode.INSPECT);
        }
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + file);
             var statement = connection.createStatement()) {
            statement.execute("DROP TABLE value_state");
            statement.execute("DROP TABLE collection_element");
            statement.execute("UPDATE projection_version SET version = 2");
        }
        assertThrows(SQLException.class, () -> DuckDbStore.openReadOnly(file, plan));
        try (var store = DuckDbStore.open(file, plan)) {
            assertTrue(store.hasTransfer());
        }
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            var options = QueryOptions.defaults();
            try (var cursor = store.query("SELECT count, COUNT(*) AS n FROM Item GROUP BY count", options, RUN)) {
                var states = new ArrayList<QueryCursor.State>();
                while (cursor.next()) {
                    states.add(cursor.state(0));
                    assertTrue(cursor.sourceValue(0).isEmpty());
                    assertEquals(BigDecimal.ONE, cursor.getDecimal(1));
                }
                assertEquals(List.of(QueryCursor.State.VALUE, QueryCursor.State.INVALID,
                        QueryCursor.State.MISSING, QueryCursor.State.UNDEFINED), states);
            }
            try (var cursor = store.query("SELECT count, STATE(count) FROM Item WHERE count IS UNDEFINED", options, RUN)) {
                assertTrue(cursor.next());
                assertEquals(Undefined.INSTANCE, cursor.sourceValue(0).orElseThrow());
                assertEquals("UNDEFINED", cursor.getString(1));
                assertFalse(cursor.next());
            }
            try (var cursor = store.query("SELECT parent->title FROM Item WHERE count == 5", options, RUN)) {
                assertTrue(cursor.next());
                assertEquals("Parent", cursor.getString(0));
                assertFalse(cursor.next());
            }
            try (var cursor = store.query("SELECT d->label FROM Item i EXPAND i->details AS d", options, RUN)) {
                assertTrue(cursor.next());
                assertEquals("second", cursor.getString(0));
                assertTrue(cursor.next());
                assertEquals("first", cursor.getString(0));
                assertFalse(cursor.next());
            }
        }
    }

    @Test
    void preservesOldProjectionsWhenRebuildingFailsAndRejectsFutureVersions() throws Exception {
        var file = temp.resolve("incompatible.duckdb");
        var plan = compile();
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(fixture("structures-and-link.xtf"));
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, RUN);
        }
        String url = "jdbc:duckdb:" + file;
        try (var connection = DriverManager.getConnection(url);
             var statement = connection.createStatement()) {
            statement.execute("UPDATE projection_version SET version = 99");
        }
        assertThrows(SQLException.class, () -> DuckDbStore.openReadOnly(file, plan));
        assertThrows(SQLException.class, () -> DuckDbStore.open(file, plan));
        try (var connection = DriverManager.getConnection(url);
             var statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate("UPDATE projection_version SET version = 2 WHERE version = 99"));
            statement.execute("UPDATE object SET type_name = 'Unknown.Model.Item' WHERE tid = 'i1'");
        }
        assertThrows(IllegalArgumentException.class, () -> DuckDbStore.open(file, plan));
        try (var connection = DriverManager.getConnection(url);
             var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT version, number_text FROM projection_version CROSS JOIN scalar
                     WHERE value_path = '/Reference24.Data.Item.count'
                     """)) {
            assertTrue(rows.next());
            assertEquals(2, rows.getInt(1));
            assertEquals("5", rows.getString(2));
            assertFalse(rows.next());
        }
    }

    @Test
    void backfillsReferencePathsAndTypedValuesBeforeReadOnlyQueries() throws Exception {
        var file = temp.resolve("old-store.duckdb");
        var plan = compile();
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(fixture("structures-and-link.xtf"));
             var reader = new Xtf24Reader(plan, input)) {
            store.importTransfer(reader, RUN);
        }
        try (var connection = DriverManager.getConnection("jdbc:duckdb:" + file);
             var statement = connection.createStatement()) {
            statement.execute("DROP INDEX reference_target");
            statement.execute("ALTER TABLE reference DROP COLUMN value_path");
            for (var table : List.of("projection_version", "association_role", "association", "geometry", "scalar")) {
                statement.execute("DROP TABLE " + table);
            }
        }
        try (var store = DuckDbStore.open(file, plan)) {
            assertTrue(store.hasTransfer());
        }
        try (var store = DuckDbStore.openReadOnly(file, plan);
             var connection = store.duplicateForQuery();
             var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("""
                    SELECT value_path, decimal_value, integer_value, number_text FROM scalar
                    WHERE value_path = '/Reference24.Data.Item.count'
                    """)) {
                assertTrue(rows.next());
                assertEquals(new BigDecimal("5.000000000000000000"), rows.getBigDecimal("decimal_value"));
                assertEquals(5, rows.getLong("integer_value"));
                assertEquals("5", rows.getString("number_text"));
                assertFalse(rows.next());
            }
            try (var rows = statement.executeQuery("""
                    SELECT a.value_path, r.slot, o.tid
                    FROM association a JOIN association_role r ON a.id = r.association_id
                    JOIN object o ON r.target_position = o.position ORDER BY r.slot
                    """)) {
                assertTrue(rows.next());
                assertEquals("/Reference24.Data.Link.parent", rows.getString(1));
                assertEquals("Reference24.Data.Link.items", rows.getString(2));
                assertEquals("i1", rows.getString(3));
                assertTrue(rows.next());
                assertEquals("Reference24.Data.Link.parent", rows.getString(2));
                assertEquals("p1", rows.getString(3));
                assertFalse(rows.next());
            }
            assertThrows(SQLException.class, () -> statement.execute("DELETE FROM object"));
            try (var configuration = connection.createStatement()) {
                assertThrows(SQLException.class, () -> configuration.execute("SET enable_external_access = true"));
            }
        }
    }

    @Test
    void rollsBackLateSourceFailureAndAllowsOneCompleteImport() throws Exception {
        var file = temp.resolve("rollback.duckdb");
        var plan = compile();
        var xml = Files.readString(fixture("structures-and-link.xtf"));
        byte[] truncated = xml.substring(0, xml.indexOf("</i:transfer>")).getBytes(StandardCharsets.UTF_8);
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(truncated))) {
            assertThrows(Xtf24Exception.class, () -> store.importTransfer(reader, RUN));
        }

        try (var store = DuckDbStore.open(file, plan);
             var connection = store.duplicateForImport();
             var statement = connection.createStatement()) {
            assertEmptyStore(store, statement);
            var missing = xml.replace("i:ref=\"p1\"", "i:ref=\"missing\"").getBytes(StandardCharsets.UTF_8);
            try (var reader = new Xtf24Reader(plan, new ByteArrayInputStream(missing))) {
                store.importTransfer(reader, RUN);
            }
            assertTrue(store.hasTransfer());
            var item = store.find(BASKET, new TransferId("i1", IdOrigin.SOURCE)).orElseThrow();
            var unresolved = store.outgoing(item.position());
            assertEquals(1, unresolved.size());
            assertEquals(new TransferId("missing", IdOrigin.SOURCE), unresolved.getFirst().reference().target());
            assertTrue(unresolved.getFirst().target().isEmpty());
            assertTrue(store.resolvedReferences(Set.of(item.position()), Set.of(PARENT_ROLE)).isEmpty());

            try (var input = Files.newInputStream(fixture("geometry.xtf"));
                 var reader = new Xtf24Reader(plan, input)) {
                assertThrows(IllegalStateException.class, () -> store.importTransfer(reader, RUN));
            }
            assertEquals(unresolved, store.outgoing(item.position()));
        }
    }

    @Test
    void rejectsMalformedValuesAndRollsBackTheImport() throws Exception {
        var file = temp.resolve("malformed-value.duckdb");
        var plan = compile();
        try (var store = DuckDbStore.open(file, plan);
             var input = Files.newInputStream(fixture("structures-and-link.xtf"));
             var reader = new Xtf24Reader(plan, input);
             var malformed = new TransferReader(plan) {
                 @Override
                 protected Optional<TransferEvent> readEvent(CancellationToken token) {
                     return reader.readNext(token).map(event -> {
                         if (!(event instanceof TransferEvent.ObjectEvent object)
                                 || !object.object().type().equals(symbol(plan, ITEM))) {
                             return event;
                         }
                         var item = object.object();
                         var fields = new LinkedHashMap<>(item.data().values());
                         fields.put(symbol(plan, ITEM.child("count")), new Invalid("abc", "Expected decimal", 10, 4));
                         return new TransferEvent.ObjectEvent(
                                 new TransferObject(item.identity(), new Structured(item.type(), fields)),
                                 object.operation(), object.consistency());
                     });
                 }

                 @Override protected void release() { }
             }) {
            var failure = assertThrows(IllegalArgumentException.class, () -> store.importTransfer(malformed, RUN));
            assertTrue(failure.getMessage().contains("malformed transfer values"), failure::getMessage);
            assertFalse(store.hasTransfer());
            assertTrue(store.basketTopics().isEmpty());
        }
    }

    @Test
    void reportsTheFirstBatchFailureBeforeReadingObject257() throws Exception {
        var plan = compile();
        var parents = new StringBuilder();
        for (int position = 3; position <= 257; position++) {
            parents.append("<Parent i:tid=\"p").append(position).append("\"/>");
        }
        var xml = Files.readString(fixture("simple.xtf")).replace("</Data>", parents + "</Data>");
        try (var store = DuckDbStore.open(temp.resolve("batch-failure.duckdb"), plan);
             var connection = store.duplicateForImport();
             var statement = connection.createStatement();
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            // Make the first batch fail as soon as the object appender submits its rows.
            statement.execute("CREATE UNIQUE INDEX one_object_per_basket ON object (basket_position)");
            assertThrows(SQLException.class, () -> store.importTransfer(reader, RUN));
            var next = assertInstanceOf(TransferEvent.ObjectEvent.class, reader.readNext(RUN).orElseThrow());
            assertEquals("p257", next.object().identity().tid().orElseThrow().value());
            assertEmptyStore(store, statement);
        }
    }

    @Test
    void rollsBackWhenFlushingReferencesFails() throws Exception {
        var file = temp.resolve("flush-failure.duckdb");
        var plan = compile();
        var xml = Files.readString(fixture("structures-and-link.xtf")).replace("</Data>", """
                <Item i:tid="i2">
                  <required>yes</required>
                  <parent i:ref="p1"><Link><note>linked</note></Link></parent>
                </Item>
                </Data>
                """);
        try (var store = DuckDbStore.open(file, plan);
             var connection = store.duplicateForImport();
             var statement = connection.createStatement();
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            statement.execute("CREATE UNIQUE INDEX one_reference_per_slot ON reference (slot)");
            var failure = assertThrows(SQLException.class, () -> store.importTransfer(reader, RUN));
            assertTrue(failure.getMessage().contains(PARENT_ROLE.toString()), failure::getMessage);
            assertEmptyStore(store, statement);
        }
    }

    private static void assertEmptyStore(DuckDbStore store, Statement statement) throws SQLException {
        assertFalse(store.hasTransfer());
        for (var table : List.of("transfer", "basket", "object", "reference", "geometry", "scalar",
                "association", "association_role", "value_state", "collection_element", "projection_version")) {
            try (var rows = statement.executeQuery("SELECT count(*) FROM " + table)) {
                assertTrue(rows.next());
                assertEquals(0L, rows.getLong(1), table);
            }
        }
    }

    private static TransferPlan compile() throws Exception {
        return compile(model());
    }

    private static String model() throws Exception {
        return Files.readString(fixture("Reference24.ili"));
    }

    private static TransferPlan compile(String model) {
        return compile(model, "Reference24");
    }

    private static TransferPlan compile(String model, String modelName) {
        var source = new SourceText(new SourceId("fixture:/" + modelName + ".ili"), new SourceRevision(1), model);
        var root = new ModelSelector.ByName(modelName, Optional.empty(), Optional.empty());
        var request = new CompilationRequest(List.of(root), SourceSet.of(Map.of(source.id(), source)), CompilerOptions.defaults());
        var outcome = CompilerEngines.create().compile(request, RUN);
        var schema = assertInstanceOf(CompilationOutcome.Succeeded.class, outcome, outcome::toString).schema();
        return assertInstanceOf(TransferPlanningResult.Ready.class,
                TransferPlanner.plan(schema, TransferPlanner.Names.DECLARED)).plan();
    }

    private static SymbolRef symbol(TransferPlan plan, QualifiedName name) {
        var matches = plan.schema().queries().findQualifiedName(name);
        assertEquals(1, matches.size(), name.toString());
        return matches.getFirst();
    }

    private static List<TransferEvent> read(TransferPlan plan, InputStream input) {
        var result = new ArrayList<TransferEvent>();
        try (var reader = new Xtf24Reader(plan, input, Optional.of(SOURCE))) {
            for (var next = reader.readNext(RUN); next.isPresent(); next = reader.readNext(RUN)) {
                result.add(next.orElseThrow());
            }
        }
        return result;
    }

    private static Path fixture(String name) {
        return Path.of(System.getProperty("testdata.dir"), "reference", "iox", "ili24", name);
    }
}
