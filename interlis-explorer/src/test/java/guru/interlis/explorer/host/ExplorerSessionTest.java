package guru.interlis.explorer.host;

import guru.interlis.execution.CancellationReason;
import guru.interlis.execution.CancellationToken;
import guru.interlis.execution.OperationCancelledException;
import guru.interlis.explorer.ExplorerQueries.Occurrence;
import guru.interlis.explorer.ObjectInspection;
import guru.interlis.explorer.ObjectInspection.Entry;
import guru.interlis.model.QualifiedName;
import guru.interlis.repository.FetchPolicy;
import guru.interlis.repository.HostRepositories;
import guru.interlis.repository.ModelSourceLocations;
import guru.interlis.repository.RepositoryCacheConfiguration;
import guru.interlis.repository.RepositoryConfig;
import guru.interlis.transfer.RoleSlot;
import guru.interlis.transfer.TransferObject;
import guru.interlis.transfer.TransferReader.XtfEncoding;
import guru.interlis.transfer.TransferValue;
import guru.interlis.xtf24.Xtf24Exception;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ExplorerSessionTest {
    private static final Path FIXTURES = Path.of(System.getProperty("testdata.dir"), "reference", "iox");
    private static final CancellationToken RUN = CancellationToken.none();

    @TempDir Path temp;

    @Test
    void matchesBrowserReferenceStates() throws Exception {
        try (var relations = openFixture("ili24", "RelationsDemo", "relations-demo.xtf");
             var cursor = relations.store().query("SELECT i->details->owner->title, STATE(i->details->owner) FROM Item i",
                     guru.interlis.explorer.QueryOptions.defaults(), RUN)) {
            assertTrue(cursor.next());
            assertEquals("Parent", cursor.getString(0));
            assertTrue(cursor.next());
            assertEquals("UNKNOWN", cursor.state(0).name());
            assertEquals("UNRESOLVED", cursor.getString(1));
        }
    }

    @Test
    void matchesBrowserParentCursorAfterImport() throws Exception {
        try (var relations = openFixture("ili24", "RelationsDemo", "relations-demo.xtf");
             var cursor = relations.store().query("SELECT title FROM Parent",
                     guru.interlis.explorer.QueryOptions.defaults(), RUN)) {
            assertTrue(cursor.next());
            assertEquals("TEXT", cursor.columns().getFirst().kind().name());
            assertEquals("VALUE", cursor.state(0).name());
            assertEquals("Parent", cursor.getString(0));
            assertEquals(new Occurrence(1, ""), cursor.occurrence().orElseThrow());
            assertEquals(new Occurrence(1, "/RelationsDemo.Data.Parent.title"), cursor.occurrence(0).orElseThrow());
            assertFalse(cursor.next());
        }
    }

    @Test
    void opensTwoIndependentXtf24DeliveriesAndKeepsNestedValues() throws Exception {
        try (var structures = openFixture("ili24", "Reference24", "structures-and-link.xtf")) {
            Path relationsDirectory;
            try (var relations = openFixture("ili24", "RelationsDemo", "relations-demo.xtf")) {
                relationsDirectory = relations.directory();
                assertNotEquals(structures.directory(), relationsDirectory);
                assertEquals(Optional.of(XtfEncoding.XTF24), relations.store().encoding());
                assertModel(relations, "RelationsDemo");
                var itemType = QualifiedName.of("RelationsDemo", "Data", "Item");
                assertTrue(relations.storedObjectTypes().contains(itemType));
                var items = relations.store().objects(itemType, 10);
                assertEquals(List.of("i1", "i2"), items.stream()
                        .map(item -> item.object().identity().tid().orElseThrow().value()).toList());
                var detail = assertInstanceOf(TransferValue.Structured.class,
                        field(relations, items.getFirst().object(), "details"));
                var owner = assertInstanceOf(TransferValue.Reference.class, detail.values().values().iterator().next());
                assertEquals("p1", owner.target().value());
            }
            assertFalse(Files.exists(relationsDirectory));
            assertModel(structures, "Reference24");
            var item = structures.store().objects(QualifiedName.of("Reference24", "Data", "Item"), 10).getFirst();
            assertEquals(List.of(new TransferValue.Text("second"), new TransferValue.Text("first")),
                    nestedValues(details(structures, item.object())));
        }
    }

    @Test
    void inspectsRelationsDemoWithoutSwingAfterClosingTheSession() throws Exception {
        ObjectInspection first;
        ObjectInspection second;
        ObjectInspection parent;
        try (var session = openFixture("ili24", "RelationsDemo", "relations-demo.xtf")) {
            var store = session.store();
            var items = store.objects(QualifiedName.of("RelationsDemo", "Data", "Item"), 2);
            assertEquals(List.of(2L, 3L), items.stream().map(item -> item.position()).toList());
            first = new ObjectInspection(items.getFirst(), session.plan(), store.relationships(items.getFirst(), 10));
            second = new ObjectInspection(items.getLast(), session.plan(), store.relationships(items.getLast(), 10));
            var p1 = store.objects(QualifiedName.of("RelationsDemo", "Data", "Parent"), 1).getFirst();
            assertEquals(1, p1.position());
            assertEquals("p1", p1.object().identity().tid().orElseThrow().value());
            parent = new ObjectInspection(p1, session.plan(), store.relationships(p1, 10));
        }
        assertEquals(List.of("title", "details"), first.attributes().stream().map(Entry::label).toList());
        assertEquals(new TransferValue.Text("Item with relationships"), first.attributes().getFirst().value().orElseThrow());
        var owner = first.attributes().getLast().children().getFirst();
        assertEquals("owner", owner.label());
        assertReference(owner, "p1", OptionalLong.of(1));
        var ownerOccurrence = new Occurrence(2, "/RelationsDemo.Data.Item.details/RelationsDemo.Data.Detail.owner");
        assertEquals(Optional.of(ownerOccurrence), owner.occurrence());
        assertEquals(Optional.of(owner.path()), first.pathTo(ownerOccurrence));
        assertReference(second.attributes().getLast().children().getFirst(), "p404", OptionalLong.empty());

        assertEquals(new TransferValue.Text("Parent"), parent.attributes().getFirst().value().orElseThrow());
        assertEquals(List.of("Link", "Review"), parent.links().stream().map(Entry::label).toList());
        assertFalse(parent.linksLimited());
        var embedded = parent.links().getFirst();
        assertEquals(List.of("parent", "items", "note"), embedded.children().stream().map(Entry::label).toList());
        var parentEnd = embedded.children().getFirst();
        assertInstanceOf(RoleSlot.class, parentEnd.slot().orElseThrow());
        assertReference(parentEnd, "p1", OptionalLong.of(1));
        var itemsEnd = embedded.children().get(1);
        assertEquals(OptionalLong.of(2), itemsEnd.targetPosition());
        assertEquals("i1", itemsEnd.implicitParticipant().orElseThrow().object().identity().tid().orElseThrow().value());
        assertTrue(itemsEnd.occurrence().isEmpty());
        assertEquals(new TransferValue.Text("linked"), embedded.children().getLast().value().orElseThrow());

        var review = parent.links().getLast();
        assertEquals(List.of("subject", "reviewer", "remark"), review.children().stream().map(Entry::label).toList());
        assertReference(review.children().getFirst(), "i1", OptionalLong.of(2));
        assertReference(review.children().get(1), "p1", OptionalLong.of(1));
        assertEquals(new TransferValue.Text("reviewed"), review.children().getLast().value().orElseThrow());
        assertEquals(Optional.of(new Occurrence(4, "")), review.occurrence());
    }

    @Test
    void opensXtf23FullWithOriginalBasketAndNestedValues() throws Exception {
        try (var session = openFixture("ili23", "Reference23", "identity.xtf")) {
            assertEquals(Optional.of(XtfEncoding.XTF23), session.store().encoding());
            assertModel(session, "Reference23");
            var items = session.store().objects(QualifiedName.of("Reference23", "Records", "Item"), 10);
            assertEquals(List.of("item-1", "item-2"), items.stream()
                    .map(item -> item.object().identity().tid().orElseThrow().value()).toList());
            var first = items.getFirst();
            assertEquals("records-1", session.store().objectContext(first.position()).orElseThrow().basket().id().value());
            assertEquals(List.of(new TransferValue.Text("zéro & \\"), new TransferValue.Text("alpha")),
                    nestedValues(details(session, first.object())));
        }
    }

    @Test
    void detectsXtf23AndXtf24ModelsBesideTheTransfer() throws Exception {
        try (var session = openWithSources(FIXTURES.resolve("ili23/identity.xtf"), List.of(), ".")) {
            assertEquals(2, session.store().objects(QualifiedName.of("Reference23", "Records", "Item"), 10).size());
        }
        try (var session = openWithSources(FIXTURES.resolve("ili24/relations-demo.xtf"), List.of(), ".")) {
            assertEquals(2, session.store().objects(QualifiedName.of("RelationsDemo", "Data", "Item"), 10).size());
        }
    }

    @Test
    void reportsTheRequestedXtf23ModelVersionWhenItCannotBeFound() throws Exception {
        var transfer = Files.copy(FIXTURES.resolve("ili23/identity.xtf"), temp.resolve("delivery.xtf"));
        var failure = assertThrows(ExplorerSession.ModelFailure.class, () -> openWithSources(transfer, List.of(), "."));
        assertTrue(failure.getMessage().contains("Reference23 (version 2026-11-06)"), failure::getMessage);
    }

    @Test
    void searchesLooseDirectoriesAndExplicitIndexesInTheirConfiguredOrder() throws Exception {
        var transfer = Files.copy(FIXTURES.resolve("ili24/relations-demo.xtf"), temp.resolve("delivery.xtf"));
        var loose = Files.createDirectory(temp.resolve("loose"));
        var indexed = Files.createDirectory(temp.resolve("indexed"));
        var original = Files.readString(FIXTURES.resolve("ili24/RelationsDemo.ili"));
        Files.writeString(loose.resolve("model.ili"), original.replace("details : Detail;", "details : Detail; loose : TEXT;"));
        var explicitModel = Files.writeString(indexed.resolve("model.ili"),
                original.replace("details : Detail;", "details : Detail; indexed : TEXT;"));
        var index = Files.writeString(indexed.resolve("custom.xml"), """
                <RepositoryIndex>
                  <ModelMetadata><Name>RelationsDemo</Name><SchemaLanguage>ili2_4</SchemaLanguage>
                    <File>model.ili</File><Version>1</Version>
                  </ModelMetadata>
                </RepositoryIndex>
                """);

        assertItemAttributes(transfer, List.of(), List.of("title", "details", "loose"), "loose", index.toUri().toString());
        assertItemAttributes(transfer, List.of(), List.of("title", "details", "indexed"), index.toUri().toString(), "loose");
        assertItemAttributes(transfer, List.of(explicitModel), List.of("title", "details", "indexed"), "loose");
    }

    private void assertItemAttributes(Path transfer, List<Path> files, List<String> attributes, String... locations)
            throws Exception {
        try (var session = openWithSources(transfer, files, locations)) {
            var store = session.store();
            var item = store.objects(QualifiedName.of("RelationsDemo", "Data", "Item"), 1).getFirst();
            var inspection = new ObjectInspection(item, session.plan(), store.relationships(item, 10));
            assertEquals(attributes, inspection.attributes().stream().map(Entry::label).toList());
        }
    }

    private ExplorerSession openWithSources(Path transfer, List<Path> files, String... locations) throws Exception {
        var base = transfer.toAbsolutePath().getParent();
        var config = new RepositoryConfig(List.of(locations).stream()
                .map(location -> ModelSourceLocations.parse(location, base)).toList(), FetchPolicy.defaults());
        try (var access = HostRepositories.createObserved(base, RepositoryCacheConfiguration.disabled(), ignored -> {})) {
            return ExplorerSession.openWithModelSources(transfer, files, access, config, false, RUN);
        }
    }

    @Test
    void preservesMalformedValueForInspection() throws Exception {
        var xtf = reference24Variant("malformed-value.xtf", "<count>5</count>", "<count>not-a-number</count>");
        try (var session = open(xtf, List.of(FIXTURES.resolve("ili24/Reference24.ili")), RUN)) {
            var item = session.store().objects(QualifiedName.of("Reference24", "Data", "Item"), 10).getFirst();
            var invalid = assertInstanceOf(TransferValue.Invalid.class, field(session, item.object(), "count"));
            assertEquals("not-a-number", invalid.lexeme());
            assertTrue(invalid.line() > 0);
        }
    }

    @Test
    void keepsTheDmavProfileForGroupedXtf24Structures() throws Exception {
        var xtf = reference24Variant("grouped-structures.xtf", "</Detail></details>\n        <details><Detail>",
                "</Detail><Detail>");
        try (var session = open(xtf, List.of(FIXTURES.resolve("ili24/Reference24.ili")), RUN)) {
            var item = session.store().objects(QualifiedName.of("Reference24", "Data", "Item"), 10).getFirst();
            assertEquals(List.of(new TransferValue.Text("second"), new TransferValue.Text("first")),
                    nestedValues(details(session, item.object())));
        }
    }

    @Test
    void reportsMissingHeaderModelBeforeCreatingAStore() throws Exception {
        var before = sessionDirectories();
        var failure = assertThrows(IOException.class,
                () -> open(FIXTURES.resolve("ili24/relations-demo.xtf"), List.of(), RUN));
        assertTrue(failure.getMessage().contains("RelationsDemo"), failure::getMessage);
        assertEquals(before, sessionDirectories());
    }

    @Test
    void releasesTemporaryStoreAfterImportFails() throws Exception {
        var xtf = reference24Variant("broken-transfer.xtf", "</i:transfer>", "");
        var before = sessionDirectories();
        var failure = assertThrows(Xtf24Exception.class,
                () -> open(xtf, List.of(FIXTURES.resolve("ili24/Reference24.ili")), RUN));
        assertEquals(Xtf24Exception.Reason.MALFORMED_XML, failure.reason());
        assertEquals(before, sessionDirectories());
    }

    @Test
    void releasesTemporaryStoreWhenImportIsCancelled() throws Exception {
        var before = sessionDirectories();
        CancellationToken cancelAfterStoreCreation = () -> !before.equals(sessionDirectories());
        var failure = assertThrows(OperationCancelledException.class,
                () -> open(FIXTURES.resolve("ili24/relations-demo.xtf"),
                        List.of(FIXTURES.resolve("ili24/RelationsDemo.ili")), cancelAfterStoreCreation));
        assertEquals(CancellationReason.USER_REQUESTED, failure.reason());
        assertEquals(before, sessionDirectories());
    }

    private ExplorerSession openFixture(String version, String model, String transfer) throws Exception {
        var directory = FIXTURES.resolve(version);
        return open(directory.resolve(transfer), List.of(directory.resolve(model + ".ili")), RUN);
    }

    private ExplorerSession open(Path xtf, List<Path> models, CancellationToken cancellation) throws Exception {
        try (var repositories = HostRepositories.createObserved(temp, RepositoryCacheConfiguration.defaults(temp),
                ignored -> {})) {
            var local = new RepositoryConfig(List.of(), FetchPolicy.defaults());
            return ExplorerSession.open(xtf, models, repositories, local, false, cancellation);
        }
    }

    private Path reference24Variant(String file, String original, String replacement) throws IOException {
        var fixture = Files.readString(FIXTURES.resolve("ili24/structures-and-link.xtf"));
        assertTrue(fixture.contains(original));
        return Files.writeString(temp.resolve(file), fixture.replace(original, replacement));
    }

    private static void assertModel(ExplorerSession session, String name) {
        assertTrue(session.plan().models().stream().anyMatch(model -> model.name().declared().equals(QualifiedName.of(name))));
    }

    private static void assertReference(Entry entry, String key, OptionalLong target) {
        var reference = assertInstanceOf(TransferValue.Reference.class, entry.value().orElseThrow());
        assertEquals(key, reference.target().value());
        assertEquals(target, entry.targetPosition());
        assertFalse(entry.hasChildren());
    }

    private static TransferValue.Repeated details(ExplorerSession session, TransferObject item) {
        return assertInstanceOf(TransferValue.Repeated.class, field(session, item, "details"));
    }

    private static TransferValue field(ExplorerSession session, TransferObject item, String name) {
        var slot = session.plan().object(item.type()).orElseThrow().slots().stream()
                .filter(candidate -> candidate.name().declared().last().equals(name)).findFirst().orElseThrow();
        return item.value(slot.symbol()).orElseThrow();
    }

    private static List<TransferValue> nestedValues(TransferValue.Repeated details) {
        return details.values().stream().map(TransferValue.Structured.class::cast)
                .flatMap(value -> value.values().values().stream()).toList();
    }

    private static Set<Path> sessionDirectories() {
        try (var entries = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return entries.filter(path -> path.getFileName().toString().startsWith("interlis-explorer-"))
                    .collect(Collectors.toSet());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
