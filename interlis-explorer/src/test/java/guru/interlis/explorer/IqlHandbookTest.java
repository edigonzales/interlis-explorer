package guru.interlis.explorer;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import guru.interlis.execution.CancellationToken;
import guru.interlis.xtf24.Xtf24Reader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class IqlHandbookTest {
    @TempDir Path directory;
    private static final CancellationToken RUN = CancellationToken.none();

    @Test
    void grammarAndIndexCoverTheDeclaredVocabulary() throws Exception {
        var docs = Path.of(System.getProperty("repo.root"), "docs", "iql");
        var grammar = Files.readString(docs.resolve("iql.ebnf"));
        var index = Files.readString(docs.resolve("funktionen.adoc"));
        var functions = new ArrayList<>(IqlSyntax.VALUE_FUNCTIONS);
        for (var aggregate : IqlSyntax.Aggregate.values()) functions.add(aggregate.name());
        for (var builtin : IqlBuiltin.values()) functions.add(builtin.spelling);
        for (String name : functions) {
            assertTrue(grammar.contains("\"" + name + "\""), name);
            assertTrue(index.contains("`" + (Character.isLowerCase(name.charAt(0)) ? "INTERLIS." : "") + name + "`"), name);
        }
        for (var listing : IqlSyntax.Listing.values()) {
            assertTrue(grammar.contains("\"" + listing.name() + "\""), listing.name());
        }
    }

    private DuckDbStore quarter() throws Exception {
        var data = IqlTest.fixture("../quartier");
        var plan = IqlTest.plan("Quartier", Files.readString(data.resolve("Quartier.ili")));
        try (var store = DuckDbStore.open(directory.resolve("quartier.duckdb"), plan);
             var reader = new Xtf24Reader(plan, Files.newInputStream(data.resolve("quartier.xtf")))) {
            store.importTransfer(reader, RUN);
        }
        return DuckDbStore.openReadOnly(directory.resolve("quartier.duckdb"), plan);
    }

    @Test
    void verifiesSpatialExamples() throws Exception {
        try (var store = quarter()) {
            assumeTrue(store.spatialAvailable(), () -> store.spatialDiagnostic().orElse("DuckDB Spatial required"));
            try (var rows = store.query("""
                    SELECT GEOMETRY(Grenze), GEOMETRY(Fussweg), AREA(Grenze)
                    FROM Grundstueck""", QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                for (int column = 0; column < 2; column++) {
                    var geometry = rows.geometry(column).orElseThrow();
                    assertEquals("EPSG:2056", geometry.crs().orElseThrow());
                    assertEquals(column == 0 ? "POLYGON" : "LINESTRING", geometry.geometryType().orElseThrow());
                    assertEquals(QueryCursor.State.VALUE, rows.state(column));
                    assertEquals(rows.occurrence().orElseThrow().sourcePosition(), geometry.sourcePosition());
                    assertTrue(rows.sourceValue(column).isPresent());
                }
                assertEquals(QueryCursor.Kind.NUMBER, rows.columns().get(2).kind());
                assertTrue(rows.occurrence(2).isEmpty());
                assertFalse(rows.next());
            }
            example(store, "flaeche", """
                    SELECT Nummer, AREA(Grenze) AS Flaeche, LENGTH(Fussweg) AS Weg
                    FROM Grundstueck""", "42|2500|40");
            example(store, "lage", """
                    SELECT Name,
                      WITHIN(Standort, BOX(2600000,1200000,2600050,1200050)) AS Innen,
                      INTERSECTS(Standort, BOX(2600000,1200000,2600050,1200050)) AS Kontakt
                    FROM Gebaeude""", "Scheune|NULL|NULL", "Linde|true|true", "Hof|false|true");
            example(store, "getrennt", """
                    SELECT Name FROM Gebaeude
                    WHERE DISJOINT(Standort, BOX(2600010,1200010,2600030,1200030))""", "Hof");
            example(store, "grundstueck", """
                    SELECT g->Name AS Haus FROM Gebaeude g
                    WHERE EXISTS(FROM Grundstueck p
                      WHERE p->Nummer == "42" AND WITHIN(g->Standort, p->Grenze))""", "Linde");
            example(store, "abstand", """
                    SELECT Name, DISTANCE(Standort, POINT(2600020,1200020)) AS Meter
                    FROM Gebaeude""", "Scheune|NULL", "Linde|0", "Hof|30");
            example(store, "umkreis", """
                    SELECT Name FROM Gebaeude
                    WHERE WITHIN_DISTANCE(Standort, POINT(2600020,1200020), 30)""",
                    "Linde", "Hof");
        }
    }

    @Test
    void verifiesQuarterExamples() throws Exception {
        try (var store = quarter()) {
            exportDiagramData(store);
            example(store, "quelle", "SELECT Name, Baujahr FROM Gebaeude",
                    "Scheune|1910", "Linde|1970", "Hof|2020");
            example(store, "nur", "SELECT Name FROM ONLY Gebaeude", "Scheune");
            example(store, "adresse", """
                    SELECT e->Haus->Name AS Hausname, e->Anschrift->Nummer AS Nr
                    FROM Eingang e""", "Linde|1", "Hof|3", "Hof|5");
            example(store, "expand", """
                    SELECT g->Name AS Hausname, TID(e) AS Eingang
                    FROM Gebaeude g EXPAND g->Eingaenge AS e""",
                    "Linde|e1", "Hof|e2", "Hof|e3");
            String outer = """
                    SELECT g->Name AS Hausname, TID(e) AS Eingang
                    FROM Gebaeude g LEFT EXPAND g->Eingaenge AS e""";
            example(store, "links", outer, "Scheune|NULL", "Linde|e1", "Hof|e2", "Hof|e3");
            try (var rows = store.query(outer, QueryOptions.defaults(), RUN);
                 var owners = store.query("SELECT Name FROM Gebaeude", QueryOptions.defaults(), RUN)) {
                assertTrue(rows.next());
                assertTrue(owners.next());
                assertEquals(owners.occurrence().orElseThrow(), rows.occurrence().orElseThrow());
                assertEquals(QueryCursor.Kind.TEXT, rows.columns().getFirst().kind());
                assertNull(rows.getString(1));
                assertTrue(rows.occurrence(1).isEmpty());
                assertEquals(owners.occurrence(0), rows.occurrence(0));
                assertTrue(rows.occurrence(0).isPresent());
                assertTrue(rows.next());
                assertNotEquals(rows.occurrence(), owners.occurrence());
            }
            example(store, "menge", """
                    SELECT Name, ELEMENT_COUNT(Eingaenge) AS Anzahl
                    FROM Gebaeude WHERE ELEMENT_COUNT(Eingaenge) > 1""", "Hof|2");
            example(store, "alle", """
                    SELECT Name FROM Gebaeude
                    WHERE ALL(Eingaenge WHERE Anschrift->Nummer == "1")""", "Scheune", "Linde");
            example(store, "liste", """
                    SELECT Name, Arbeiten[LAST] AS Letzte FROM Gebaeude
                    WHERE Arbeiten IS NOT EMPTY""", "Linde|2018");
            example(store, "anteile", """
                    SELECT p->Name AS Person, a->Prozent AS Anteil
                    FROM Grundstueck g EXPAND g->Eigentuemer AS p VIA Eigentum AS a
                    ORDER BY Anteil DESC""", "Lea|60", "Jan|40");
            example(store, "gruppen", """
                    SELECT Baujahr, COUNT(*) AS Anzahl FROM Gebaeude
                    GROUP BY Baujahr HAVING COUNT(*) > 0
                    ORDER BY Baujahr DESC LIMIT 2""", "2020|1", "1970|1");
            example(store, "zustand", """
                    SELECT Name, STATE(Hoehe) AS Status FROM Gebaeude
                    WHERE NOT(DEFINED(Hoehe))""", "Scheune|MISSING");
            example(store, "enum", """
                    SELECT Name, ENUM_DEPTH(Zustand) AS Tiefe FROM Gebaeude
                    WHERE Zustand == #genutzt.gut""", "Linde|2");
            example(store, "text", """
                    SELECT Name, INTERLIS.len(Name) AS Laenge FROM Gebaeude
                    WHERE STARTS_WITH(Name, "Li")""", "Linde|5");
            example(store, "klasse", """
                    SELECT TID(g) AS Kennung, g->Name AS Hausname FROM Gebaeude g
                    WHERE g IS OF Wohnhaus""", "g2|Linde", "g3|Hof");
            example(store, "rechnung", """
                    SELECT Name, 2025 - Baujahr AS Alter FROM Gebaeude
                    WHERE Baujahr BETWEEN 1950 AND 2000""", "Linde|55");
            example(store, "modell", "SHOW MODELS", "Quartier|2.4|1|true|1|5");
            example(store, "filter", """
                    SELECT Name FROM Gebaeude
                    WHERE EXISTS(Eingaenge WHERE Anschrift->Nummer == "5")""", "Hof");
            example(store, "einheit", """
                    SELECT Name FROM Gebaeude WHERE Hoehe > 10[INTERLIS.m]""", "Hof");
            example(store, "fall", """
                    SELECT Name, CASE WHEN Baujahr < 1950 THEN "alt"
                                 ELSE "modern" END AS Gruppe
                    FROM Gebaeude""", "Scheune|alt", "Linde|modern", "Hof|modern");
            example(store, "raum", """
                    SELECT Name FROM Gebaeude
                    WHERE Standort[1] == 2600020""", "Linde");
            example(store, "katalog", """
                    SELECT c->name FROM (SHOW CLASSES) c
                    WHERE c->name == "Eingang"\
                    """, "Eingang");
            example(store, "profil", """
                    SELECT name, value_count, missing_count
                    FROM (PROFILE Gebaeude) WHERE name == "Hoehe"\
                    """, "Hoehe|2|1");
            example(store, "wahrheit", """
                    SELECT Name, (Hoehe > 10) IS UNKNOWN AS Unbekannt
                    FROM Gebaeude""", "Scheune|true", "Linde|false", "Hof|false");
            example(store, "position", """
                    SELECT g->Name AS Hausname, jahr, pos
                    FROM Gebaeude g EXPAND g->Arbeiten AS jahr AT pos""",
                    "Linde|1992|1", "Linde|2018|2");
            example(store, "linksummen", """
                    SELECT Nummer, ELEMENT_SUM(\\Eigentuemer->Prozent) AS Summe
                    FROM Grundstueck""", "42|100");
            example(store, "kontext", """
                    USING Quartier.Bestand
                    SELECT Name FROM Wohnhaus ORDER BY Name""", "Hof", "Linde");
            String box = """
                    SELECT Name FROM Gebaeude
                    WHERE WITHIN(Standort, BOX(10, 20, 10, 30));""";
            var bounds = assertThrows(Iql.QueryException.class, () -> Iql.compile(store.queryPlan(), box, 10));
            assertEquals(Iql.Code.SYNTAX, bounds.code());
            write("box", box, "Erwartete Diagnose: `SYNTAX`. Beide x-Grenzen sind gleich.");
            String invalid = "SELECT Name FROM Gebaeude WHERE Baujahr = 1910;";
            var error = assertThrows(Iql.QueryException.class, () -> Iql.compile(store.queryPlan(), invalid, 10));
            assertEquals(Iql.Code.SYNTAX, error.code());
            write("fehler", invalid, "Erwartete Diagnose: `SYNTAX`. Gleichheit wird mit `==` geprüft.");
        }
    }

    // Use the same compiled catalogue for the illustration and for the queries.
    private void exportDiagramData(DuckDbStore store) throws Exception {
        String output = System.getProperty("iql.examples");
        if (output == null) return;
        var model = new JsonObject();
        var queries = new ArrayList<>(List.of("SHOW CLASSES", "SHOW STRUCTURES", "SHOW ASSOCIATIONS"));
        for (int q = 0; q < queries.size(); q++) {
            String query = queries.get(q);
            var records = new JsonArray();
            try (var rows = store.query(query, QueryOptions.defaults(), RUN)) {
                while (rows.next()) {
                    var record = new JsonObject();
                    for (int i = 0; i < rows.columns().size(); i++) {
                        record.addProperty(rows.columns().get(i).label(), rows.getString(i));
                    }
                    records.add(record);
                    if (query.startsWith("SHOW ")) {
                        queries.add("DESCRIBE " + record.get("qualified_name").getAsString());
                    }
                }
            }
            model.add(query.replaceFirst("^DESCRIBE .*\\.", "DESCRIBE "), records);
        }
        Files.writeString(Path.of(output, "quartier.json"), model.toString());
    }

    private void example(DuckDbStore store, String id, String query, String... expected) throws Exception {
        String statement = query + ";";
        String table = verify(store, statement, expected);
        assertEquals(table, verify(store, query, expected), id);
        write(id, statement, table);
    }

    private String verify(DuckDbStore store, String query, String[] expected) throws Exception {
        try (var rows = store.query(query, QueryOptions.defaults(), RUN)) {
            var actual = new ArrayList<String>();
            while (rows.next()) {
                var cells = new ArrayList<String>();
                for (int i = 0; i < rows.columns().size(); i++) {
                    String value = rows.getString(i);
                    cells.add(value == null ? "NULL" : value);
                }
                actual.add(String.join("|", cells));
            }
            assertEquals(List.of(expected), actual, query);
            var header = rows.columns().stream().map(QueryCursor.Column::label).toList();
            String widths = header.size() == 1 ? "1" : header.stream().map(label -> Integer.toString(Math.max(11, label.length() + 2)))
                    .collect(java.util.stream.Collectors.joining(","));
            return "[cols=\"" + widths + "\",options=\"header\"]\n|===\n|" + String.join("|", header)
                    + "\n|" + String.join("\n|", expected) + "\n|===";
        }
    }

    private void write(String id, String query, String result) throws Exception {
        assertTrue(query.endsWith(";"), id);
        String output = System.getProperty("iql.examples");
        if (output != null) {
            Files.writeString(Path.of(output, id + ".adoc"),
                    "[source,sql]\n----\n" + query + "\n----\n\n" + result + "\n");
        }
    }
}
