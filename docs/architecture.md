# Architektur

| Gradle-Projekt | Aufgabe |
|---|---|
| `interlis-explorer-projection` | Portable Transferzeilen, DuckDB-Schema und lexikalische SQL-Vervollständigung ohne JDBC |
| `interlis-explorer` | Modellbeschaffung, Kompilation, Transferplanung, XTF-Import, DuckDB, IQL und Inspektion |
| `interlis-explorer-gui` | Swing-Oberfläche, Navigation und lokale Einzelobjektprüfung mit Validator und JTS |
| `interlis-dbeaver` | OSGi-Bundle, Verbindungsjob, Navigator, Editor, Ergebnisraster und Objektinspektor |

## Aus einer Datei wird eine Sitzung

`ExplorerSession` verwendet die Repository-Dienste des Aufrufers. Der Compiler
liefert das Schema für den Transferplan. Der XTF-Reader dekodiert die Daten
und der Import schreibt sie in einen temporären DuckDB-Store. Erst ein
erfolgreicher Import stellt den Store der Oberfläche bereit. IQL bindet
Namen und Typen an den Plan und liefert begrenzte Ergebnisse mit Herkunft.
Die Sitzung besitzt den Store, der Aufrufer schliesst zuerst seine Cursor.

Das SDK kennt weder Swing noch DBeaver. Die grafischen Anwendungen verwenden
dieselbe [Objektinspektion](contracts/explorer.md#objektinspektion). Swing
prüft ein ausgewähltes Objekt im ursprünglichen Basket. Nur Swing benötigt dafür die Module `interlis-validation` und `interlis-validation-jts` aus [interlis-validator](https://github.com/edigonzales/interlis-validator). DBeaver bezieht
Gson und Eclipse von der Zielplattform und lädt DuckDB aus dem Bundle.

## Migration

Der [Quellstand](https://github.com/edigonzales/interlis-compiler/tree/02e97268609e8bd60805c099f2a22d6bd12e1de2)
enthält die frühere Historie, die Prototyp-Arbeitsblätter und die Herkunft
der übernommenen ILI- und XTF-Beispiele in `testdata/reference/iox`.
Der [Nachtrag vom 25. Dezember](https://github.com/edigonzales/interlis-compiler/tree/bed907a36b799555dae1a9efcc5445897db19491)
übernimmt die gemeinsame Auflösung der Modellquellen, die IQL-Änderungen
und die überarbeitete DBeaver-Integration. `ModelSourceLocations` bleibt im
Repository-SDK des Compilers.

Der erste eigenständige SDK-Snapshot ist `guru.interlis:interlis-explorer:0.1.0-SNAPSHOT`.
Die beiden Java-Pakete bleiben erhalten. In modularen Anwendungen ersetzt
`requires guru.interlis.explorer;` die frühere Abhängigkeit auf
`guru.interlis.explorer.host`. Das bisherige interne Host-Modul entfällt.
Die öffentliche Compiler-API und das gespeicherte Format bleiben unverändert.

## Browserkatalog

Das Teilprojekt `interlis-browser-catalog` erzeugt mit Java 25 und
`interlis-repository` den [Katalog der Solothurner Mirrors](contracts/explorer.md#browserkatalog-v1).
Nur der explizite Aufruf des Generators benötigt die Live-Indizes.
Der Webhost verwendet `resolver.js` mit dem CompilerClient aus
`interlis-web`. Er besitzt die Modellabrufe. Der WasmGC-Worker analysiert
die Quellen und entscheidet über den Kompilationserfolg. Die JVM-Sitzung
und die DuckDB-Speicherprojektion bleiben unabhängig von diesem Pfad.

## Streaming-XTF für die Web Shell

Der portable Reader liegt in interlis-web unter
`interlis-wasm-teavm/src/xtf`. Der Browseradapter verwendet die Reader aus
interlis-compiler mit einem eigenen XML-Cursor. Die Headerprüfung und die
Dekodierung öffnen dieselbe Datei unabhängig voneinander. Die spätere
Integration übergibt die Deklarationen an die Modellauflösung und den
erfolgreich erstellten Transferplan an `BrowserXtf.open`. Die Projektion
erhält dann jeweils ein unveränderliches Transferereignis.

## Streaming-Import in DuckDB-Wasm (AP5)

Der Host in `tools/opfs-probe/session.js` öffnet je Import einen
XTF-Worker und eine eigene DuckDB-Wasm-Instanz. Der CompilerClient
analysiert die im Header genannten Modelle über den Browserkatalog.
Der Resolver gibt die bereits geprüften ILI-Texte nach URL zurück.
Der XTF-Worker kompiliert diese Quellen für einen lokalen Transferplan.
Weder Compilerobjekte noch Transferereignisse müssen den Worker verlassen.

`import-worker.js` wandelt die Zeilen aus AP4 in Arrow-IPC-Streams je
Tabelle um. Bei 4096 Zeilen oder geschätzten 2 MiB Zellinhalt endet der
Block nach dem aktuellen Ereignis. Ein einzelnes Objekt kann diese
Schwellen überschreiten. Alle Spalten werden als nullable UTF-8 übertragen.
DuckDB konvertiert beim Einfügen in die vom Java-Modul definierten Typen.
Der Host gibt den nächsten Block erst nach dem letzten Schreibvorgang frei.
Die Quelle bleibt ein lokales File. DuckDB erhält ein eigenes OPFS-Verzeichnis
für Datenbank und Auslagerung und ein Speicherlimit von 128 MiB.

## Importierte Modelle und grosse Lieferungen (AP7)

Die Worker-Kompilation erstellt aus allen geprüften Modelltexten einen
eigenen SDK-Workspace mit der Sprache des XTF-Headers. Dessen Resolver
bindet die Imports vor der Kompilation. Eine reine Sammlung von
Quelltexten ohne Importbindungen reicht bei abhängigen Modellen nicht aus.
Der Workspace schliesst vor der Transferplanung. Bei Ablehnung zeigt
die Shell bis zu drei Fehlercodes mit ihren Argumenten.

Während des Imports liegt die Schwelle für automatische DuckDB-Checkpoints
bei 256 MiB. Das reduziert wiederholtes Schreiben teilweise gefüllter
Zeilengruppen. Das Schreibprotokoll liegt im OPFS und beansprucht
zusätzlichen Platz. Nach dem abschliessenden CHECKPOINT setzt die Sitzung
die Schwelle zurück. Das DuckDB-Speicherlimit bleibt bei 128 MiB.

## IQL-Webterminal (AP8–16)

Der Web-Build verwendet die Artefakte von interlis-explorer und
interlis-explorer-projection. TeaVM übersetzt die erreichbaren Teile von
Iql, IqlBrowser und QueryProjection. QueryCursor.Kind beschreibt die
Spaltenarten. Die JDBC-Verbindung und der DuckDB-Java-Treiber bleiben
auf der JVM. Der Browser bringt DuckDB-Wasm mit.

1. Die Sitzung lädt Modelltexte mit dem Browserkatalog oder aus einem
   lokalen Beispiel. Im Import-Worker liefert das Compiler-SDK einen
   TransferPlan für den XTF-Reader, die Bindung und alle Vorschläge.
2. QueryProjection leitet Assoziationsvorkommen, Rollen, Koordinaten und
   WKB für beide Plattformen ab. Die bestehende Variante des
   Projection-Konstruktors mit drei Argumenten liefert weiterhin die fünf Basisrelationen.
   Der zusätzliche Empfänger erhält die abgeleiteten Zeilen. Der Worker
   transportiert WKB als Hextext, die temporäre Staging-Tabelle lebt einen
   Batch. Der Import schliesst mit der Referenz- und Rollenauflösung ab.
3. Nach EOF gibt finishImport den Reader frei. Das Modell bleibt im
   Worker bis zum Sitzungsende. Der Sitzungscontroller serialisiert
   Anfragen an diesen Worker. Vor dem ersten Import liefert ein separater,
   bei Sitzungswechsel verworfener Worker die lexikalischen Vorschläge.
4. IqlBrowser übergibt das gebundene Cursorprogramm an session.js.
   Über den DuckDB-Worker laufen Vorprüfungen und parametrisierte Abfrage.
   Der Arrow-Reader liefert Batches. Für die Anzeige genügen der Kopf
   und ein Ringpuffer für die letzten zehn Zeilen.
5. Das Terminal behält sichtbare Verweise je Ergebnis. Die Inspektion
   ermittelt das Objekt über die Position und den ursprünglichen Basket.
   Der Worker liest die kodierten Felder in ihrer gespeicherten Reihenfolge.
   Reset schliesst Abfrage und Verbindung und verwirft die Sitzung samt OPFS.
