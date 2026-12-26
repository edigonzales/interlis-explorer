package guru.interlis.explorer;

import com.google.gson.GsonBuilder;
import guru.interlis.execution.CancellationToken;
import guru.interlis.explorer.host.ExplorerSession;
import guru.interlis.repository.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Produce the JVM side of the browser differential test from real imported deliveries. */
@EnabledIfSystemProperty(named="iql.parity", matches=".+")
class IqlParityTest {
    @TempDir Path temp;
    private static final Path ROOT = Path.of("..");
    private static final Path REF = ROOT.resolve("testdata/reference/iox");
    private static final Path DEMO = ROOT.resolve("tools/opfs-probe/shell/examples");
    private static final CancellationToken RUN = CancellationToken.none();

    private static Object source(Optional<ExplorerQueries.Occurrence> ref) {
        return ref.map(r -> Map.of("id", Long.toString(r.sourcePosition()), "path", r.valuePath())).orElse(null);
    }

    private static Object cell(QueryCursor c, int i) throws Exception {
        var result = new LinkedHashMap<String,Object>();
        var geometry = c.geometry(i);
        String value = c.getString(i);
        if (geometry.isPresent()) {
            var g = geometry.get();
            var meta = new LinkedHashMap<String,Object>();
            meta.put("crs", g.crs().orElse(null));
            meta.put("error", g.projectionError().orElse(null));
            result.put("geometry", meta);
            var bytes = (byte[]) c.getObject(i);
            value = bytes == null ? null : HexFormat.of().formatHex(bytes);
        } else if (value != null && c.columns().get(i).kind() == QueryCursor.Kind.NUMBER) {
            value = new BigDecimal(value).stripTrailingZeros().toPlainString();
        }
        result.put("value", value);
        result.put("state", c.state(i).name());
        result.put("source", source(c.occurrence(i)));
        return result;
    }

    private static Object query(ExplorerSession session, String text) throws Exception {
        return query(session, text, Map.of());
    }

    private static Object query(ExplorerSession session, String text, Map<String, ?> parameters) throws Exception {
        try (var c = session.store().query(text, QueryOptions.defaults().withParameters(parameters), RUN)) {
            var labels = c.columns().stream().map(col -> Map.of("name",col.label(),"type",col.kind().name())).toList();
            var rows = new ArrayList<Object>();
            while (c.next()) {
                var row = new LinkedHashMap<String,Object>();
                row.put("number", rows.size()+1);
                row.put("source",source(c.occurrence()));
                var values = new ArrayList<Object>();
                for (int i=0; i<labels.size(); i++) values.add(cell(c,i));
                row.put("values",values);
                rows.add(row);
            }
            return Map.of("labels",labels,"count",rows.size(),"rows",rows);
        }
    }

    private void compare(Path dir, String name, String file, String type, String... queries) throws Exception {
        var ili = dir.resolve(name+".ili");
        var xtf = dir.resolve(file+".xtf");
        try (var repositories = HostRepositories.createObserved(temp, RepositoryCacheConfiguration.defaults(temp), ignored -> {});
             var session = ExplorerSession.open(xtf,List.of(ili),repositories,
                     new RepositoryConfig(List.of(),FetchPolicy.defaults()),false,RUN)) {
            var cases = new ArrayList<Object>();
            var statements = new ArrayList<>(List.of("SHOW MODELS","SHOW TOPICS","SHOW CLASSES WITH COUNTS",
                    "SHOW STRUCTURES","SHOW ASSOCIATIONS","SHOW VIEWS","SHOW DOMAINS","DESCRIBE "+type,
                    "SHOW RELATIONSHIPS "+type,"PROFILE "+type,"SELECT * FROM "+type,
                    "SELECT TID(t), BID(t), OID(t), CLASSNAME(t) FROM "+type+" t",
                    "SELECT c->name FROM (SHOW CLASSES) AS c WHERE c->transferable ORDER BY c->name"));
            statements.addAll(List.of(queries));
            for (String text : statements) {
                try { cases.add(Map.of("text",text,"result",query(session,text))); }
                catch (Exception error) { throw new AssertionError(file+" / "+text,error); }
            }
            var invalid = new ArrayList<>(List.of("SELECT xyz FROM "+type,"SELECT * FROM NoSuchType","SELECT FROM",
                    "SELECT * FROM "+type+" WHERE TID(THIS) == 'x'"));
            if (file.equals("structures-and-link")) {
                invalid.add("SELECT /* 🏠 */ titEL FROM Parent");
                invalid.add("SELECT e->details->label, e->count FROM Item e /* keep */");
                invalid.add("SELECT title, COUNT(*) AS n FROM Parent WHERE DEFINED(title) !! rows\nORDER BY n;");
            }
            for (String text : invalid) {
                var e = assertThrows(Iql.QueryException.class, () -> query(session,text));
                if (invalid.indexOf(text) >= 4) assertFalse(e.corrections().isEmpty());
                cases.add(Map.of("text",text,"corrections",e.corrections(),"error",e.code()+" ["+e.start()+", "+e.end()+") "+e.getMessage()));
            }
            if (file.equals("geometry")) {
                String text = "SELECT LENGTH(trace) FROM Item";
                var error = assertThrows(Iql.QueryException.class, () -> query(session,text));
                assertEquals(Iql.Code.SPATIAL,error.code());
                cases.add(Map.of("text",text,"corrections",error.corrections(),"error",error.code()+" ["+error.start()+", "+error.end()+") "+error.getMessage()));
            }
            for (String text : List.of("SEL","SELECT * FROM ","SELECT t->| FROM "+type+" t","DESCRIBE ",
                    "SELECT * FROM "+type+" WHERE ","SHOW ","SELECT * FROM "+type+" !! ä🙂")) {
                int pos = text.contains("|") ? text.indexOf('|') : text.length();
                var input = text.replace("|","");
                var items = Iql.complete(session.plan(),input,pos).stream()
                        .map(c -> new String[]{c.text(),c.description(),""+c.start(),""+c.end()}).toList();
                cases.add(Map.of("text",input,"caret",pos,"items",items));
            }
            if (file.equals("temporal")) {
                var text = "SELECT required FROM Item WHERE flag == :yes AND required == :name AND amount == :n"
                        + " AND clock == :time AND stamp == :stamp AND DATE(stamp) == :day";
                var stamp = java.time.LocalDateTime.parse("1960-01-02T11:22:33.456");
                var bindings = Map.of("yes", true, "name", "yes", "n", new BigDecimal("-1.250"),
                        "time", stamp.toLocalTime(), "stamp", stamp, "day", stamp.toLocalDate());
                var wire = Map.of("yes", true, "name", "yes", "n", typed("decimal", bindings.get("n")),
                        "time", typed("time", stamp.toLocalTime()), "stamp", typed("datetime", stamp),
                        "day", typed("date", stamp.toLocalDate()));
                cases.add(Map.of("text", text, "bindings", wire, "result", query(session, text, bindings)));
            }
            if (file.equals("Veloverleih")) {
                var text = "SELECT Station FROM Fahrt WHERE Veloart == :kind";
                cases.add(Map.of("text", text, "bindings", Map.of("kind", typed("enumeration", "Elektrovelo")),
                        "result", query(session, text, Map.of("kind", new Iql.EnumValue("Elektrovelo")))));
            }
            for (var text : List.of("SELECT * FROM " + type + "; !! ä🙂", "SELECT \";\"", "SELECT * FROM ")) {
                var tokens = new ArrayList<String[]>();
                tokens.add(new String[]{Boolean.toString(IqlBrowser.terminated(text))});
                for (var token : Iql.highlights(text)) {
                    tokens.add(new String[]{token.kind().name(), "" + token.start(), "" + token.end()});
                }
                cases.add(Map.of("text", text, "caret", -2, "items", tokens));
            }
            var payload = Map.of("model", name, "ili", Files.readString(ili), "xtf", Files.readString(xtf), "cases", cases);
            var out = Files.createDirectories(Path.of(System.getProperty("iql.parity")));
            Files.writeString(out.resolve(file+".json"), new GsonBuilder().serializeNulls().create().toJson(payload));
        }
    }

    private static Map<String, String> typed(String type, Object value) {
        return Map.of("type", type, "value", value.toString());
    }

    @Test void largeResult() throws Exception {
        var rows = new StringBuilder();
        for (int i = 1; i <= 1025; i++) {
            rows.append("<Item i:tid='i").append(i).append("'><required>yes</required><count>")
                    .append(i % 5).append("</count></Item>");
        }
        variant("large", Files.readString(IqlTest.fixture("Reference24.ili")),
                Files.readString(IqlTest.fixture("simple.xtf")).replaceFirst("<Item .*?</Item>", rows.toString()),
                "SELECT COUNT(DISTINCT count) FROM Item", "SELECT count FROM Item ORDER BY count DESC");
    }

    @Test void relations() throws Exception {
        compare(REF.resolve("ili24"),"RelationsDemo","relations-demo","Item",
                "SELECT title, details->owner, details->owner->title, STATE(details->owner) FROM Item",
                "SELECT * FROM Review","SELECT * FROM Link",
                "SELECT i->title, i->parent->title FROM Item i WHERE DEFINED(i->parent)",
                "SELECT COUNT(*), COUNT_IF(DEFINED(title)) FROM Item",
                "SELECT INTERLIS.myClass(THIS), INTERLIS.isOfClass(THIS, >Item) FROM Item",
                "SELECT t IS OF ONLY Item FROM Item t",
                "SELECT INTERLIS.trim(title), INTERLIS.len(title) FROM Item",
                "SELECT title FROM Item WHERE CONTAINS(title, \"Item\") AND STARTS_WITH(title, \"I\")",
                "SELECT title FROM Item WHERE IS_DUPLICATE(title)",
                "SELECT DISTINCT title FROM Item ORDER BY title");
    }
    @Test void legacy() throws Exception {
        compare(REF.resolve("ili23"),"Reference23","identity","Item",
                "SELECT code, parent, TID(parent) FROM Item",
                "SELECT i->code, d->description, pos FROM Item i LEFT EXPAND i->details AS d AT pos",
                "SELECT ELEMENT_COUNT(details), INTERLIS.elementCount(details) FROM Item",
                "SELECT INTERLIS.objectCount(children) FROM Parent");
    }
    @Test void structures() throws Exception {
        compare(REF.resolve("ili24"),"Reference24","structures-and-link","Item",
                "SELECT note FROM Link","SELECT d->label, pos FROM Item i EXPAND i->details AS d AT pos",
                "SELECT EXISTS(details WHERE label == \"first\"), ALL(details WHERE DEFINED(label)) FROM Item",
                "SELECT INTERLIS.isSubClass(>Item, >Item) FROM Item");
    }
    @Test void invalid() throws Exception {
        compare(REF.resolve("ili24"),"Reference24","invalid-data","Item","SELECT STATE(required), STATE(count) FROM Item");
    }
    @Test void geometry() throws Exception {
        compare(REF.resolve("ili24"),"Reference24","geometry","Item","SELECT points, trace, traces, shape, shapes FROM Item");
    }
    @Test void trees() throws Exception {
        compare(DEMO,"Baumkataster","Baumkataster","Baum",
                "SELECT Standort, Baumart, Pflanzjahr FROM Baum ORDER BY Pflanzjahr",
                "SELECT Standort, Pflanzjahr FROM Baum WHERE Baumart == \"Linde\" ORDER BY Standort",
                "SELECT Baumart, AVG(Pflanzjahr) AS Mittel FROM Baum GROUP BY ALL ORDER BY Baumart",
                "SELECT Standort FROM Baum WHERE Pflanzjahr < 1800","SELECT * FROM Baum LIMIT 21",
                "SELECT * FROM Baum LIMIT 20","SELECT * FROM Baum LIMIT 1",
                "USING Baumkataster.Daten SELECT * FROM ONLY Baum");
    }
    @Test void library() throws Exception {
        compare(DEMO,"Bibliothek","Bibliothek","Buch","SELECT b->Titel, b->ausgeliehenAn->Vorname FROM Buch b",
                "SELECT l->Vorname, ELEMENT_COUNT(l->buecher) AS Anzahl FROM Leser l");
    }
    @Test void schools() throws Exception {
        compare(DEMO,"Schulen","Schulen","Schule","SELECT Schulname, Kinder FROM Schule ORDER BY Kinder DESC",
                "SELECT s->Schulname, s->gemeindeRef->Ortsname FROM Schule s");
    }
    @Test void buildings() throws Exception {
        compare(DEMO,"Wohnen","Wohnen","Haus","SELECT h->Adresse, ELEMENT_COUNT(h->Wohnungen) AS Anzahl FROM Haus h",
                "SELECT h->Adresse, w->Zimmer FROM Haus h EXPAND h->Wohnungen AS w",
                "SELECT ELEMENT_SUM(Wohnungen->Zimmer), ELEMENT_MIN(Wohnungen->Zimmer), ELEMENT_MAX(Wohnungen->Zimmer), ELEMENT_AVG(Wohnungen->Zimmer) FROM Haus",
                "SELECT ELEMENT_COUNT(Wohnungen[Zimmer > 2]) FROM Haus");
    }
    @Test void bikes() throws Exception {
        compare(DEMO,"Veloverleih","Veloverleih","Fahrt","SHOW ENUM Fahrt->Veloart",
                "SELECT Station, COUNT(*) AS Anzahl FROM Fahrt GROUP BY ALL ORDER BY Anzahl DESC",
                "SELECT Station, AVG(Minuten) AS Mittelwert FROM Fahrt GROUP BY ALL ORDER BY Station",
                "SELECT Fahrtag, Station, CONVERT_UNIT(Strecke, Veloverleih.km) AS Kilometer FROM Fahrt WHERE Veloart == #Elektrovelo ORDER BY Fahrtag",
                "SELECT YEAR(Fahrtag), MONTH(Fahrtag), DAY(Fahrtag) FROM Fahrt",
                "SELECT MIN(Minuten), MAX(Minuten), SUM(Minuten), AVG(Minuten) FROM Fahrt",
                "SELECT ROUND(Minuten / 3, 2), ABS(Minuten - 20), COALESCE(Minuten, 0) FROM Fahrt",
                "SELECT Station, COUNT(*) AS n FROM Fahrt GROUP BY Station HAVING n > 1 ORDER BY n DESC");
    }
    @Test void parcels() throws Exception {
        compare(DEMO,"Grundstuecke","Grundstuecke","Parzelle","SELECT Nummer, Mittelpunkt FROM Parzelle",
                "SELECT Nummer FROM Parzelle WHERE INTERSECTS(Mittelpunkt, BOX(2605900,1227400,2606200,1227600))",
                "SELECT GEOMETRY(Mittelpunkt), DISTANCE(Mittelpunkt, POINT(2606000,1227500)) FROM Parzelle",
                "SELECT Nummer FROM Parzelle WHERE WITHIN_DISTANCE(Mittelpunkt, POINT(2606000,1227500), 300)");
    }

    private void variant(String file, String model, String data, String... queries) throws Exception {
        Files.writeString(temp.resolve("Reference24.ili"),model);
        Files.writeString(temp.resolve(file+".xtf"),data);
        compare(temp,"Reference24",file,"Item",queries);
    }

    @Test void views() throws Exception {
        var model = Files.readString(IqlTest.fixture("Reference24.ili")).replace("  END Data;", """
                CLASS Special EXTENDS Item = extra : TEXT; END Special;
                VIEW Linked PROJECTION OF i~Item;
                  WHERE DEFINED(i->parent->title);
                  = ALL OF i; ownerName := i->parent->title;
                END Linked;
                END Data;""");
        var xml = Files.readString(IqlTest.fixture("structures-and-link.xtf"))
                .replace("<Item i:tid=", "<Item i:tid='missing'/><Special i:tid=").replace("</Item>", "</Special>");
        variant("views",model,xml,"SELECT * FROM Linked","SELECT TID(THIS) FROM ONLY Item",
                "SELECT ownerName FROM Linked LIMIT 1","SELECT d->label FROM Linked l EXPAND l->details AS d",
                "SELECT CLASSNAME(i) FROM Item i WHERE i IS OF Special");
    }

    @Test void enumeration() throws Exception {
        var model = Files.readString(IqlTest.fixture("Reference24.ili"))
                .replace("P = COORD","Cover = (road(main,side(north,south)),park) ORDERED; Tree = ALL OF Cover; P = COORD")
                .replace("required :", "cover : Cover; node : Tree; required :");
        var xml = Files.readString(IqlTest.fixture("simple.xtf")).replace("</Data>", """
                <Item i:tid="a"><cover>road.side.south</cover><node>road.side</node></Item>
                <Item i:tid="b"><cover>park</cover><node>road</node></Item>
                <Item i:tid="c"><cover>road.unknown</cover></Item>
                </Data>""");
        variant("enums",model,xml,"SHOW ENUM Item->cover",
                "SELECT ENUM_ROOT(cover), ENUM_PARENT(cover), ENUM_DEPTH(cover), ENUM_ORDER(cover) FROM Item",
                "SELECT ENUM_NAME(cover), ENUM_LEVEL(cover,1) FROM Item",
                "SELECT TID(THIS) FROM Item WHERE INTERLIS.inEnumRange(cover, #road.main, node)",
                "SELECT COUNT(*) FROM Item WHERE INTERLIS.isEnumSubVal(cover, #road) IS UNKNOWN",
                "SELECT cover FROM Item WHERE cover IN #road ORDER BY ENUM_ORDER(cover)");
    }

    @Test void temporal() throws Exception {
        var model = Files.readString(IqlTest.fixture("Reference24.ili")).replace("END Item;",
                "clock : TIMEOFDAY; stamp : DATETIME; amount : -100.000..100.000; flag : BOOLEAN; END Item;");
        var xml = Files.readString(IqlTest.fixture("simple.xtf")).replace("</Item>", """
                <clock>11:22:33.456</clock><stamp>1960-01-02T11:22:33.456</stamp>
                <amount>-1.250</amount><flag>true</flag></Item>
                <Item i:tid="t"><required>é</required><clock>00:00:00.000</clock>
                <stamp>2024-02-29T00:00:00.000</stamp><amount>0.000</amount><flag>false</flag></Item>
                <Item i:tid="r"><required>abc</required><clock>10:20:00.100</clock>
                <stamp>2024-02-29T11:11:00.100</stamp><amount>0.001</amount></Item>""");
        variant("temporal",model,xml,"SELECT clock, stamp, DATE(stamp), YEAR(stamp), DAY(stamp) FROM Item",
                "SELECT MIN(clock), MAX(stamp), MIN(amount), SUM(amount), AVG(amount) FROM Item",
                "SELECT INTERLIS.lenM(required), INTERLIS.trimM(required) FROM Item",
                "SELECT CASE WHEN flag THEN count ELSE 0 END AS n FROM Item",
                "SELECT COUNT(*) FROM Item WHERE flag AND amount BETWEEN -2 AND 1");
    }

    @Test void spatial() throws Exception {
        var model = Files.readString(IqlTest.fixture("Reference24.ili")).replace("    P = ", "    !!@CRS=EPSG:2056\n    P = ");
        variant("metric",model,Files.readString(IqlTest.fixture("geometry.xtf")).replace("<g:r>1.00</g:r>",""),
                "SELECT COUNT(*) FROM Item i WHERE EXISTS(FROM Item j WHERE WITHIN(j->traces, i->shape))",
                "SELECT AREA(shape), LENGTH(trace), GEOMETRY(trace) FROM Item",
                "SELECT WITHIN(shape, BOX(0,0,99,99)), DISJOINT(trace,shape) FROM Item",
                "SELECT AREA(shapes), LENGTH(traces) FROM Item");
    }
}
