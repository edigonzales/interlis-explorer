package guru.interlis.explorer;

import guru.interlis.execution.CancellationToken;
import guru.interlis.execution.OperationCancelledException;
import guru.interlis.model.CoordinateType;
import guru.interlis.model.PathIndex;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.xtf24.Xtf24Reader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static guru.interlis.explorer.IqlTest.*;
import static org.junit.jupiter.api.Assertions.*;

class IqlCatalogTest {
    private static final CancellationToken RUN = CancellationToken.none();
    @TempDir Path directory;

    private DuckDbStore emptyStore(TransferPlan plan) throws Exception {
        return openStore(plan, Files.readString(fixture("simple.xtf")).replaceAll("(?s)<Parent .*?</Item>", ""));
    }

    private DuckDbStore openStore(TransferPlan plan, String xml) throws Exception {
        Path path = directory.resolve("catalog.duckdb");
        try (var store = DuckDbStore.open(path, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        return DuckDbStore.openReadOnly(path, plan);
    }

    private static List<List<String>> preview(DuckDbStore store, String query) throws Exception {
        return new ExplorerQueries(store).execute(ExplorerQueries.Mode.IQL, query, new ExplorerQueries.Cancellation()).rows();
    }

    @Test
    void listsThePlanOfAnEmptyStoreWithTypedColumnsAndHostLimits() throws Exception {
        var plan = topics();
        try (var store = emptyStore(plan)) {
            try (var result = store.query("SHOW MODELS;", QueryOptions.defaults(), RUN)) {
                assertEquals(List.of("name", "language_version", "model_version", "is_root", "topic_count", "class_count"),
                        result.columns().stream().map(QueryCursor.Column::label).toList());
                assertTrue(result.next());
                assertEquals("Reference24", result.getString(0));
                assertEquals("2.4", result.getString(1));
                assertTrue(result.getBoolean(3));
                assertEquals(BigDecimal.TWO, result.getDecimal(4));
                assertEquals(new BigDecimal("3"), result.getDecimal(5));
                assertTrue(result.occurrence().isEmpty());
                assertTrue(result.occurrence(0).isEmpty());
                assertTrue(result.sourceValue(0).isEmpty());
                assertFalse(result.next());
                assertFalse(result.truncated());
            }
            try (var rows = store.query("SHOW CLASSES", new QueryOptions(1, 60, Map.of()), RUN)) {
                assertTrue(rows.next());
                assertEquals(QueryCursor.State.NULL, rows.state(5));
                assertFalse(rows.next());
                assertTrue(rows.truncated());
            }
            try (var rows = store.query("SHOW VIEWS", QueryOptions.defaults(), RUN)) {
                assertEquals(QueryCursor.Kind.BOOLEAN, rows.columns().get(4).kind());
                assertFalse(rows.next());
                assertFalse(rows.truncated());
            }
            assertEquals("Item", preview(store, "USING Reference24.More SHOW CLASSES").getFirst().getFirst());
            assertEquals(1, preview(store, "USING Reference24.Data SHOW TOPICS").size());
            assertEquals("Link", preview(store, "SHOW ASSOCIATIONS").getFirst().getFirst());
            assertEquals("Detail", preview(store, "SHOW STRUCTURES").getFirst().getFirst());
            assertTrue(preview(store, "USING Reference24.Data SHOW STRUCTURES").isEmpty());
            assertEquals("P", preview(store, "SHOW DOMAINS").getFirst().getFirst());
            var checks = new java.util.concurrent.atomic.AtomicInteger();
            assertThrows(OperationCancelledException.class, () -> store.query("SHOW CLASSES",
                    QueryOptions.defaults(), () -> checks.incrementAndGet() > 2));
            assertEquals(3, preview(store, "SHOW CLASSES").size());
        }
        assertEquals(Iql.Code.PARAMETER, assertThrows(Iql.QueryException.class,
                () -> Iql.compile(plan, "SHOW CLASSES", 5, Map.of("extra", 2))).code());
        assertEquals(List.of("CLASSES"), completionTexts(plan, "USING Reference24 SHOW cl|"));
        assertTrue(completionTexts(plan, "|").containsAll(List.of("USING", "SELECT", "SHOW")));
        for (String text : List.of("SHOW", "SHOW TABLES", "SHOW CLASSES; SELECT * FROM Item", "SHOW MODELS LIMIT 1")) {
            assertEquals(Iql.Code.SYNTAX, assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, text, 5)).code());
        }
    }

    @Test
    void reportsKnownViewsEvenWhenTheirDerivationsCannotBeQueried() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili")).replace("  END Data;", """
                    VIEW Selected PROJECTION OF i~Item; = amount := i->count; END Selected;
                    VIEW Calculated PROJECTION OF i~Item; = doubled := i->count + i->count; END Calculated;
                  END Data;"""));
        assertEquals(Iql.compile(plan, "SELECT amount FROM Reference24.Data.Selected", 5),
                Iql.compile(plan, "SELECT amount FROM Data.Selected", 5));
        assertTrue(assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                "SELECT * FROM Data.Calculated", 5)).getMessage().contains("Unsupported INTERLIS view"));
        try (var store = emptyStore(plan);
             var rows = store.query("USING Reference24.Data SHOW VIEWS", QueryOptions.defaults(), RUN)) {
            assertTrue(rows.next());
            assertEquals("Calculated", rows.getString(0));
            assertEquals("PROJECTION", rows.getString(2));
            assertEquals("Reference24.Data.Item", rows.getString(3));
            assertFalse(rows.getBoolean(4));
            assertNull(rows.getDecimal(5));
            assertTrue(rows.next());
            assertEquals("Selected", rows.getString(0));
            assertTrue(rows.getBoolean(4));
            assertEquals(BigDecimal.ONE, rows.getDecimal(5));
            Iql.compile(plan, "SELECT * FROM " + rows.getString(1), 5);
            assertFalse(rows.next());
        }
    }

    @Test
    void describesEffectiveSlotsAndNavigatesTheirModelTypesWithoutData() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili")).replace("  END Data;", """
                    CLASS Special EXTENDS Item =
                      area : 0.00..100.00 [INTERLIS.m];
                      labels : BAG {0..*} OF Detail;
                    END Special;
                    VIEW Selected PROJECTION OF i~Item; = amount := i->count; END Selected;
                  END Data;"""));
        try (var store = emptyStore(plan);
             var star = store.query("SELECT * FROM Special", QueryOptions.defaults(), RUN)) {
            var description = preview(store, "DESCRIBE Special");
            assertEquals(star.columns().stream().map(QueryCursor.Column::label).toList(),
                    description.stream().filter(r -> r.get(1).equals("ATTRIBUTE")).map(List::getFirst).toList());
            assertEquals(List.of("required", "ATTRIBUTE", "TEXT*3", "1", "true"),
                    description.getFirst().subList(0, 5));
            assertEquals("Reference24.Data.Item", description.getFirst().get(7));
            assertEquals("true", description.getFirst().get(8));
            assertTrue(description.stream().anyMatch(r -> r.getFirst().equals("parent") && r.get(8).equals("true")));
            assertEquals("0..2", description.get(1).get(3));
            assertEquals("true", description.get(1).get(9));
            var area = preview(store, "DESCRIBE Reference24.Data.Special->area").getFirst();
            assertEquals("INTERLIS.m", area.get(5));
            assertEquals("NUMERIC 0.00..100.00 [INTERLIS.m]", area.get(2));
            assertEquals("false", area.get(8));
            assertEquals(preview(store, "DESCRIBE Detail"), preview(store, "DESCRIBE Data.Item->details"));
            assertEquals(preview(store, "DESCRIBE Detail"), preview(store, "DESCRIBE Special->labels"));
            assertEquals(preview(store, "DESCRIBE Detail"), preview(store, "DESCRIBE Parent->items->details"));
            assertEquals("amount", preview(store, "DESCRIBE Selected").getFirst().getFirst());
            assertEquals(preview(store, "DESCRIBE Parent->title"), preview(store, "DESCRIBE Item->parent->title"));
        }
        assertEquals(List.of("DESCRIBE Special->labels"), corrected(plan, "DESCRIBE Special->labes"));
        assertEquals(List.of("DESCRIBE Parent"), corrected(plan, "DESCRIBE Parnt"));
        assertEquals(List.of("DESCRIBE Reference24.Data.Parent"),
                corrected(plan, "DESCRIBE Reference24.Data.Parnt"));
        assertEquals(List.of("label"), completionTexts(plan, "DESCRIBE Parent->items->details->|"));
        assertTrue(completionTexts(plan, "DESCRIBE Parent->|").containsAll(List.of("title", "items")));
        assertTrue(completionTexts(plan, "SHOW RELATIONSHIPS |").contains("Detail"));
        for (var bad : List.of("DESCRIBE Item->details[1]", "DESCRIBE Item->details[label == \"x\"]",
                "DESCRIBE Item->count->name", "SHOW RELATIONSHIPS Item->count", "SHOW DESCRIBE Item")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, bad, 10));
        }
    }

    @Test
    void distinguishesNavigableRolesFromConcreteAssociationParticipants() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("subject --", "subject (ORDERED) --"));
        try (var store = openStore(plan, Files.readString(fixture("relations-demo.xtf")))) {
            var roles = preview(store, "SHOW RELATIONSHIPS Parent");
            var subject = roles.stream().filter(r -> r.getFirst().equals("subject")).findFirst().orElseThrow();
            assertEquals(List.of("subject", "ROLE", "RelationsDemo.Data.Item", "RelationsDemo.Data.Review",
                    "reviewer", "0..*", "true", "true", "false", "false", "true",
                    "\\subject", "reviewer[Review]", "0..*"), subject);
            var items = roles.stream().filter(r -> r.getFirst().equals("items")).findFirst().orElseThrow();
            assertEquals("true", items.get(8));
            for (var role : roles) {
                for (int column : List.of(0, 11, 12)) {
                    Iql.compile(plan, "SELECT ELEMENT_COUNT(p->" + role.get(column) + ") FROM Parent p", 5);
                }
            }
            assertEquals(preview(store, "DESCRIBE Item"), preview(store, "DESCRIBE Parent->subject"));
            var ends = preview(store, "SHOW RELATIONSHIPS Review");
            assertEquals(2, ends.size());
            assertTrue(ends.stream().allMatch(r -> r.get(5).equals("0..*") && r.get(6).equals("false")));
            assertEquals(List.of("subject", "reviewer", "remark"), preview(store, "DESCRIBE Review")
                    .stream().map(List::getFirst).toList());
            var ref = preview(store, "SHOW RELATIONSHIPS Item->details").getFirst();
            assertEquals(List.of("owner", "REFERENCE", "RelationsDemo.Data.Parent"), ref.subList(0, 3));
            assertEquals("true", ref.get(10));
        }
    }

    @Test
    void keepsExternalUnrestrictedReferencesVisibleWithoutInventingATarget() throws Exception {
        var plan = plan("RelationsDemo", Files.readString(fixture("RelationsDemo.ili"))
                .replace("REFERENCE TO Parent", "REFERENCE TO (EXTERNAL) ANYCLASS"));
        try (var store = openStore(plan, Files.readString(fixture("relations-demo.xtf")));
             var ref = store.query("SHOW RELATIONSHIPS Detail", QueryOptions.defaults(), RUN)) {
            assertTrue(ref.next());
            assertNull(ref.getString(2));
            assertNull(ref.getBoolean(8));
            assertTrue(ref.getBoolean(9));
            assertFalse(ref.getBoolean(10));
            assertEquals("REFERENCE TO ANYCLASS", preview(store, "DESCRIBE Detail->owner").getFirst().get(2));
        }
    }

    @Test
    void profilesInheritedAttributesInModelOrderAndDistinguishesMissingContainers() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("CLASS Item =", "CLASS Base = note : TEXT; END Base; CLASS Item EXTENDS Base ="));
        try (var store = openStore(plan, Files.readString(fixture("simple.xtf")))) {
            var profile = preview(store, "PROFILE Item");
            assertEquals(List.of("note", "required", "details", "count", "points", "trace", "traces", "shape", "shapes"),
                    profile.stream().map(List::getFirst).toList());
            for (var row : profile) {
                assertEquals(1, row.subList(4, 12).stream().mapToInt(Integer::parseInt).sum());
            }
            assertEquals("1", profile.get(2).get(5));
            assertEquals(List.of("1", "3", "3"), profile.get(3).subList(12, 15));
            assertEquals(List.of(List.of("1", "0", "0")), preview(store,
                    "SELECT object_count, value_count, distinct_count FROM (PROFILE Base)"));
        }
    }

    @Test
    void bindsOneDimensionalAxesAtTheModelBoundary() throws Exception {
        // The transfer planner admits only two or three ordinates. Check the
        // one-dimensional model case without inventing an unsupported transfer.
        var plan = plan("Reference24");
        var coordinate = plan.schema().semanticGraph().types().stream()
                .filter(CoordinateType.class::isInstance).map(CoordinateType.class::cast).findFirst().orElseThrow();
        var axis = coordinate.axes().getFirst();
        var single = new CoordinateType(coordinate.id(), coordinate.origin(), 1, List.of(axis),
                false, coordinate.referenceSystem(), java.util.Optional.empty());
        var index = new PathIndex(PathIndex.Kind.POSITION, java.util.Optional.of(java.math.BigInteger.ONE));
        var token = new IqlSyntax.Token(IqlSyntax.Kind.WORD, "height", 0, 6);
        assertEquals(axis, IqlModel.axis(single, index, token).range());
        assertThrows(Iql.QueryException.class, () -> IqlModel.axis(single,
                new PathIndex(PathIndex.Kind.POSITION, java.util.Optional.of(java.math.BigInteger.TWO)), token));
    }

    @Test
    void extractsAnExactSignedOrdinateThroughAStructureMember() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    label :", "    height : COORD -100.00..100.00, -100.00..100.00; label :"));
        var xml = Files.readString(fixture("structures-and-link.xtf")).replace("<label>second</label>", """
                <height xmlns:g="http://www.interlis.ch/geometry/1.0">
                  <g:coord><g:c1>-1.25E-7</g:c1><g:c2>2.00</g:c2></g:coord>
                </height><label>second</label>""");
        try (var store = openStore(plan, xml);
             var cursor = store.query("SELECT details[1]->height[1] FROM Item WHERE details[1]->height[1] == -0.000000125",
                     QueryOptions.defaults(), RUN)) {
            assertTrue(cursor.next());
            assertEquals("-0.000000125", cursor.getDecimal(0).toPlainString());
            assertTrue(cursor.sourceValue(0).isPresent());
        }
    }

    @Test
    void profilesOrderedExtensionsAndDistinguishesUnknownValues() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = COORD", """
                        Rank = (low,high) ORDERED;
                        ExtendedRank EXTENDS Rank = (urgent);
                        P = COORD""")
                .replace("      required :", "      severity : Rank; priority : ExtendedRank; required :"));
        var xml = Files.readString(fixture("simple.xtf")).replace("<required>",
                "<severity>high</severity><priority>urgent</priority><required>")
                .replace("</Data>", "<Item i:tid=\"foreign\"><priority>foreign</priority></Item></Data>");
        try (var store = openStore(plan, xml)) {
            assertEquals(List.of(List.of("1", "1")), preview(store, """
                    SELECT COUNT_IF(priority > severity), COUNT_IF((priority > #low) IS UNKNOWN) FROM Item
                    """));
            assertEquals(List.of(List.of("urgent")), preview(store,
                    "SELECT path FROM (PROFILE Item->priority) WHERE direct_count > 0"));
        }
        assertTrue(completionTexts(plan, "SELECT * FROM Item WHERE priority >= #ur|").contains("urgent"));
    }

    @Test
    void listsEffectiveEnumerationNodesAndNumbersOnlySelectableValues() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("    P = COORD", """
                            Cover = (road(main,side(north,south)),water);
                            ExtendedCover EXTENDS Cover = (road(bridge));
                            Tree = ALL OF ExtendedCover;
                            P = COORD""")
                .replace("    label :", "    art : ExtendedCover; label :")
                .replace("      required :", "      cover : ExtendedCover; node : Tree; required :"));
        var xml = Files.readString(fixture("simple.xtf")).replace("<required>",
                "<cover>road.bridge</cover><node>road.side</node><required>");
        try (var store = openStore(plan, xml)) {
            var expected = List.of("road", "road.main", "road.side", "road.side.north", "road.side.south", "road.bridge", "water");
            assertEquals(List.of(List.of("road", "1"), List.of("road.bridge", "1")), preview(store, """
                    SELECT path, total_count FROM (PROFILE Item->cover) WHERE total_count > 0
                    """));
            assertEquals(List.of(List.of("road.side", "1")), preview(store, """
                    SELECT path, direct_count FROM (PROFILE Item->node) WHERE direct_count > 0
                    """));
            try (var cursor = store.query("PROFILE Item->cover", new QueryOptions(1, 60, Map.of()), RUN)) {
                assertTrue(cursor.next());
                assertNull(cursor.getDecimal(10));
                assertEquals(1, cursor.getDecimal(11).intValueExact());
            }
            var listing = preview(store, "SHOW ENUM ExtendedCover");
            assertEquals(expected, listing.stream().map(List::getFirst).toList());
            assertEquals(listing, preview(store, "SHOW ENUM Item->cover"));
            assertEquals(listing, preview(store, "SHOW ENUM Data.Item->cover"));
            assertEquals(preview(store, "PROFILE Item->cover"), preview(store, "PROFILE Data.Item->cover"));
            assertEquals(preview(store, "SELECT path FROM (SHOW ENUM Item->cover)"),
                    preview(store, "SELECT path FROM (SHOW ENUM Data.Item->cover)"));
            assertEquals(listing, preview(store, "SHOW ENUM Reference24.ExtendedCover"));
            assertEquals(listing, preview(store, "USING Reference24.Data SHOW ENUM Item->details->art"));
            assertEquals(List.of("road.side.north", "3", "road.side", "true", "true", "2", "north", "road"),
                    listing.get(3).subList(0, 8));
            var tree = preview(store, "SHOW ENUM Item->node");
            assertEquals(expected, tree.stream().map(List::getFirst).toList());
            assertEquals(List.of("false", "true", "3"), tree.get(2).subList(3, 6));
            try (var rows = store.query("SHOW ENUM ExtendedCover", QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                assertNull(rows.getString(2));
                assertFalse(rows.getBoolean(3));
                assertFalse(rows.getBoolean(4));
                assertNull(rows.getDecimal(5));
                assertEquals("road", rows.getString(7));
            }
            assertEquals(List.of(List.of(listing.get(5).get(5), tree.get(2).get(5))),
                    preview(store, "SELECT ENUM_ORDER(cover), ENUM_ORDER(node) FROM Item"));
            for (var row : listing) {
                String query = "SELECT * FROM Item WHERE cover == #" + row.getFirst();
                if (Boolean.parseBoolean(row.get(4))) Iql.compile(plan, query, 10);
                else assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 10));
            }
        }
        assertEquals(List.of("SHOW ENUM ExtendedCover"), corrected(plan, "SHOW ENUM ExtenedCover"));
        assertTrue(completionTexts(plan, "SHOW ENUM Ext|").contains("ExtendedCover"));
        assertTrue(completionTexts(plan, "PROFILE Item->|").containsAll(List.of("cover", "node")));
        assertFalse(completionTexts(plan, "PROFILE Item->|").contains("count"));
        for (String path : List.of("Item->details->art", "Item->count", "Detail", "Parent->items")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "PROFILE " + path, 100));
        }
        assertTrue(completionTexts(plan, "SHOW ENUM Item->|").containsAll(List.of("cover", "node", "details")));
        assertFalse(completionTexts(plan, "SHOW ENUM Item->|").contains("count"));
        assertEquals(List.of("art"), completionTexts(plan, "SHOW ENUM Item->details->|"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SHOW ENUM Item->count", 10));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SHOW ENUM P", 10));
    }

    @Test
    void qualifiesAmbiguousDomainNamesAndKeepsTheChosenTopic() throws Exception {
        var plan = plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("TOPIC Data =", "TOPIC Data = DOMAIN State = (old, current);")
                .replace("END Reference24.", "TOPIC Other = DOMAIN State = (planned, active); END Other; END Reference24."));
        assertEquals(List.of("SHOW ENUM Data.State", "SHOW ENUM Other.State"),
                corrected(plan, "SHOW ENUM State"));
        assertEquals(List.of("State"), completionTexts(plan, "SHOW ENUM Data.St|"));
        assertEquals(Iql.compile(plan, "SHOW ENUM Reference24.Data.State", 5),
                Iql.compile(plan, "USING Reference24.Data SHOW ENUM State", 5));
    }

    @Test
    void givesModelLevelDeclarationsPrecedenceWithinTheirOwnNamespace() throws Exception {
        var plan = plan(List.of("Original", "Extra"), """
                INTERLIS 2.4;
                MODEL Original AT "https://example.org/o" VERSION "1" =
                  DOMAIN Cover = (road, water);
                  STRUCTURE Detail = label : TEXT; END Detail;
                END Original.
                MODEL Extra AT "https://example.org/e" VERSION "1" =
                  TOPIC Original =
                    DOMAIN Cover = (hill, forest);
                    CLASS Detail = tag : TEXT; END Detail;
                  END Original;
                END Extra.""");
        assertTrue(Iql.compile(plan, "USING Extra DESCRIBE Original.Detail", 5).parameters().toString().contains("label"));
        assertTrue(Iql.compile(plan, "DESCRIBE Extra.Original.Detail", 5).parameters().toString().contains("tag"));
        assertEquals(Iql.compile(plan, "SELECT tag FROM Extra.Original.Detail", 5),
                Iql.compile(plan, "SELECT tag FROM Original.Detail", 5));
        assertEquals(List.of("Detail"), completionTexts(plan, "SELECT * FROM Original.Det|"));
        assertEquals(List.of("Detail", "Extra.Original.Detail"),
                completionTexts(plan, "DESCRIBE Original.Det|").stream().sorted().toList());
        assertEquals(List.of("Cover", "Extra.Original.Cover"),
                completionTexts(plan, "SHOW ENUM Original.Co|").stream().sorted().toList());
        var domain = Iql.compile(plan, "SHOW ENUM Original.Cover", 5);
        assertEquals(domain, Iql.compile(plan, "USING Extra.Original SHOW ENUM Original.Cover", 5));
        assertTrue(domain.parameters().toString().contains("road"));
        assertTrue(Iql.compile(plan, "SHOW ENUM Extra.Original.Cover", 5).parameters().toString().contains("hill"));
    }

    @Test
    void exposesInlineAndCircularDomainsForInterlis23() throws Exception {
        var source = fixture("Reference24.ili").getParent().resolveSibling("ili23");
        var plan = plan("Reference23", Files.readString(source.resolve("Reference23.ili"))
                .replace("    DOMAIN Point", "    DOMAIN Season (FINAL) = (winter, spring, summer, autumn) CIRCULAR; Point")
                .replace("      UNIQUE code;", "      priority : (high,medium,low) ORDERED; UNIQUE code;"));
        var file = directory.resolve("profile23.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new guru.interlis.xtf23.Xtf23Reader(plan, Files.newInputStream(source.resolve("identity.xtf")))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            assertEquals("2.3", preview(store, "SHOW MODELS").getFirst().get(1));
            var seasons = preview(store, "USING Reference23.Records SHOW ENUM Season");
            assertEquals("winter", seasons.getFirst().getFirst());
            assertEquals("true", seasons.getFirst().get(9));
            assertEquals(seasons, preview(store, "SHOW ENUM Records.Season"));
            var priority = preview(store, "SHOW ENUM Item->priority");
            assertEquals(priority, preview(store, "SHOW ENUM Records.Item->priority"));
            assertEquals(preview(store, "SELECT * FROM Reference23.Records.Item"),
                    preview(store, "SELECT * FROM Records.Item"));
            assertEquals("true", priority.getFirst().get(8));
            assertEquals("false", priority.getFirst().get(9));
            assertEquals(List.of("high", "medium", "low"), priority.stream().map(List::getFirst).toList());
        }
    }

    @Test
    void offersModelContextsOnlyForASingleUnambiguousBinding() throws Exception {
        var plan = plan(List.of("Inventory", "Survey"), """
                INTERLIS 2.4;
                MODEL Inventory (en) AT "https://example.org/original" VERSION "1" =
                  TOPIC Data = CLASS Item = label : TEXT; END Item; END Data;
                END Inventory.
                MODEL Survey (en) AT "https://example.org/survey" VERSION "1" =
                  TOPIC Data = CLASS Item = title : TEXT; END Item; END Data;
                END Survey.
                """);
        String input = "/* 🏠 */ SELECT COUNT(*) FROM Data.Item !! keep";
        int caret = input.indexOf("Item") + 2;
        var proposals = Iql.complete(plan, input, caret);
        assertEquals(List.of("Inventory.Data.Item", "Survey.Data.Item"),
                proposals.stream().map(Iql.Completion::text).sorted().toList());
        for (var proposal : proposals) {
            assertEquals("Data.Item", input.substring(proposal.start(), proposal.end()));
            var applied = input.substring(0, proposal.start()) + proposal.text() + input.substring(proposal.end());
            assertEquals(input.replace("Data.Item", proposal.text()), applied);
            Iql.compile(plan, applied, 5);
        }
        assertTrue(completionTexts(plan, "SELECT * FROM Data./* keep */It|em").isEmpty());
        var choices = corrected(plan, "/* context */ SELECT COUNT(*) FROM Item");
        assertEquals(List.of("/* context */ SELECT COUNT(*) FROM Inventory.Data.Item",
                "/* context */ SELECT COUNT(*) FROM Survey.Data.Item",
                "/* context */ USING Inventory SELECT COUNT(*) FROM Item",
                "/* context */ USING Survey SELECT COUNT(*) FROM Item"), choices);
        var constrained = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                "SELECT COUNT(*) FROM Item i WHERE i IS OF Item", 5));
        assertEquals(2, constrained.corrections().size());
        assertTrue(constrained.corrections().stream().noneMatch(c -> c.title().startsWith("USING")));
    }

    private static TransferPlan topics() throws Exception {
        return plan("Reference24", Files.readString(fixture("Reference24.ili"))
                .replace("END Reference24.", """
                        TOPIC More =
                          CLASS Item = tag : TEXT; END Item;
                        END More;
                        END Reference24."""));
    }

    @Test
    void fillsOnlyMissingPartsOfANameAndKeepsListingsLocal() throws Exception {
        var plan = topics();
        var expected = Iql.compile(plan, "SELECT Item->count FROM ONLY Reference24.Data.Item", 5);
        for (String context : List.of("", "USING Reference24 ", "USING Reference24.Data ", "USING Reference24.More ")) {
            assertEquals(expected, Iql.compile(plan, context + "SELECT Item->count FROM ONLY Data.Item", 5));
            Iql.compile(plan, context + "SELECT tag FROM More.Item", 5);
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, context + "SELECT * FROM Unknown.Item", 5));
        }
        assertEquals(Iql.compile(plan, "SELECT tag FROM More.Item", 5),
                Iql.compile(plan, "USING Reference24.More SELECT tag FROM Item", 5));
        try (var store = emptyStore(plan)) {
            assertEquals(List.of(List.of("0")), preview(store, "USING Reference24.More SELECT COUNT(*) FROM Data.Item"));
            assertEquals(List.of("Item"), preview(store, "USING Reference24.More SHOW CLASSES")
                    .stream().map(List::getFirst).toList());
        }
    }

    @Test
    void neverFallsBackToAnotherModelWhenTheContextLacksTheTopic() {
        var plan = plan(List.of("Inventory", "Survey"), """
                INTERLIS 2.4;
                MODEL Inventory (en) AT "https://example.org/i" VERSION "1" =
                  TOPIC Data = CLASS Item = label : TEXT; END Item; END Data;
                END Inventory.
                MODEL Survey (en) AT "https://example.org/s" VERSION "1" =
                  TOPIC Data = CLASS Item = title : TEXT; END Item; END Data;
                  TOPIC More = CLASS Item = tag : TEXT; END Item; END More;
                END Survey.
                """);
        var ambiguous = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT * FROM Data.Item", 5));
        assertEquals(Iql.Code.BINDING, ambiguous.code());
        assertEquals(Iql.compile(plan, "SELECT label FROM Inventory.Data.Item", 5),
                Iql.compile(plan, "USING Inventory SELECT label FROM Data.Item", 5));
        Iql.compile(plan, "USING Survey.More SELECT title FROM Data.Item", 5);
        Iql.compile(plan, "USING Inventory.Data SELECT tag FROM Survey.More.Item", 5);
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "USING Inventory SELECT * FROM More.Item", 5));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "USING Inventory.More SELECT * FROM Data.Item", 5));
    }

    @Test
    void scopesOnlyShortNamesToTheStatementAndKeepsRoleNavigation() throws Exception {
        var plan = topics();
        var expected = Iql.compile(plan, "SELECT count FROM ONLY Reference24.Data.Item", 5);
        assertEquals(expected, Iql.compile(plan, "USING Reference24.Data SELECT count FROM ONLY Item", 5));
        assertEquals(expected, Iql.compile(plan, "USING Reference24.More SELECT count FROM ONLY Reference24.Data.Item", 5));
        var relation = "SELECT l->note FROM Parent p EXPAND p->items AS i VIA Link AS l WHERE i IS OF Item";
        assertEquals(Iql.compile(plan, relation.replace("OF Item", "OF Reference24.Data.Item"), 5),
                Iql.compile(plan, "USING Reference24.Data " + relation, 5));
        for (var prefix : List.of("", "USING Reference24 ")) {
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, prefix + "SELECT * FROM Item", 5));
            assertEquals(Iql.Code.BINDING, error.code());
            assertEquals(2, error.corrections().size());
        }
        assertEquals(List.of("USING Reference24.More SELECT * FROM Data.Parent"),
                corrected(plan, "USING Reference24.More SELECT * FROM Parent"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                "USING Reference24.More SELECT l->note FROM Reference24.Data.Parent p EXPAND p->items AS i VIA Link AS l", 5));
    }

    @Test
    void preservesLimitsAndCancellationForTopicRelativeNames() throws Exception {
        var plan = topics();
        for (var query : List.of("SELECT * FROM " + "Data.".repeat(16) + "Item",
                "DESCRIBE " + "Data.".repeat(16) + "Item",
                "SELECT * FROM Data.Item WHERE " + "EXISTS(details[".repeat(17) + "#true" + "])".repeat(17))) {
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 5));
            assertEquals(Iql.Code.LIMIT, error.code(), query);
            assertTrue(error.start() > 0 && error.start() < error.end() && error.end() <= query.length());
        }
        try (var store = emptyStore(plan)) {
            assertThrows(OperationCancelledException.class, () -> store.query("SELECT * FROM Data.Item",
                    QueryOptions.defaults(), () -> true));
            var error = assertThrows(Iql.QueryException.class, () -> store.query("SELECT * FROM Data.Unknown",
                    QueryOptions.defaults(), RUN));
            assertEquals(Iql.Code.BINDING, error.code());
            assertEquals(List.of(List.of("0")), preview(store, "SELECT COUNT(*) FROM Data.Item"));
        }
    }

    @Test
    void completesAndCorrectsTheContextAndNamesInsideIt() throws Exception {
        var plan = topics();
        assertEquals(List.of("Reference24"), completionTexts(plan, "USING Ref|"));
        assertTrue(completionTexts(plan, "USING Reference24.|").containsAll(List.of("Data", "More")));
        assertEquals(List.of("Item"), completionTexts(plan, "USING Reference24.More SELECT * FROM Data.It|em"));
        assertEquals(List.of("Item"), completionTexts(plan, "SELECT >Data.It| FROM Parent"));
        assertTrue(completionTexts(plan, "DESCRIBE Data.Item->|").contains("count"));
        assertEquals(List.of("Link"), completionTexts(plan, "SELECT * FROM Parent p EXPAND p->items AS i VIA Data.L|"));
        assertEquals(List.of("Item"), completionTexts(plan, "SELECT * FROM Data.Item i WHERE i IS OF Data.It|"));
        assertTrue(completionTexts(plan, "USING Reference24.More SELECT i->| FROM Item i").contains("tag"));
        assertFalse(completionTexts(plan, "USING Reference24.More SELECT * FROM |").contains("Parent"));
        assertTrue(completionTexts(plan, "USING Reference24.More SELECT * FROM Reference24.Data.|").contains("Parent"));
        assertEquals(List.of("USING /* 🌍 */ Reference24.Data SELECT * FROM Item"),
                corrected(plan, "USING /* 🌍 */ Refernece24.Data SELECT * FROM Item"));
        assertEquals(List.of("USING Reference24.Data SELECT * FROM Item"),
                corrected(plan, "USING Reference24.Dtaa SELECT * FROM Item"));
        for (var input : List.of("USING", "USING Reference24.Data.Item SELECT * FROM Item",
                "USING Reference24 USING Reference24 SELECT * FROM Item", "USING Reference24; SELECT * FROM Item")) {
            assertEquals(Iql.Code.SYNTAX, assertThrows(Iql.QueryException.class,
                    () -> Iql.compile(plan, input, 5)).code());
        }
    }
}
