# IQL-Handbuch bauen und pflegen

Die [deutsche Sprachreferenz](../iql/index.adoc) und die
[Praxisanleitung](../usage/iql.md) verwenden unterschiedliche Beispiele.
Die AsciiDoc-Dateien sind Quellen. Erst der Build setzt die geprüften Abfragen,
Ergebnistabellen, EBNF und Diagramme ein.

## Lokaler Build

Benötigt werden ein ausgecheckter Git-Branch, das JDK 25 im PATH, Python 3.9
oder neuer mit pip und das ausführbare JAR von [Thoth Biblios](https://github.com/edigonzales/thoth).
Getesteter Thoth-Stand ist `8412becc96d014b3d5a91c05727ad7677f93bedd`.
Bei benachbarten Checkouts zuerst Biblios mit der Java-17-Toolchain bauen.
Der Explorer verwendet anschliessend das JDK 25.

```sh
(cd ../thoth && ./gradlew :thoth-biblios:fatJar)
```

Für andere Pfade stehen `-PbibliosJar=/pfad/zum/biblios-all.jar` und
`-PiqlPython=/pfad/zu/python3` zur Verfügung. Gradle installiert die in
[requirements.txt](../iql/requirements.txt) mit Version und SHA-256 fixierte
Diagrammbibliothek lokal unter `build/iql/python`. Beim ersten Durchlauf
braucht pip Zugriff auf das Paket. Die normalen SDK-Tests brauchen weder
Biblios noch Python.

Für den vollständigen Handbuch-Build muss DuckDB Spatial zur Plattform und
zum JDBC-Treiber passen. Der [CI-Job](ci.md#iql-sprachhandbuch) verwendet
dafür dieselben beiden Befehle wie ein frischer lokaler Checkout mit
benachbartem Thoth-Build. Beide Befehle unter demselben Benutzer ausführen.

```sh
./gradlew :interlis-explorer:installIqlSpatial
./gradlew iqlDocs
```

Die erste Aufgabe startet [InstallIqlSpatial.java](../../tools/InstallIqlSpatial.java)
mit dem JDBC-Treiber des SDK. Sie installiert die Erweiterung bei Bedarf
über HTTPS und prüft sie mit `LOAD`. Fehler brechen den Schritt ab.
Die Installation ist nur bei der Einrichtung oder einem Versionswechsel
nötig. Alternativ in einer DuckDB-Sitzung derselben Version ausführen:

```sql
INSTALL spatial FROM 'https://extensions.duckdb.org';
LOAD spatial;
SELECT loaded, install_path FROM duckdb_extensions() WHERE extension_name = 'spatial';
```

Diese Befehle sind DuckDB-SQL. Der Explorer lädt die installierte Erweiterung
bei jeder neuen Sitzung. Ohne Spatial überspringt JUnit den räumlichen
Quartiertest. Der Handbuch-Build verlangt alle Beispiele und bricht ab,
wenn eines fehlt. Nach der Installation die Tests neu ausführen:

```sh
./gradlew :interlis-explorer:test --rerun --tests '*IqlHandbookTest' --tests '*IqlSpatialTest'
```

Der Build führt die SDK-Tests aus und bereitet unter `build/iql/book`
den [AsciiDoc-Master](../iql/index.adoc) und seine Kapitel vor.
Biblios liest im Modus `single_page` die lokale Arbeitskopie einschliesslich
unversionierter Dateien. Die Includes im Master bestimmen die Reihenfolge
für HTML und PDF. Die Seitenleiste entsteht aus den Überschriften.
Im Versionsverzeichnis unter `build/iql/site/iql/` stehen das gesamte
Handbuch in `index.html`, das PDF und die Beispieldaten. Der Build
veröffentlicht nichts.

## IQL-Version und Stand der Sprachreferenz

Die Aufgabe `iqlDocs` übernimmt die Gradle-Projektversion einschliesslich
eines allfälligen Zusatzes `-SNAPSHOT`. HTML und PDF verwenden dieselben
Revisionsangaben aus dem aufbereiteten AsciiDoc-Master.

Für den Stand der Sprachreferenz zählen die Dateien in `docs/iql/`,
die Quartierdaten in `testdata/reference/iox/quartier/` und
`IqlHandbookTest.java` mit den geprüften Abfragen und Ergebnissen.
Bei neuen oder lokal geänderten Dateien gilt deren jüngste Änderungszeit,
auch nach `git add`. Andernfalls gilt das Commitdatum des letzten Commits,
der eine dieser Quellen betrifft. Das gilt auch bei ausschliesslich lokalen
Löschungen, da gelöschte Dateien keine Änderungszeit mehr liefern.
Für die Ermittlung aus Git muss die entsprechende Historie verfügbar sein.
Das Datum bezieht sich auf die Zeitzone `Europe/Zurich`.

## Quartiermodell

Der Build fügt anstelle von `@model` die vollständige geprüfte Datei
`Quartier.ili` ein. Biblios hebt `[source,interlis]` mit Prism im HTML und
Rouge im PDF hervor. Für das UML-Diagramm exportiert der Handbuchtest den
Modellkatalog über `SHOW` und `DESCRIBE` nach `quartier.json`. Die Funktion
`quarter_diagram` in [tools/iql.py](../../tools/iql.py) setzt die beiden
Modellteile als SVG. Bei Strukturänderungen die Anordnung und die vereinfachten
Typangaben prüfen. Die Grafik benötigt keine externe Render-Software.

## Satz und Schriften

Das [PDF-Theme](../iql/pdf/iql-theme.yml) verwendet Source Serif 4
für den Lauftext, Source Sans 3 für Überschriften, Legenden und Fussnoten
sowie [DotMatrix Mono](https://www.1001fonts.com/dotmatrix-font.html) für Code. Die statischen TTF-Dateien und die zugehörigen
SIL-Open-Font-Lizenzen liegen unter [pdf/fonts](../iql/pdf/fonts/).
Eine systemweite Schriftinstallation ist nicht nötig.

## Sonderzeichen im Fliesstext

Bei IQL-Ausdrücken in einfachen Backticks kann AsciiDoc etwa `->` in einen
Pfeil umwandeln. Schütze solche Ausdrücke mit Pluszeichen innerhalb der
Backticks, etwa `` `+e->Haus+` ``. Der Build vergleicht den Inline-Code im
HTML mit dem Quelltext. Prüfe im PDF zusätzlich den Zeilenumbruch bei
Operatoren und langen Pfaden.

## Eine Regel ergänzen

1. Parser, Binder, [Explorer-Vertrag](../contracts/explorer.md) und Tests mit
   der bisherigen Sprachregel vergleichen. Bei Widersprüchen den kleinsten
   Beispielfall, Soll, Ist und Folgen festhalten und die Regel fachlich klären.
   Inkompatible Änderungen brauchen eine neue Sprachversion.
2. In [iql.ebnf](../iql/iql.ebnf) eine Produktion je Zeile schreiben.
   `@rule expansion` auf einer eigenen Zeile setzt Diagramm und Regeltext
   ein. Die vollständige Grammatik entsteht aus allen von `statement`
   erreichbaren Regeln. Die Lexik der vier speziellen Token steht in
   [Lexik und Datentypen](../iql/lexik.adoc).
3. Im [JUnit-Test](../../interlis-explorer/src/test/java/guru/interlis/explorer/IqlHandbookTest.java)
   die Abfrage und ihre unabhängig bestimmten Sollzeilen angeben.
   Übergib die Abfrage ohne Semikolon an `example`. Der Test prüft beide
   Schreibweisen und übernimmt die Variante mit Semikolon ins Handbuch.
   Gib bei Fehlerbeispielen das Semikolon direkt an und prüfe den
   Diagnosecode. Für die Herkunft Zeilen und
   Zellen separat prüfen. Die [Quartierdaten](../../testdata/reference/iox/quartier/)
   sind die gemeinsame Eingabe.
4. Den geprüften Fall mit einer einzelnen Zeile wie `@example links`
   einsetzen. Keine vollständigen Abfragen direkt in den Handbuchtext
   schreiben. Querverweise benutzen `xref:sammlungen[Sammlungen]` oder `xref:bsp-links[LEFT EXPAND]`.
   Ein neues Kapitel mit einer eindeutigen ID und einer Überschrift der
   Ebene 1 einmal per `include::name.adoc[]` im Master einfügen. [Modellübersicht](../iql/begriffe.adoc) und Funktionsindex
   ergänzen.
5. Zuerst `./gradlew :interlis-explorer:test --tests '*IqlHandbookTest'`,
   dann `./gradlew iqlDocs` ausführen. Lange Regeln, Umbrüche und
   Ergebnistabellen in beiden Ausgaben prüfen. Der Abgleich der deklarierten
   Funktionsnamen mit der EBNF ersetzt keine Parser- und Bindungstests.

## Sprachinventar für Reviews

Die Tabelle ordnet die Kapitel den Stellen zu, die das Verhalten bestimmen.
Die Funktionsliste und die vollständigen Produktionen stehen im Handbuch.
Der Test zum Wortschatz liest die Katalogbefehle, Wertfunktionen,
Gruppenaggregate und qualifizierten INTERLIS-Funktionen direkt aus dem SDK.

| Sprachbereich | Massgebliche Stellen im SDK | Was beim Abgleich zählt |
|---|---|---|
| [Lexik und Diagnosen](../iql/lexik.adoc) | IqlSyntax, IqlDiagnostics | Kommentare, Escape-Sequenzen, Grenzen und Fehlercodes |
| [Quellen und Projektion](../iql/abfrage.adoc) | IqlModel, IqlBinder, IqlView | USING, ONLY, Unterklassen, effektive Reihenfolge, Aliase |
| [Pfade](../iql/pfade.adoc) und [Rollen](../iql/rollen.adoc) | IqlModel, IqlPaths, IqlRelationships | Identität, PARENT, Link oder Teilnehmer, Rollenqualifikation |
| [Sammlungen und EXPAND](../iql/sammlungen.adoc) | IqlSyntax, IqlBinder, IqlSql | Vorkommen, Leerfall, Filter, Quantoren und Elementaggregate |
| [Ausdrücke](../iql/ausdruecke.adoc) und [Zustände](../iql/werte.adoc) | IqlScalars, IqlBinder | Präzedenz, UNKNOWN, NULL und Transferzustand |
| [Aufzählungen](../iql/enum.adoc), [Zahlen](../iql/zahlen.adoc) und [Zeiten](../iql/text.adoc) | IqlBuiltin, IqlConversion, IqlNumbers, IqlText | Hierarchie, Einheiten, Genauigkeit, Unicode und Kalender |
| [Gruppen und Reihenfolge](../iql/gruppen.adoc) | IqlKeys, IqlSql | DISTINCT, GROUP BY ALL, HAVING, ORDER BY, LIMIT |
| [Raum](../iql/raum.adoc) | IqlSpatial, IqlBinder | CRS, Projektion, Messungen, Korrelation |
| [Modellübersichten](../iql/katalog.adoc) | IqlCatalog, IqlCatalogSql, IqlProfiles | Deklarationen, Beziehungen, Profile und Katalogquellen |
| [Herkunft](../iql/herkunft.adoc) | IqlResults, QueryCursor | Zeilenquelle, Zellquelle, berechnete Werte und Gruppen |

Zwei Fälle brauchen beim Lesen der Grammatik besondere Aufmerksamkeit.
Die Hauptabfrage verwendet die Regel `expand` mit optionalem LEFT.
Die innere räumliche Existenzabfrage verweist direkt auf `expansion`.
HAVING kann auch eine globale Aggregatgruppe ohne explizites GROUP BY filtern.
