package guru.interlis.explorer;

import guru.interlis.execution.CancellationToken;
import guru.interlis.explorer.DuckDbStore.StoredObject;
import guru.interlis.explorer.ObjectInspection.Entry;
import guru.interlis.model.CollectionKind;
import guru.interlis.model.QualifiedName;
import guru.interlis.transfer.TransferEvent;
import guru.interlis.transfer.TransferIdentity;
import guru.interlis.transfer.TransferIdentity.ObjectOid;
import guru.interlis.transfer.TransferObject;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferReader;
import guru.interlis.transfer.TransferValue;
import guru.interlis.xtf24.Xtf24Reader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.UnaryOperator;

import static guru.interlis.explorer.IqlTest.fixture;
import static guru.interlis.explorer.IqlTest.plan;
import static org.junit.jupiter.api.Assertions.*;

class ObjectInspectionTest {
    private static final CancellationToken RUN = CancellationToken.none();
    @TempDir Path directory;

    @Test
    void preservesCollectionOccurrencesAndExplicitValueStates() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("label : TEXT*20;", "label : TEXT*20; tags : BAG {0..*} OF TEXT*20;"));
        var xml = Files.readString(fixture("structures-and-link.xtf"))
                .replace("<label>second</label>", "<label>second</label><tags>same</tags><tags>same</tags>")
                .replace("<count>5</count>", "<count>bad</count>");
        try (var store = open(plan, xml, UnaryOperator.identity())) {
            var item = store.objects(QualifiedName.of("Reference24", "Data", "Item"), 1).getFirst();
            var relationships = store.relationships(item, 10);
            var inspection = new ObjectInspection(item, plan, relationships);
            assertEquals(List.of("required", "details", "count", "points", "trace", "traces", "shape", "shapes"),
                    inspection.attributes().stream().map(Entry::label).toList());
            assertThrows(UnsupportedOperationException.class, () -> inspection.attributes().clear());
            var details = inspection.attributes().get(1);
            assertEquals(CollectionKind.LIST, assertInstanceOf(TransferValue.Repeated.class,
                    details.value().orElseThrow()).kind());
            assertEquals(List.of("1", "2"), details.children().stream().map(Entry::label).toList());
            assertEquals(List.of(new TransferValue.Text("second"), new TransferValue.Text("first")),
                    details.children().stream().map(entry -> entry.children().getFirst().value().orElseThrow()).toList());
            var tags = details.children().getFirst().children().getLast();
            assertEquals("tags", tags.label());
            assertEquals(CollectionKind.BAG, assertInstanceOf(TransferValue.Repeated.class,
                    tags.value().orElseThrow()).kind());
            var duplicates = tags.children();
            assertThrows(UnsupportedOperationException.class, duplicates::clear);
            assertEquals(List.of("", ""), duplicates.stream().map(Entry::label).toList());
            assertEquals(List.of(new TransferValue.Text("same"), new TransferValue.Text("same")),
                    duplicates.stream().map(entry -> entry.value().orElseThrow()).toList());
            assertEquals(List.of(tags.path() + "/0", tags.path() + "/1"), duplicates.stream().map(Entry::path).toList());
            for (var entry : duplicates) {
                assertEquals(Optional.of(entry.path()), inspection.pathTo(entry.occurrence().orElseThrow()));
            }
            var reloaded = new ObjectInspection(store.objectAt(item.position()).orElseThrow(), plan, relationships);
            assertEquals(Optional.of(duplicates.getLast().path()),
                    reloaded.pathTo(duplicates.getLast().occurrence().orElseThrow()));

            var count = inspection.attributes().get(2);
            assertEquals("bad", assertInstanceOf(TransferValue.Invalid.class, count.value().orElseThrow()).lexeme());
            var points = inspection.attributes().get(3);
            assertTrue(points.value().isEmpty());
            assertTrue(points.occurrence().isEmpty());
            var data = item.object().data();
            var fields = new LinkedHashMap<>(data.values());
            fields.put(count.slot().orElseThrow().symbol(), TransferValue.Undefined.INSTANCE);
            var explicitlyUndefined = new StoredObject(item.position(),
                    new TransferObject(item.object().identity(), new TransferValue.Structured(data.type(), fields)));
            var undefined = new ObjectInspection(explicitlyUndefined, plan, relationships).attributes().get(2);
            assertEquals(Optional.of(TransferValue.Undefined.INSTANCE), undefined.value());
            assertEquals(count.path(), undefined.path());
        }
    }

    @Test
    void distinguishesRepeatedBareLinksFromTheSameCarrier() throws Exception {
        var plan = plan("RelationsDemo");
        var xml = Files.readString(fixture("relations-demo.xtf"))
                .replace("<parent i:ref=\"p1\"><Link><note>linked</note></Link></parent>", "<parent i:ref=\"p1\"/>");
        var role = plan.embeddedAssociation(plan.objects().stream()
                .filter(type -> type.name().declared().equals(QualifiedName.of("RelationsDemo", "Data", "Link")))
                .findFirst().orElseThrow().symbol()).orElseThrow().rootOpposite();
        try (var store = open(plan, xml, object -> {
            var reference = object.data().values().get(role.symbol());
            if (reference == null) {
                return object;
            }
            var fields = new LinkedHashMap<>(object.data().values());
            fields.put(role.symbol(), new TransferValue.Repeated(CollectionKind.BAG, List.of(reference, reference)));
            return new TransferObject(object.identity(), new TransferValue.Structured(object.type(), fields));
        })) {
            var parent = store.objects(QualifiedName.of("RelationsDemo", "Data", "Parent"), 1).getFirst();
            var inspection = new ObjectInspection(parent, plan, store.relationships(parent, 3));
            var embedded = inspection.links().subList(0, 2);
            assertEquals(List.of("Link", "Link"), embedded.stream().map(Entry::label).toList());
            assertNotEquals(embedded.getFirst().path(), embedded.getLast().path());
            for (int index = 0; index < embedded.size(); index++) {
                var link = embedded.get(index);
                var origin = new ExplorerQueries.Occurrence(2, "/" + role.name().declared() + '/' + index);
                assertEquals(Optional.of(origin), link.occurrence());
                assertEquals(Optional.of(link.path()), inspection.pathTo(origin));
                var end = link.children().getFirst();
                assertEquals(Optional.of(origin), end.occurrence());
                assertEquals(OptionalLong.of(parent.position()), end.targetPosition());
                assertTrue(link.children().getLast().occurrence().isEmpty());
            }
        }
    }

    @Test
    void separatesLinksBetweenTheSameParticipantsAndKeepsTruncationAndAmbiguity() throws Exception {
        String parentOid = "00000000-0000-4000-8000-000000000001";
        String ambiguousOid = "00000000-0000-4000-8000-000000000404";
        String otherTid = "00000000-0000-4000-8000-000000000405";
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("CLASS Parent =", "CLASS Parent = OID AS INTERLIS.UUIDOID;"));
        var xml = Files.readString(fixture("relations-demo.xtf")).replace("</Data>", """
                <Review i:tid="r2"><subject i:ref="i1"/><reviewer i:ref="p1"/><remark>follow-up</remark></Review>
                <Parent i:tid="p404"/><Parent i:tid="%s"/>
                </Data>""".formatted(otherTid))
                .replace("\"p1\"", "\"" + parentOid + "\"")
                .replace("\"p404\"", "\"" + ambiguousOid + "\"");
        // The neutral transfer can distinguish transfer IDs from stable OIDs.
        try (var store = open(plan, xml, object -> {
            var id = object.identity();
            if (id.tid().filter(tid -> tid.value().equals(otherTid)).isEmpty()) {
                return object;
            }
            return new TransferObject(new TransferIdentity(id.currentBasket(), id.originalBasket(), id.tid(),
                    Optional.of(new ObjectOid(ambiguousOid)), id.source()), object.data());
        })) {
            var parent = store.objects(QualifiedName.of("RelationsDemo", "Data", "Parent"), 1).getFirst();
            var all = new ObjectInspection(parent, plan, store.relationships(parent, 3));
            assertFalse(all.linksLimited());
            assertEquals(List.of("Link", "Review", "Review"), all.links().stream().map(Entry::label).toList());
            var reviews = all.links().subList(1, 3);
            assertNotEquals(reviews.getFirst().path(), reviews.getLast().path());
            assertEquals(List.of(new TransferValue.Text("reviewed"), new TransferValue.Text("follow-up")),
                    reviews.stream().map(link -> link.children().getLast().value().orElseThrow()).toList());
            for (var review : reviews) {
                assertEquals(OptionalLong.of(2), review.children().getFirst().targetPosition());
                assertEquals(OptionalLong.of(parent.position()), review.children().get(1).targetPosition());
            }
            var limited = new ObjectInspection(parent, plan, store.relationships(parent, 2));
            assertTrue(limited.linksLimited());
            assertEquals(all.links().subList(0, 2).stream().map(Entry::path).toList(),
                    limited.links().stream().map(Entry::path).toList());
            assertTrue(limited.pathTo(reviews.getLast().occurrence().orElseThrow()).isEmpty());
            var noLinks = new ObjectInspection(parent, plan, store.relationships(parent, 0));
            assertTrue(noLinks.linksLimited());
            assertTrue(noLinks.links().isEmpty());

            var item = store.objects(QualifiedName.of("RelationsDemo", "Data", "Item"), 2).getLast();
            var inspection = new ObjectInspection(item, plan, store.relationships(item, 10));
            var owner = inspection.attributes().getLast().children().getFirst();
            assertEquals(new ObjectOid(ambiguousOid),
                    assertInstanceOf(TransferValue.Reference.class, owner.value().orElseThrow()).target());
            assertEquals(2, store.objects(QualifiedName.of("RelationsDemo", "Data", "Parent"), 10).stream()
                    .filter(candidate -> candidate.object().identity().oid().equals(Optional.of(new ObjectOid(ambiguousOid))))
                    .count());
            assertTrue(owner.targetPosition().isEmpty());

            try (var rows = store.query("SELECT a->note FROM Parent EXPAND \\items AS a", QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                var link = all.links().getFirst();
                var note = link.children().getLast();
                assertEquals(rows.occurrence(), link.occurrence());
                assertEquals(rows.occurrence(0), note.occurrence());
                assertEquals(Optional.of(note.path()), all.pathTo(rows.occurrence(0).orElseThrow()));
                assertFalse(rows.next());
            }
        }
    }

    private DuckDbStore open(TransferPlan plan, String xml, UnaryOperator<TransferObject> objects) throws Exception {
        var file = directory.resolve("inspection.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
             var transfer = new TransferReader(plan) {
                 @Override protected Optional<TransferEvent> readEvent(CancellationToken token) {
                     return reader.readNext(token).map(event -> event instanceof TransferEvent.ObjectEvent object
                             ? new TransferEvent.ObjectEvent(objects.apply(object.object()), object.operation(), object.consistency())
                             : event);
                 }
                 @Override protected void release() {}
             }) {
            store.importTransfer(transfer, RUN, DuckDbStore.ImportMode.INSPECT);
        }
        return DuckDbStore.openReadOnly(file, plan);
    }
}
