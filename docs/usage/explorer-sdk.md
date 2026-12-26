# INTERLIS Object Explorer in Java verwenden

Im Gradle-Build dieses Projekts verwendet eine Anwendung Java 25 und
direkte Abhängigkeiten auf die eingesetzten Module. Auf dem Modulpfad
heisst der Explorer `guru.interlis.explorer`. Für DuckDB JDBC ist die JVM-Option
`--enable-native-access=duckdb.jdbc` vorgesehen. Das Modul lässt sich
mit `./gradlew :interlis-explorer:jar` lokal bauen. Die Anwendung stellt
die Laufzeitabhängigkeiten bereit.

## Maven-Snapshot mit Gradle einbinden

Das [SDK auf SOGEO](https://jars.sogeo.services/snapshots/guru/interlis/interlis-explorer/0.1.0-SNAPSHOT/maven-metadata.xml)
ist mit folgender Gradle-Konfiguration verfügbar.

```groovy
repositories {
    maven {
        url = uri('https://jars.sogeo.services/snapshots/')
        content { includeGroup 'guru.interlis' }
    }
    mavenCentral()
}
dependencies {
    implementation 'guru.interlis:interlis-explorer:0.1.0-SNAPSHOT'
}
```

Für eine modulare Anwendung genügt `requires guru.interlis.explorer;`
für den Store und die Sitzung. Das bisherige Host-Paket ist im SDK enthalten.
Bei einem lokalen Checkout ersetzt `--include-build ../interlis-explorer`
das publizierte SDK im Gradle-Aufruf.

## Lokale Lieferung öffnen

Das Paket `guru.interlis.explorer.host` bietet denselben
Importschritt wie Swing ohne Desktop. Die Modellnamen kommen aus dem
Transferheader. Dieses Beispiel verwendet das
XTF-2.3-FULL-Fixture-Paar C: [Reference23.ili](../../testdata/reference/iox/ili23/Reference23.ili)
und [identity.xtf](../../testdata/reference/iox/ili23/identity.xtf).
Die Typen stammen aus `guru.interlis.explorer.host`, `guru.interlis.repository`,
`guru.interlis.model`, `guru.interlis.execution`, `java.nio.file` und `java.util`.

```java
var fixtures = Path.of("testdata/reference/iox/ili23").toAbsolutePath();
var localOnly = new RepositoryConfig(
    List.of(ModelSourceLocations.parse(".", fixtures)), FetchPolicy.defaults());
try (var repositories = HostRepositories.createObserved(fixtures,
         RepositoryCacheConfiguration.defaults(Path.of(System.getProperty("user.home"))), ignored -> {});
     var session = ExplorerSession.openWithModelSources(fixtures.resolve("identity.xtf"),
         List.of(), repositories, localOnly,
         false, CancellationToken.none())) {
    var type = QualifiedName.of("Reference23", "Records", "Item");
    System.out.println(session.store().objects(type, 10).size()); // 2
}
```

Der einzige Modell-Suchort in diesem Beispiel ist der Ordner der Transferdatei.
Die Beispieldateien benötigen kein Repository im Netzwerk. `false` schaltet die Installation
von DuckDB Spatial aus. Der Host erkennt XTF 2.3 und 2.4 im Header,
kompiliert die Modelle und importiert in `INSPECT`. `session.plan()`
liefert den unveränderlichen Plan. `session.store()` ist geliehen und
schreibgeschützt. Schliesse Cursor vor der Sitzung; diese schliesst den
Store und löscht dessen temporäres Verzeichnis. Die Repository-Dienste
werden nur beim Öffnen verwendet und separat vom Aufrufer geschlossen.
`openWithModelSources` durchsucht Ordner mit oder ohne Modellindex und
Repository-URLs in der angegebenen Reihenfolge. Ein lokaler Ordner ohne
Index wird nicht rekursiv durchsucht. Explizite ILI-Dateien in der zweiten
Liste sind Compilerwurzeln. Die bisherigen `open`-Überladungen behalten ihre
separate Verzeichnis- und Repository-Suche. Fehler
bei der Beschaffung, Kompilierung oder Transferplanung eines Modells werden
als `ExplorerSession.ModelFailure` (ein `IOException`-Untertyp) gemeldet.

## Import

Für einen selbst verwalteten Store genügen `interlis-explorer`,
`interlis-transfer`, `interlis-model` und `interlis-xtf`.
Aus einem [kompilierten Schema](https://github.com/edigonzales/interlis-compiler/blob/02e97268609e8bd60805c099f2a22d6bd12e1de2/docs/usage/sdk.md#compiler) erhältst du den Plan mit
`TransferPlanner.plan(schema, TransferPlanner.Names.DECLARED)`. Verwende bei
`TransferPlanningResult.Ready` dessen `plan()`. Behandle bei
`Unsupported` die gemeldeten Features vor dem Öffnen. Ein vorhandener
Transferplan genügt dem Explorer. Die Beispiele setzen `TransferPlan plan`,
`Path file`, `Path xtf` und `CancellationToken cancellation` voraus.

```java
try (var store = DuckDbStore.open(file, plan);
     var input = Files.newInputStream(xtf);
     var reader = new Xtf24Reader(plan, input)) {
    store.importTransfer(reader, cancellation, DuckDbStore.ImportMode.INSPECT);
}
```

Verwende für XTF 2.3 den Xtf23Reader. Der Aufruf ohne ImportMode ist
streng. INSPECT bewahrt auch dekodierbare Darstellungsfehler.
Der Aufrufer schliesst Reader und Streams. Ein schreibender Store muss vor
dem schreibgeschützten Öffnen geschlossen sein. `openWithSpatial` kann
die signierte DuckDB-Erweiterung installieren. `open` versucht nur,
eine vorhandene Erweiterung zu laden.

## Typisierte Abfragen

Das folgende Beispiel verwendet [Reference24](../../testdata/reference/iox/ili24/Reference24.ili).
Die benannten Parameter werden als Literale gebunden. Für eine Abfrage
ohne eigene Grenzen verwende `QueryOptions.defaults()`.

```java
var options = new QueryOptions(50_000, 30, Map.of("minimum", new BigDecimal("5")));
try (var store = DuckDbStore.openReadOnly(file, plan);
     var result = store.query("""
             SELECT TID(i) AS id, i->count
             FROM Item i WHERE i->count > :minimum
             ORDER BY i->count;
             """, options, cancellation)) {
    var columns = result.columns();
    while (result.next()) {
        String id = result.getString(0);
        BigDecimal count = result.getDecimal(1);
        var original = result.sourceValue(1);
        var location = result.occurrence(1);
        System.out.println(id + " " + count + " " + location);
    }
    if (result.truncated()) throw new IllegalStateException("Row limit exceeded");
}
```

- Spaltenindizes beginnen bei 0. `columns()` liefert Label, Art und
  gegebenenfalls den Modelltyp mit seiner Einheit. Die Liste ist unveränderlich.
  Berechnete Zählungen und räumliche Messwerte haben die Art `NUMBER`
  ohne Modellattribut. Für `AREA` gilt m², für `LENGTH` und `DISTANCE` gilt m.
  `STATE(path)` liefert den Zustandsnamen als `TEXT`.
  `getObject` gibt je nach Projektion String, BigDecimal, Boolean, LocalDate,
  LocalTime, LocalDateTime, eigene WKB-Bytes oder einen TransferValue zurück. `getString` liefert den
  vollständigen Text einer skalaren Projektion. Für komplexe Werte gibt es
  eine Textzusammenfassung und `sourceValue` für das Original.
  Für die reguläre Ausgabe skalarer Werte und nativer Geometrien genügt
  deren Projektion. `sourceValue(i)` liest die Felder des zugehörigen
  Objekts bei Bedarf über eine separate schreibgeschützte Verbindung.
  Innerhalb einer Ergebniszeile werden diese Felder je Quellobjekt einmal
  geladen. Bei komplexen Werten, die `getObject` als `TransferValue`
  zurückgibt, löst auch dieser Zugriff das Nachladen aus.
- `state(i)` trennt VALUE, NULL, MISSING, UNDEFINED, UNKNOWN, INVALID,
  UNRESOLVED, INCOMPATIBLE und PROJECTION_ERROR. SQL-NULL ergibt bei
  skalaren Gettern Java-null. Ein nicht aufgelöster Schlüssel kann weiterhin
  lesbar sein. `geometry(i)` liefert bei einer nativen Geometrieprojektion
  den Pfad, CRS und gegebenenfalls die Projektionsdiagnose.
- `occurrence()` beschreibt das eindeutige Inspektionsziel einer Zeile.
  `occurrence(i)` beschreibt das konkrete Feld, auch an einem anderen
  Objekt. Bei Gruppen, DISTINCT oder berechneten Werten kann die Herkunft
  fehlen. Der Store bleibt bis zum Schliessen des Cursors offen.
  Zum Aktualisieren einer kompatiblen Datenbank mit Projektionsversion 2
  einmal `DuckDbStore.open(file, plan)` aufrufen und den Store schliessen,
  bevor `openReadOnly` verwendet wird. Der Neuaufbau kann bei grossen
  Beständen Zeit und zusätzlichen Speicherplatz beanspruchen.
- Der erste Optionswert begrenzt die Zeilenzahl, der zweite die Sekunden
  pro JDBC-Anweisung, einschliesslich separater Raumprüfungen. 0 Sekunden
  deaktiviert den JDBC-Timeout. Standard sind 2’147’483’647 Zeilen und
  60 Sekunden. `truncated()` meldet nach dem letzten next ein zusätzliches
  Ergebnis jenseits der Hostgrenze. Ein IQL-LIMIT gehört zur Abfrage.
  DuckDB kann das Ergebnis vor der ersten Zeile materialisieren. Begrenze
  grosse Resultate insbesondere bei umfangreichen Geometrien.
- `getTime(i)` und `getDateTime(i)` lesen TIME und DATETIME ohne
  Zeitzonenumrechnung. SQL-NULL ergibt Java-null. Ungültige Zeitwerte haben
  den Zustand INVALID. `sourceValue(i)` liefert das ursprüngliche Lexem
  als Transferwert. Zeitparameter unterstützen Millisekunden.
- Bei Projektionsviews bleibt `occurrence()` mit dem Basisobjekt verbunden.
  `occurrence(i)` zeigt bei einem direkt gelesenen Feld auf das tatsächliche
  Vorkommen, auch für eine umbenannte Spalte, einen LIST-Index oder ein
  Linkattribut aus VIA. Berechnungen wie COALESCE haben keine Zellherkunft.
- Parameterwerte sind String, Boolean, LocalDate, LocalTime, LocalDateTime, BigDecimal, BigInteger,
  Byte, Short, Integer, Long oder `new Iql.EnumValue("active.today")`.
  Schlüssel tragen keinen Doppelpunkt. Fehlende, unbenutzte und nicht
  unterstützte Parameter führen zu Diagnosen.
- `Iql.QueryException` hat einen Code (SYNTAX, BINDING, PARAMETER, PRECISION,
  SPATIAL oder LIMIT) und die halboffenen UTF-16-Offsets start und end.
  Der Token wird auch während der JDBC-Ausführung abgefragt und muss
  threadsicher lesbar sein. Abbruch führt zu `OperationCancelledException`.
  Technische JDBC-Fehler bleiben `SQLException`. Verwende einen Store und
  einen Cursor jeweils von einem Aufrufer aus.

## Herkunft der Abfrageergebnisse

Die [Sprachreferenz](../iql/herkunft.adoc) erläutert die Rückverfolgung
am Quartier. Für `QueryCursor` gelten die folgenden Regeln. Zeile und Zelle
sind unabhängig. Bei eingebetteten Werten bezeichnet `valuePath()` den
Pfad im konkreten Objekt der Lieferung.

| Abfrage | Zeile mit `occurrence()` | Zelle mit `occurrence(i)` |
|---|---|---|
| Direkter Objektpfad | Ausgangsobjekt | Tatsächlich gelesenes Feld, auch am Ziel einer Rolle |
| `EXPAND` mit Treffer | Ausgewähltes Vorkommen | Vorkommen des jeweiligen Pfads |
| `LEFT EXPAND` ohne Treffer | Ausgangsobjekt | Herkunft der vorhandenen Felder bleibt erhalten. Für das fehlende Element gibt es keine Quelle. |
| Gruppierung oder `DISTINCT` | Keine einzelne Quelle | Keine einzelne Quelle |
| Modellkatalog | Keine Quelle in der Lieferung | Keine Quelle in der Lieferung |

Bei einer direkten Abfrage einer Assoziation lässt sich die Zeile selbst
nicht als Inspektionsziel verwenden. Prüfe die Zellen einzeln. Mehrere
Links zum selben Ziel bleiben über ihre Vorkommen unterscheidbar. Der
Elementfilter einer Liste ändert die ursprüngliche Position nicht.

Bei navigierbaren Abfragen behält ein Alias eines direkten Pfads dessen
Herkunft. Für eine Koordinatenachse liefert `sourceValue(i)` die gesamte
Originalkoordinate. Berechnete Skalare, Fallunterscheidungen und
Gruppenaggregate haben keine eigene Zellherkunft.

## Navigation, Prüfung und Export

```java
try (var store = DuckDbStore.openReadOnly(file, plan)) {
    var selected = store.objectAt(position).orElseThrow();
    var links = store.relationships(selected, 100);
    var inspection = new ObjectInspection(selected, plan, links);
    for (var entry : inspection.attributes()) {
        System.out.println(entry.label() + ": " + entry.value());
    }
    var context = store.objectContext(position).orElseThrow();
    var event = new TransferEvent.ObjectEvent(selected.object(),
            Optional.empty(), context.consistency());
    var report = LocalValidator.validateObject(validationPlan, context.basket(),
            event, ValidationOptions.defaults(), cancellation);
}
```

Hier stammt `long position` aus `occurrence().sourcePosition()` nach
Auflösen des Optional. `links.associations()` enthält die Links in
Transferreihenfolge, `links.limited()` meldet eine Begrenzung.
`links.targets()` enthält eindeutige Identitätstreffer.

`inspection.links()` liefert die einzelnen Linkvorkommen.
`inspection.linksLimited()` zeigt an, ob weitere Links fehlen.
Verwende `entry.hasChildren()` und `entry.children()` zum Aufklappen.
Die Kinder bleiben auch nach dem Schliessen des Stores lesbar.
`entry.slot()` liefert unter anderem den effektiven `RoleSlot`;
`entry.implicitParticipant()` liefert bei einer eingebetteten impliziten
Rolle den bereits geladenen Träger. `entry.value()` unterscheidet fehlende
Werte (`Optional.empty()`) von `Undefined` und `Malformed`.
Erst wenn der Benutzer einer Referenz folgt, lade die von
`entry.targetPosition()` gelieferte Position mit `store.objectAt(...)`.

Für eine Zellherkunft kannst du `inspection.pathTo(occurrence)` aufrufen
und den so gefundenen `Entry.path()` auswählen. Die `sourcePosition()` muss
zum gespeicherten Wert passen; bei einem Link ist dies die Position des
Links oder seines Trägers. Der [Explorer-Vertrag](../contracts/explorer.md#objektinspektion)
beschreibt die Pfade und die Auswahl eingebetteter Links.

Für die optionale [Validierung](https://github.com/edigonzales/interlis-validator/blob/main/docs/usage/sdk.md#validator) kommt der lokale
`validationPlan` aus demselben Transferplan. Der Host kann Basket und
Ereignis vor dem Schliessen erfassen und anschliessend unabhängig prüfen.

`store.encoding()` zeigt das XTF-Profil. `store.exportTransfer(output, cancellation)`
schreibt in dieser Kodierung in einen vom Aufrufer verwalteten Stream.
Für eine begrenzte Vorschau steht `new ExplorerQueries(store).execute(mode,
text, new ExplorerQueries.Cancellation())` zur Verfügung. Sie zeigt bis zu
1’000 Zeilen und kürzt Zellen nach bis zu 2’048 UTF-16-Codeeinheiten.
Ihr truncated-Flag betrifft allein die Zeilenzahl. Sie unterstützt IQL und
eine einzelne lesende native SQL-Abfrage.

Weitere Einzelheiten stehen im [Architekturvertrag](../contracts/explorer.md)
und der [IQL-Referenz](../iql/index.adoc).

## Korrekturen anbieten

`problem.corrections()` liefert bei einem `Iql.QueryException` null bis fünf
Alternativen. Zeige je Alternative `title()` an. Nach Auswahl durch den
Benutzer prüft der Host, dass die Textrevision noch übereinstimmt.
Die UTF-16-Offsets passen direkt zu Java-Strings.

```java
static String apply(String original, Iql.Correction selected) {
    var text = new StringBuilder(original);
    for (var edit : selected.edits().reversed()) {
        text.replace(edit.start(), edit.end(), edit.replacement());
    }
    return text.toString();
}
```

Alle Änderungen einer Alternative gehören zusammen. So kann IQL einen
Pfad in SELECT kürzen und zugleich EXPAND ergänzen. Kompiliere den neuen
Text mit denselben Parametern erneut. Es können weitere Fehler vorliegen.

## Hierarchie abfragen

Für `SELECT ENUM_LEVEL(art, :level), ENUM_DEPTH(art) FROM Item;` bindet
`QueryOptions.defaults().withParameters(Map.of("level", 2))` die zweite
Ebene. Lies den Pfad mit `getString(0)` und die Tiefe mit `getDecimal(1)`.
Beide können bei fehlendem Eingangswert null sein.

`ENUM_ORDER(art)` ergibt ebenfalls `QueryCursor.Kind.NUMBER`. Die Position
ist an den aktuellen Modellstand gebunden. `getDecimal` liefert null, wenn
das Modell dem übertragenen Pfad keine Position zuordnet. Für die Inspektion
des übertragenen Wertes kann die Abfrage zusätzlich `art` auswählen.

## Modellkontext

Übergib den Kontext im Abfragetext, beispielsweise
`USING Reference24.Data SELECT count FROM Item;`. Das gilt für
`Iql.compile`, `Iql.complete` und `store.query`. Der Kontext endet
mit der Anweisung und beeinflusst keine weitere Abfrage.

## Modellübersichten lesen

```java
try (var rows = store.query("SHOW MODELS;", QueryOptions.defaults(), cancellation)) {
    while (rows.next()) {
        String model = rows.getString(0);
        boolean root = rows.getBoolean(3);
        var classes = rows.getDecimal(5);
    }
}
```

Auch `Iql.compile` akzeptiert die Kataloganweisungen. Binde alle gelieferten
JDBC-Parameter. Katalogspalten sind TEXT, NUMBER oder BOOLEAN ohne
Transferwertquelle. Für nicht anwendbare Informationen gilt State.NULL.
Die Zeilengrenze von QueryOptions und die Kürzungsanzeige funktionieren
wie für SELECT.

Bei `DESCRIBE Grundstueck;` stehen Name, Art, Typanzeige und Kardinalität
in den Spalten 0 bis 3. Nutze für Entscheidungen über die Navigation die
typisierten Spalten von `SHOW RELATIONSHIPS Grundstueck;`, insbesondere
`getBoolean(6)` für multiple und `getBoolean(10)` für navigable.
`getBoolean(8)` für embedded kann bei Referenzattributen null sein.

Die Modellposition eines Aufzählungswerts kannst du direkt mit
`ENUM_ORDER` in einer Objektabfrage vergleichen. Für eine nicht wählbare
Kategorie liefert `getDecimal(5)` den Wert `null`.

```java
try (var rows = store.query("SHOW ENUM Bodenbedeckungsart;", QueryOptions.defaults(), cancellation)) {
    while (rows.next()) {
        String path = rows.getString(0);
        var depth = rows.getDecimal(1);
        boolean selectable = rows.getBoolean(4);
        var ordinal = rows.getDecimal(5);
    }
}
```

## IQL in Java verwenden

Parameter bleiben Java-Werte. Übergib Texte ohne IQL-Anführungszeichen,
Wahrheitswerte als Boolean, Aufzählungen als `Iql.EnumValue` und Zahlen
beispielsweise als BigDecimal. Die Einheit steht am Parameter im Ausdruck,
etwa `Flaechenmass > :minimum [Units.m2]`.

Ein direkt weitergereichter Attributalias behält sein Vorkommen. Bei
`Geometrie[1]` liefert `getDecimal(0)` die erste Achse, `sourceValue(0)`
die vollständige Originalkoordinate. Bei CASE, Division und weiteren
Berechnungen prüfst du den Ergebniswert auf NULL. Dazu gehören etwa
die Division durch null und eine unvollständig bekannte Menge bei
`INTERLIS.objectCount`.

Katalog- und Profilabfragen benutzen denselben Cursor. Das Hostlimit
begrenzt Ergebniszeilen nach der Auswertung. Katalogzeilen haben keine
inspizierbare Objektidentität. Das folgende Beispiel verwendet Reference24.

```java
try (var result = store.query("""
        SELECT name, missing_count, minimum, maximum
        FROM (PROFILE Item)
        WHERE missing_count > 0;
        """, QueryOptions.defaults(), cancellation)) {
    while (result.next()) {
        String attribute = result.getString(0);
        long missing = result.getDecimal(1).longValueExact();
        BigDecimal minimum = result.getDecimal(2); // nullable
        BigDecimal maximum = result.getDecimal(3);
        System.out.println(attribute + " " + missing + " " + minimum + " " + maximum);
    }
}
```
