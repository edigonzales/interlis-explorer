# IQL im Webterminal

Die [Buildanleitung](build.md#iql-terminal-ap816) beschreibt den lokalen
Build. Die [Sprachreferenz](../iql/index.adoc) gilt auch für den gemeinsamen
Binder der Web Shell. **Beispiele → Quartier am Rainweg (IQL-Doku)** lädt
[Modell und Transferdatei](../../testdata/reference/iox/quartier/) aus
[dem Handbuch](../iql/quartier.adoc). Die erste Abfrage zeigt die Scheune
und beide Wohnhäuser nach Baujahr. Die zweite zählt die Eingänge je
Gebäude (0, 1 und 2).

**Wetterstation** zeigt drei Messzeitpunkte. Um 12 Uhr fehlt die Temperatur
(`MISSING`). Deshalb liefert `COUNT(*)` drei und `COUNT(Temperatur)` zwei.

Unter **Beispiele → Baumkataster** die beiden Abfragen ausführen lassen,
dann am Prompt eingeben.

```text
SELECT Standort, Baumart FROM Baum WHERE Pflanzjahr < 1970;
.inspect 1
.model Baumkataster
```

## Portabilität und Prüfumfang

| Bereich | Ausführung im Browser | Nachweis |
|---|---|---|
| AP8 – gemeinsame Bindung | TeaVM erreicht Iql.prepare und Iql.complete über denselben Plan | Parent.title hat den Wert Parent, Typ TEXT, Zustand VALUE, Objektposition 1, Zeilenpfad leer und Zellpfad /RelationsDemo.Data.Parent.title. ExplorerSessionTest und iql.test.js prüfen dieselben Daten. |
| AP9 – Scanner und Parameter | UTF-16, Hervorhebung, Kommentare, Terminierung, typisierte Literale | Vorschläge vor und nach Import, Fehlerbereich am unbekannten Attribut, gebundener Text mit Anführungszeichen, exakte Dezimalgrenze |
| AP10 – Projektion | Gemeinsame Werte, Rollen, WKB, Zustände und Hilfsmakros | Reference23, Reference24 und RelationsDemo mit Basketwechsel, Linkattribut, Listenreihenfolge und fehlendem Referenzziel |
| AP11 – Cursor | Parametrisierte Vorprüfungen und Arrow-Batches mit verdeckten Herkunftsspalten | Leeres Resultat, LIMIT, 1–21 Zeilen an den Umschaltgrenzen, 1’001 und 12’481 Zeilen mit wechselnden Blockgrössen |
| AP12 – Modellabfragen | SHOW MODELS, SHOW CLASSES WITH COUNTS, DESCRIBE, PROFILE | Im echten Browser gegen RelationsDemo ausgeführt |
| AP12 – Navigation und Berechnungen | Pfade, EXPAND, ELEMENT_COUNT, COUNT, AVG, GROUP BY, Filter, Sortierung und Einheiten | Beispiele prüfen Namen, Anzahlen, Datum, Aufzählung und Umrechnung von Metern in Kilometer. UNKNOWN hinter fehlendem Ziel bleibt von UNRESOLVED an der Referenz getrennt. |
| AP12 – Geometrien | WKB und Spatial-Vorprüfung, INTERSECTS mit BOX | Reference24 mit fünf Geometriespalten, darunter Kreisbogen und Fläche. Zwei von drei Grundstücken liegen im Ausschnitt. |
| AP13–15 – Terminal | Aktiver CodeMirror-Prompt und fortlaufende Ausgabe | terminal.test.js prüft Vorschläge, Enter, Modellquelle, anklickbare Nummer, frühere Tabelle, Aggregat, ausgeblendete Zeile, verschachtelte Wohnungen und Reset. |
| AP16 – Isolation | Temporäre Sitzungen und Abbruch | Abbruch während der Ausführung, zweifaches close, neue Sitzung, simulierte Quotenüberschreitung beim Anlegen des temporären Verzeichnisses und Live-Mirror mit importierten Modellen |

## Direktvergleich mit der JVM

[Prüfbefehle](build.md#iql-terminal-ap816) und [JUnit-Fälle](../../interlis-explorer/src/test/java/guru/interlis/explorer/IqlParityTest.java).

Der JVM-Test importiert 16 Lieferungen mit lokalen Modellen und schreibt
die Eingaben und Cursorergebnisse ins Buildverzeichnis. Der Browser erhält
nur ILI, XTF, Abfragen, Parameter und Cursorpositionen. Er importiert jede
Lieferung in eine eigene OPFS-Sitzung. Der Node-Test vergleicht nach dem
Schliessen der Sitzung die Ergebnisse mit der JVM.

| Gegenstand | Fälle je Browser | Vergleich |
|---|---:|---|
| Abfragen | 281 | 3’765 Zeilen, 17’908 Zellen, Reihenfolge, Namen, Typen, Werte, Zustand, Zeilen- und Zellherkunft |
| Fehler | 68 | Code, UTF-16-Bereich, Meldung, Korrekturtitel und alle Textänderungen |
| Vervollständigung | 112 | Reihenfolge, Text, Beschreibung und Ersetzungsbereich |
| Lexikalische Analyse | 48 | Terminierung, Hervorhebung und UTF-16-Bereiche |

Zahlen werden als Dezimaltext ohne überflüssige Nachkommastellen verglichen.
Geometrien werden bytegenau als WKB samt CRS und allfälligem Projektionsfehler
geprüft. Es gibt keine numerische Toleranz. Bei über 20 Zeilen wird die
Abfrage erneut ohne Beobachter ausgeführt. Die sichtbaren Werte und
Originalpositionen müssen mit dem Anfang und Ende des JVM-Cursors übereinstimmen.

Am 26. Dezember 2026 bestanden Chromium, Firefox und WebKit unter
Playwright jeweils alle 509 Fälle ohne Abweichung. Der Gradle-Check
umfasste 199 SDK- und 17 Swing-Tests. Alle 16 Referenztests liefen im
separaten Gradle-Aufruf. Die 14 Shell-Tests bestanden in Chromium.
Dieser Vergleich umfasst keine separaten Produktläufe in Chrome, Edge
und Safari und keine erneute Lastmessung.

Die Fälle umfassen auch eine Projektionsview mit Vererbung, alle sieben
Parametertypen, eine Lieferung mit 1’025 Objekten, Zeitstempel vor 1970
und einen Kreisbogen. Bei der Linearisierung des Bogens verwendet die
gemeinsame Projektion für Zwischenpunkte eine feste Sinusreihe, da die
plattformabhängige Sinusfunktion unterschiedliche WKB-Bytes lieferte.
Auch bei identischen Bytes lieferte ST_Length für denselben Bogen in
DuckDB-JDBC und DuckDB-Wasm zwei benachbarte Gleitkommazahlen. Deshalb
berechnet der gemeinsame SQL-Generator die XY-Segmentlängen explizit.
Die dabei gebildeten Punktlisten benötigen zusätzlichen Arbeitsspeicher
pro ausgewerteter Geometrie.

### Grenzen

Der Vergleich belegt einzelne fachliche Ergebnisse. Die gemeinsame
Sprachimplementierung allein belegt keine vollständige Gleichheit von
DuckDB-JDBC und DuckDB-Wasm für alle Ausdrücke. Insbesondere komplexe
Projektionsviews, alle Fehler- und Korrekturvorschläge, sämtliche
Zeitpräzisionen sowie jede Kombination von räumlichen Operatoren und
Koordinatensystemen sind im Browser nicht einzeln abgedeckt.
Die Shell stellt komplexe Werte kompakt dar. Das ursprüngliche Objekt
steht bei eindeutiger Herkunft über die Inspektion zur Verfügung.
Benannte Parameter gehören zur programmatischen Schnittstelle.

Die JVM verwendet JDBC-Appender. Die Browserseite konvertiert WKB beim
Import und lädt Spatial bei Bedarf. Ein fehlgeschlagener Abruf einer
Erweiterung ist ein Ausführungsfehler. Die Modellbeschaffung für eigene
Dateien benötigt den Browserkatalog und die CORS-fähigen Mirrors.
Der Import einer einzelnen sehr grossen Geometrie kann die übliche
Batchgrösse überschreiten. Die Grenze von 20 Zeilen beschränkt die
Anzeige je Ergebnis. Sie begrenzt weder die intern von DuckDB benötigte
Arbeit noch die Länge des Terminalverlaufs.

## Lastlauf

Die [AP7-Datei](web-shell-ap7.md#aufbau) enthält 1 099 845 549 Bytes.
Die IQL-Kontrolle erwartet für beide Spalten 262 144. Nach dem Schliessen
muss das Sitzungsverzeichnis verschwinden.

```sql
SELECT COUNT(*) AS Anzahl, COUNT(i->details->owner->title) AS Treffer
FROM Item i;
```

Die Produktbrowser ohne Treiber erhalten die lokale Datei über einen
Loopback-Server und prüfen zusätzlich die vier SQL-Kontrollwerte von AP7.
Die Playwright-Läufe öffnen eine lokale Datei im Terminal. Die Zeiten
enthalten je nach Importweg unterschiedliche Arbeitsschritte. Mehrere
Läufe teilten sich CPU, Arbeitsspeicher und Datenträger. Die Werte sind
deshalb keine Rangfolge.

### Messwerte vom 25. Dezember 2026

| Produktbrowser auf macOS | AP7 in s | IQL-Import in s | OPFS-Datenbank nach Import | IQL und Bereinigung |
|---|---:|---:|---:|---|
| Chrome 159, Headless | 594,9 | 941,6 | 2 360 356 864 Bytes | bestanden |
| Edge 159, Headless | 658,1 | 359,7 | 2 360 356 864 Bytes | bestanden |
| Firefox 162, Headless | 881,9 | 517,7 | nicht erfasst | bestanden |
| Safari 27.0.1 | 657,9 | 326,9 | nicht erfasst | bestanden |

Der Edge-Lauf erfasste für Enter bis zum Erscheinen des Kontrollresultats
97 ms. Für die anderen Produktbrowser wurde diese Zeit nicht separat
erfasst. In Edge lag das Maximum der im Viersekundentakt beobachteten
RSS-Summen der Browserprozesse bei rund 1,50 GiB. Diese Summe kann
gemeinsam genutzte Seiten mehrfach zählen und kurze Spitzen verpassen.
Sie ist kein Wasm-Heap-Messwert. Für die übrigen Browser fehlt eine
durchgehende RSS-Messung. Chrome pausierte zeitweise bei 88 Prozent.
Die Ursache lässt sich aus dem Fortschrittsprotokoll nicht bestimmen.

Die Lastläufe begleiteten die Implementierung. In den früheren Läufen
fehlten noch spätere Änderungen an Parameterbindung, Darstellung und
Abbruchbehandlung. Edge lief mit dem abschliessenden erweiterten
Parameterprotokoll. Die 14 Funktionstests liefen in Chrome, Edge und
den Playwright-Versionen von Firefox und WebKit. Alle sechs Beispiele
bestanden zusätzlich die Prüfung mit ilivalidator ohne Fehler und Warnungen.
Der Live-Test mit dem Solothurner Mirror lief in Chromium. Der Gradle-Check
umfasste 199 SDK-Tests und 17 Swing-Tests. Der DBeaver-Plugin-Test und
eine Installation waren nicht Teil dieses Laufs.
