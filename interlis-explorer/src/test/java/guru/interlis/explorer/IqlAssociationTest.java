package guru.interlis.explorer;

import guru.interlis.execution.CancellationToken;
import guru.interlis.transfer.TransferPlan;
import guru.interlis.transfer.TransferValue;
import guru.interlis.xtf23.Xtf23Reader;
import guru.interlis.xtf24.Xtf24Reader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static guru.interlis.explorer.IqlTest.*;
import static org.junit.jupiter.api.Assertions.*;

class IqlAssociationTest {
    @TempDir Path directory;
    private static final CancellationToken RUN = CancellationToken.none();

    private DuckDbStore open(TransferPlan plan, String xml) throws Exception {
        var file = directory.resolve("relations.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf24Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        return DuckDbStore.openReadOnly(file, plan);
    }

    private static List<List<String>> rows(DuckDbStore store, String text) throws Exception {
        return new ExplorerQueries(store).execute(ExplorerQueries.Mode.IQL, text, new ExplorerQueries.Cancellation()).rows();
    }

    private static String model() throws Exception { return Files.readString(fixture("RelationsDemo.ili")); }
    private static String data() throws Exception { return Files.readString(fixture("relations-demo.xtf")); }

    @Test
    void oneParticipantOfATernaryLinkDoesNotDetermineTheTarget() throws Exception {
        var plan = plan("RelationsDemo", model().replace("ASSOCIATION Review", """
                CLASS Project = END Project;
                ASSOCIATION Review""").replace("subject -- {0..*} Item;", "subject -- {1} Item; project -- {1} Project;"));
        var xml = data().replace("<reviewer", "<project i:ref=\"a\"/><reviewer").replace("</Data>", """
                <Project i:tid="a"/><Project i:tid="b"/>
                <Review i:tid="r2"><subject i:ref="i2"/><project i:ref="b"/><reviewer i:ref="p1"/></Review>
                </Data>""");
        try (var store = open(plan, xml)) {
            assertEquals(List.of(List.of("2")), rows(store, "SELECT ELEMENT_COUNT(subject) FROM Parent"));
            assertEquals(List.of(List.of("i1"), List.of("i2")), rows(store, "SELECT subject FROM Review"));
            assertEquals(List.of(List.of("i1"), List.of("i2")),
                    rows(store, "SELECT TID(i) FROM Parent EXPAND subject AS i"));
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT subject->title FROM Parent", 5));
        }
    }

    @Test
    void retainsCellAndRowOriginsForEmbeddedLinks() throws Exception {
        try (var store = open(plan("RelationsDemo"), data());
             var rows = store.query("SELECT a->note, BID(a) FROM Parent EXPAND \\items AS a",
                     QueryOptions.defaults(), RUN)) {
            assertTrue(rows.next());
            var link = rows.occurrence().orElseThrow();
            assertFalse(link.valuePath().isEmpty());
            var note = rows.occurrence(0).orElseThrow();
            assertEquals(link.sourcePosition(), note.sourcePosition());
            assertTrue(note.valuePath().startsWith(link.valuePath() + "/"));
            assertEquals(new TransferValue.Text("linked"), rows.sourceValue(0).orElseThrow());
            assertEquals("b1", rows.getString(1));
        }
    }

    @Test
    void accessesIndividualLinksWithoutBorrowingTheOwnersIdentity() throws Exception {
        var plan = plan("RelationsDemo", model().replace("subject -- {0..*}", "subject -- {0..1}"));
        try (var store = open(plan, data());
             var rows = store.query("SELECT \\subject, TID(\\subject), \\subject->remark FROM Parent",
                     QueryOptions.defaults(), RUN)) {
            assertTrue(rows.next());
            assertEquals("r1", rows.getString(1));
            assertEquals("", rows.occurrence(0).orElseThrow().valuePath());
            assertInstanceOf(TransferValue.Structured.class, rows.sourceValue(0).orElseThrow());
            assertEquals(new TransferValue.Text("reviewed"), rows.sourceValue(2).orElseThrow());
        }
    }

    @Test
    void navigatesEmbeddedAndIndependentLinksBeforeResolvingTheirTargets() throws Exception {
        var plan = plan("RelationsDemo");
        var xml = data().replace("</Data>", """
                <Parent i:tid="p2"/>
                <Review i:tid="r2"><subject i:ref="lost"/><reviewer i:ref="p1"/></Review>
                <Review i:tid="r3"><reviewer i:ref="p1"/></Review>
                <Review i:tid="r4"><subject i:ref="p1"/><reviewer i:ref="p1"/></Review>
                </Data>""");
        try (var store = open(plan, xml)) {
            assertEquals(List.of(List.of("p1", "1", "4", "4"), List.of("p2", "0", "0", "0")), rows(store, """
                    SELECT TID(p), ELEMENT_COUNT(subject), ELEMENT_COUNT(p->\\subject), INTERLIS.objectCount(\\subject)
                    FROM Parent p"""));
            assertEquals(List.of(List.of("r1", "VALUE"), List.of("r2", "UNRESOLVED"), List.of("r3", "MISSING"),
                    List.of("r4", "INCOMPATIBLE")), rows(store, """
                    SELECT TID(r), STATE(r->subject) FROM Parent p EXPAND p->\\subject AS r"""));
            assertEquals(List.of(List.of("linked", "NULL", "p1")), rows(store, """
                    SELECT a->note, TID(a), TID(a->parent) FROM Parent EXPAND \\items AS a"""));
            assertEquals(List.of(List.of("linked", "VALUE"), List.of("NULL", "MISSING")), rows(store, """
                    SELECT i->\\parent->note, STATE(\\parent) FROM Item i"""));
            assertEquals(List.of(List.of("5")), rows(store,
                    "SELECT COUNT(*) FROM Parent LEFT EXPAND \\subject AS r"));
        }
    }

    @Test
    void comparesEmbeddedLinksByOccurrenceEvenWithoutTransferIds() throws Exception {
        var xml = data().replace("</Data>", """
                <Item i:tid="i3"><parent i:ref="p1"><Link><note>linked</note></Link></parent></Item>
                </Data>""");
        try (var store = open(plan("RelationsDemo"), xml)) {
            assertEquals(List.of(List.of("2")), rows(store, """
                    SELECT COUNT(*) FROM Parent p EXPAND p->items AS i VIA Link AS a
                    WHERE i->parent == p AND i->\\parent == a AND i->items[Link] == a AND a <> i
                    """));
            assertEquals(List.of(List.of("2")), rows(store, """
                    SELECT COUNT(*) FROM Link a WHERE a->items->\\parent == a
                    """));
            assertEquals(List.of(List.of("2")), rows(store, """
                    SELECT COUNT(*) FROM Parent p EXPAND p->\\items AS a
                    WHERE EXISTS(p->parent[Link][THIS <> a])
                    """));
            assertEquals(List.of(List.of("i2")), rows(store, """
                    SELECT TID(i) FROM Item i WHERE (i->\\parent == i->\\parent) IS UNKNOWN
                    """));
        }
    }

    @Test
    void aStructureInAnEmbeddedLinkReturnsToThatLink() throws Exception {
        var schema = model().replace("note : TEXT;", "note : TEXT; detail : Detail;");
        var xml = data().replace("</note>", """
                </note><detail><Detail><owner i:ref="missing"/></Detail></detail>""");
        try (var store = open(plan("RelationsDemo", schema), xml)) {
            assertEquals(List.of(List.of("linked")), rows(store, """
                    SELECT a->detail->PARENT->note FROM Link a
                    WHERE a->detail->owner IS UNRESOLVED AND a->detail->PARENT == a
                      AND a->detail->PARENT <> a->items
                    """));
        }
    }

    @Test
    void resolvesAnXtf23AssociationReferenceToTheSameLinkAsRoleNavigation() throws Exception {
        var dir = fixture("Reference24.ili").getParent().resolveSibling("ili23");
        var schema = Files.readString(dir.resolve("Reference23.ili")).replace("END Records;", """
                ASSOCIATION Review (OID) =
                  subject -- {0..*} Item;
                  reviewer -- {0..*} Parent;
                END Review;
                STRUCTURE Pointer = direct : REFERENCE TO Review; END Pointer;
                CLASS Holder = pointer : Pointer; END Holder;
                END Records;""");
        var plan = plan("Reference23", schema);
        var xml = Files.readString(dir.resolve("identity.xtf")).replaceFirst("</Reference23.Records>", """
                <Reference23.Records.Review TID="r1">
                  <subject REF="item-1"/><reviewer REF="parent-1"/>
                </Reference23.Records.Review>
                <Reference23.Records.Holder TID="h1">
                  <pointer><Reference23.Records.Pointer><direct REF="r1"/></Reference23.Records.Pointer></pointer>
                </Reference23.Records.Holder>
                </Reference23.Records>""");
        var file = directory.resolve("review.duckdb");
        try (var store = DuckDbStore.open(file, plan);
             var reader = new Xtf23Reader(plan, new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)))) {
            store.importTransfer(reader, RUN);
        }
        try (var store = DuckDbStore.openReadOnly(file, plan)) {
            assertEquals(List.of(List.of("h1", "r1")), rows(store, """
                    SELECT TID(h), TID(a) FROM Holder h
                    EXPAND h->pointer->direct->reviewer->subject AS i VIA Review AS a
                    WHERE h->pointer->direct == a AND h->pointer->PARENT == h
                    """));
        }
    }

    @Test
    void resolvesReferencesToStandaloneAssociationsInTheLinkNamespace() throws Exception {
        var schema = model().replace("END Data;", """
                STRUCTURE Pointer =
                  direct : REFERENCE TO Review;
                  wildcard : REFERENCE TO ANYCLASS;
                END Pointer;
                CLASS Holder = pointer : Pointer; END Holder;
                END Data;""");
        var xml = data().replace("</Data>", """
                <Holder i:tid="h1"><pointer><Pointer>
                  <direct i:ref="r1"/><wildcard i:ref="r1"/>
                </Pointer></pointer></Holder>
                </Data>""");
        try (var store = open(plan("RelationsDemo", schema), xml)) {
            assertEquals(List.of(List.of("h1")), rows(store, """
                    SELECT TID(h) FROM Holder h
                    WHERE pointer->direct == pointer->wildcard
                    AND EXISTS(pointer->direct->reviewer->reviewer[Review][THIS == h->pointer->direct])
                    """));
        }
    }

    @Test
    void qualifiesTheSourceRoleAndKeepsTheBinaryLinkIdentity() throws Exception {
        var plan = plan("RelationsDemo");
        try (var store = open(plan, data())) {
            assertEquals(rows(store, "SHOW RELATIONSHIPS Parent"), rows(store, "SHOW RELATIONSHIPS Data.Parent"));
            assertEquals(rows(store, "SELECT TID(r), r->remark FROM Parent EXPAND reviewer[Data.Review] AS r"),
                    rows(store, "SELECT TID(r), r->remark FROM Data.Parent EXPAND subject AS i VIA Data.Review AS r"));
            assertEquals(List.of(List.of("r1", "reviewed")), rows(store, """
                    SELECT TID(r), r->remark FROM Parent p EXPAND p->reviewer[Review] AS r"""));
            assertEquals(List.of(List.of("linked")), rows(store,
                    "SELECT l->note FROM Parent EXPAND parent[RelationsDemo.Data.Link] AS l"));
            assertEquals(List.of(List.of("linked"), List.of("NULL")), rows(store,
                    "SELECT items[Link]->note FROM Item"));
            assertEquals(rows(store, "SELECT TID(a) FROM Parent EXPAND \\items AS a"),
                    rows(store, "SELECT TID(a) FROM Parent EXPAND parent[Link] AS a"));
        }
        for (var path : List.of("subject[Review]", "reviewer[Parent]", "reviewer[Link]")) {
            assertThrows(Iql.QueryException.class, () -> Iql.compile(plan,
                    "SELECT COUNT(*) FROM Parent EXPAND " + path + " AS r", 10));
        }
    }

    @Test
    void selectsTheActualStartingRoleInAReflexiveAssociation() throws Exception {
        var plan = plan("RelationsDemo", model().replace("subject -- {0..*} Item;", "subject -- {0..*} Parent;"));
        var xml = data().replace("<subject i:ref=\"i1\"/>", "<subject i:ref=\"p2\"/>")
                .replace("</Data>", "<Parent i:tid=\"p2\"/></Data>");
        try (var store = open(plan, xml)) {
            assertEquals(List.of(List.of("1", "0"), List.of("0", "1")), rows(store, """
                    SELECT ELEMENT_COUNT(reviewer[Review]), ELEMENT_COUNT(subject[Review]) FROM Parent"""));
        }
    }

    @Test
    void disambiguatesParticipantsBySourceEvenWhenTheTargetIsUniquePerPair() throws Exception {
        var plan = plan("RelationsDemo", model().replace("subject -- {0..*} Item;",
                "subject -- {1} Item; other -- {1} Parent;"));
        var xml = data().replace("<reviewer", "<other i:ref=\"p2\"/><reviewer")
                .replace("</Data>", "<Parent i:tid=\"p2\"/></Data>");
        try (var store = open(plan, xml)) {
            String query = "SELECT ELEMENT_COUNT(\\subject) FROM Parent";
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, query, 10));
            assertEquals(2, error.corrections().size());
            for (var fix : error.corrections()) {
                var edit = fix.edits().getFirst();
                assertEquals("\\subject", query.substring(edit.start(), edit.end()));
                Iql.compile(plan, query.replace("\\subject", edit.replacement()), 10);
            }
            assertEquals(List.of(List.of("1", "0"), List.of("0", "1")), rows(store, """
                    SELECT ELEMENT_COUNT(reviewer[Review]), ELEMENT_COUNT(other[Review]) FROM Parent"""));
            assertEquals(List.of(List.of("p2", "i1")), rows(store, """
                    SELECT TID(p), TID(i) FROM Parent p EXPAND p->other[Review]->subject AS i"""));
        }
    }

    @Test
    void respectsHiddenAndExternalSourceRoles() throws Exception {
        var plan = plan("RelationsDemo", model().replace("  END Data;", """
                    CLASS Child EXTENDS Parent = END Child;
                    ASSOCIATION Narrow EXTENDS Review = reviewer (EXTENDED,HIDING) -- {0..*} Child; END Narrow;
                  END Data;"""));
        Iql.compile(plan, "SELECT ELEMENT_COUNT(reviewer[Narrow]) FROM Child", 10);
        assertThrows(Iql.QueryException.class, () -> Iql.compile(plan, "SELECT reviewer[Review] FROM Child", 10));
        var external = plan("RelationsDemo", model().replace("reviewer --", "reviewer (EXTERNAL) --"));
        assertThrows(Iql.QueryException.class, () -> Iql.compile(external, "SELECT reviewer[Review] FROM Parent", 10));
    }

    @Test
    void preservesBooleanFiltersWhenTheAssociationHasTheSameName() throws Exception {
        var plan = plan("RelationsDemo", model().replace("CLASS Parent =", "CLASS Parent = Review : BOOLEAN;")
                .replace("subject -- {0..*} Item;", "subject -- {0..*} Parent;"));
        var xml = data().replace("<subject i:ref=\"i1\"/>", "<subject i:ref=\"p2\"/>")
                .replace("</Data>", "<Parent i:tid=\"p2\"><Review>true</Review></Parent></Data>");
        try (var store = open(plan, xml)) {
            assertEquals(List.of(List.of("1", "0"), List.of("0", "1")), rows(store, """
                    SELECT ELEMENT_COUNT(subject[Review]), ELEMENT_COUNT(subject[RelationsDemo.Data.Review]) FROM Parent"""));
        }
    }

    @Test
    void ordersLinksBySuppliedPositionIncludingUnresolvedEndsAndRetainsOrigins() throws Exception {
        var plan = plan("RelationsDemo", model().replace("subject --", "subject (ORDERED) --"));
        var xml = data().replace("<subject i:ref=\"i1\"/>", "<subject i:ref=\"i1\" i:order_pos=\"2\"/>")
                .replace("</Data>", """
                        <Review i:tid="r2"><subject i:ref="i2" i:order_pos="1"/><reviewer i:ref="p1"/></Review>
                        <Review i:tid="r3"><subject i:ref="lost" i:order_pos="3"/><reviewer i:ref="p1"/></Review>
                        <Review i:tid="r4"><reviewer i:ref="p1"/></Review>
                        </Data>""");
        try (var store = open(plan, xml)) {
            assertEquals(List.of(List.of("r2", "1"), List.of("r1", "2"), List.of("r3", "3"), List.of("r4", "NULL")),
                    rows(store, "SELECT TID(a), pos FROM Parent EXPAND \\subject AS a AT pos"));
            assertEquals(List.of(List.of("r3", "3")), rows(store, """
                    SELECT TID(a), pos FROM Parent LEFT EXPAND reviewer[Review][subject IS UNRESOLVED] AS a AT pos"""));
            assertEquals(List.of(List.of("r2", "r1", "r3", "MISSING")), rows(store, """
                    SELECT TID(\\subject[FIRST]), TID(reviewer[Review][2]), TID(\\subject[LAST]),
                           STATE(\\subject[4]) FROM Parent"""));
            try (var cursor = store.query("SELECT \\subject[2], \\subject[2]->remark FROM Parent", QueryOptions.defaults(), RUN)) {
                assertTrue(cursor.next());
                assertInstanceOf(TransferValue.Structured.class, cursor.sourceValue(0).orElseThrow());
                assertEquals(new TransferValue.Text("reviewed"), cursor.sourceValue(1).orElseThrow());
            }
        }
    }

    @Test
    void filtersAndAggregatesOnTheLinkAndCountsRepeatedParticipants() throws Exception {
        var plan = plan("RelationsDemo", model().replace("remark : TEXT;", "amount : 0..100; remark : TEXT;"));
        var xml = data().replace("<remark>", "<amount>4</amount><remark>").replace("</Data>", """
                <Review i:tid="r2"><subject i:ref="i1"/><reviewer i:ref="p1"/><amount>5</amount></Review>
                <Review i:tid="r3"><subject i:ref="lost"/><reviewer i:ref="p1"/><amount>6</amount></Review>
                <Parent i:tid="p2"/>
                </Data>""");
        try (var store = open(plan, xml)) {
            assertEquals(List.of(List.of("p1", "r1"), List.of("p1", "r2")), rows(store, """
                    SELECT TID(p), TID(a) FROM Parent p EXPAND p->subject AS i VIA Review AS a
                    WHERE EXISTS(p->reviewer[Review][subject == i AND THIS <> a])
                    """));
            assertEquals(List.of(List.of("r3")), rows(store, """
                    SELECT TID(a) FROM Review a WHERE a == THIS AND a->subject IS UNRESOLVED
                    """));
            assertEquals(List.of(List.of("p2")), rows(store, """
                    SELECT TID(p) FROM Parent p LEFT EXPAND p->\\subject AS a WHERE (a == a) IS UNKNOWN
                    """));
            assertEquals(List.of(List.of("15", "11", "2", "3"), List.of("NULL", "NULL", "0", "0")), rows(store, """
                    SELECT ELEMENT_SUM(\\subject->amount), ELEMENT_SUM(reviewer[Review][amount > 4]->amount),
                           ELEMENT_COUNT(reviewer[Review]->subject), ELEMENT_COUNT(\\subject) FROM Parent"""));
            assertEquals(List.of(List.of("0", "1"), List.of("3", "1")), rows(store, """
                    SELECT ELEMENT_COUNT(\\subject) AS n, COUNT(*) FROM Parent p
                    GROUP BY ELEMENT_COUNT(p->reviewer[Review]) ORDER BY n"""));
            assertEquals(List.of(List.of("p1")), rows(store, """
                    SELECT TID(p) FROM Parent p WHERE EXISTS(\\subject[subject IS UNRESOLVED])
                    AND ALL(reviewer[Review] WHERE amount >= 4)"""));
            assertEquals(List.of(List.of("r1", "i1"), List.of("r2", "i1")), rows(store, """
                    SELECT TID(a), TID(i) FROM Parent EXPAND reviewer[Review]->subject AS i VIA Review AS a"""));
            assertEquals(List.of(List.of("p1", "r3"), List.of("p2", "NULL")), rows(store, """
                    SELECT TID(p), TID(r) FROM Parent p LEFT EXPAND p->\\subject[amount > 5] AS r"""));
        }
    }

    @Test
    void doesNotPickOneOfSeveralLinksForASingleEndpoint() throws Exception {
        var schema = model().replace("subject -- {0..*}", "subject -- {0..1}");
        var xml = data().replace("</Data>", """
                <Review i:tid="r2"><subject i:ref="i1"/><reviewer i:ref="p1"/></Review>
                </Data>""");
        try (var store = open(plan("RelationsDemo", schema), xml)) {
            assertEquals(List.of(List.of("p1")), rows(store, """
                    SELECT TID(p) FROM Parent p
                    WHERE (p->subject == p->subject) IS UNKNOWN AND (p->\\subject <> p->\\subject) IS UNKNOWN
                    """));
        }
    }

    @Test
    void reportsConflictingOrderPositionsWithoutChoosingAnArbitraryLink() throws Exception {
        var plan = plan("RelationsDemo", model().replace("subject --", "subject (ORDERED) --"));
        var xml = data().replace("<subject i:ref=\"i1\"/>", "<subject i:ref=\"i1\" i:order_pos=\"2\"/>")
                .replace("</Data>", """
                        <Review i:tid="r2"><subject i:ref="i2" i:order_pos="2"/><reviewer i:ref="p1"/></Review>
                        </Data>""");
        try (var store = open(plan, xml)) {
            assertEquals(List.of(List.of("p1")), rows(store, """
                    SELECT TID(p) FROM Parent p WHERE (\\subject[2] == \\subject[2]) IS UNKNOWN
                    """));
            assertEquals(List.of(List.of("INVALID", "NULL", "2")), rows(store, """
                    SELECT STATE(\\subject[2]), TID(\\subject[FIRST]), ELEMENT_COUNT(\\subject) FROM Parent"""));
        }
    }

    @Test
    void completesLinkPathsWithTheirOwnFieldsAndSourceQualifications() throws Exception {
        var plan = plan("RelationsDemo", model().replace("subject --", "subject (ORDERED) --"));
        assertTrue(completionTexts(plan, "SELECT * FROM Parent p EXPAND p->|")
                .containsAll(List.of("\\subject", "reviewer[Review]", "subject")));
        assertEquals(List.of("\\subject"), completionTexts(plan, "SELECT * FROM Parent p EXPAND p->\\su|"));
        assertEquals(List.of("Link"), completionTexts(plan, "SELECT * FROM Parent p EXPAND p->parent[Data.|] AS a"));
        assertEquals(List.of("Review"), completionTexts(plan, "SELECT * FROM Parent p EXPAND p->reviewer[Data.|] AS a"));
        assertTrue(completionTexts(plan,
                "SELECT * FROM Parent p EXPAND items AS i VIA Link AS a WHERE i->\\parent == |").contains("a"));
        assertTrue(completionTexts(plan,
                "SELECT * FROM Parent p EXPAND items AS i VIA Link AS a WHERE a == i->|").contains("\\parent"));
        assertTrue(completionTexts(plan, "SELECT * FROM Parent p EXPAND p->reviewer[|").contains("Review"));
        assertTrue(completionTexts(plan, "SELECT * FROM Parent p EXPAND p->\\subject[|")
                .containsAll(List.of("remark", "FIRST", "LAST")));
        for (String path : List.of("\\subject", "reviewer[Review]", "reviewer[Review][DEFINED(remark)]")) {
            assertTrue(completionTexts(plan, "SELECT r->| FROM Parent p EXPAND p->" + path + " AS r")
                    .containsAll(List.of("subject", "remark", "reviewer")), path);
        }
        assertTrue(completionTexts(plan, "SELECT i->\\parent->| FROM Item i").contains("note"));
        assertTrue(completionTexts(plan, "SELECT i->items[Link]->| FROM Item i").contains("note"));
        assertTrue(completionTexts(plan, "SELECT * FROM Parent p EXPAND p->reviewer[Review]->|").contains("subject"));
        assertTrue(completionTexts(plan, "SELECT i->| FROM Parent p EXPAND p->reviewer[Review]->subject AS i")
                .contains("title"));
    }

    @Test
    void qualifiesASourceNamedLikeItsClassWithoutRequiringAnExplicitAlias() throws Exception {
        var plan = plan("RelationsDemo", model().replace("reviewer --", "Parent --"));
        try (var store = open(plan, data().replace("<reviewer ", "<Parent "))) {
            assertEquals(List.of(List.of("1")), rows(store, "SELECT ELEMENT_COUNT(Parent[Review]) FROM Parent"));
            assertEquals(rows(store, "SELECT ELEMENT_COUNT(subject) FROM Parent"),
                    rows(store, "SELECT ELEMENT_COUNT(Parent[Review]->subject) FROM Parent"));
        }
    }

    @Test
    void takesTheAssociationCardinalityIntoAccountForRepeatedLinksBetweenTheSamePair() throws Exception {
        var plan = plan("RelationsDemo", model().replace("subject -- {0..*}", "subject -- {1}")
                .replace("END Review;", "CARDINALITY = {2}; END Review;"));
        var xml = data().replace("</Data>", """
                <Review i:tid="r2"><subject i:ref="i1"/><reviewer i:ref="p1"/></Review>
                </Data>""");
        try (var store = open(plan, xml)) {
            assertEquals(List.of(List.of("2", "2")), rows(store, """
                    SELECT ELEMENT_COUNT(\\subject), ELEMENT_COUNT(reviewer[Review]->subject) FROM Parent"""));
            assertEquals(List.of(List.of("r1", "i1"), List.of("r2", "i1")), rows(store, """
                    SELECT TID(a), TID(i) FROM Parent EXPAND reviewer[Review]->subject AS i VIA Review AS a"""));
            var role = rows(store, "SHOW RELATIONSHIPS Parent").stream()
                    .filter(row -> row.getFirst().equals("subject")).findFirst().orElseThrow();
            assertEquals("1", role.get(5));
            assertEquals("2", role.get(13));
        }
    }
}
