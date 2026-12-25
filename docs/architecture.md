# Architektur

| Gradle-Projekt | Aufgabe |
|---|---|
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
