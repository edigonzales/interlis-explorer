# Historische Messungen zum INTERLIS Object Explorer

[Ursprüngliche Messung](https://github.com/edigonzales/interlis-compiler/blob/bed907a36b799555dae1a9efcc5445897db19491/docs/development/benchmarks.md#interlis-object-explorer). Die Abfragen stammen aus dem damaligen IQL-Sprachstand.

Für eine lokale Vergleichsmessung auf Java 25 mit DuckDB JDBC 2.0.1.0
diente [RelationsDemo](../../testdata/reference/iox/ili24/RelationsDemo.ili)
als Ausgangspunkt. Die Daten waren synthetisch. Jedes Item enthielt einen
Verweis über `details.owner` zum selben Parent im selben Basket.
Die folgende Messung betrifft allein den SELECT-Teil von
`StoreProjection.RESOLVE_REFERENCES` einschliesslich Lesen der Ergebnisse.
Die Prüfung kontrollierte Anzahl und Zielposition jedes Treffers.
EXPLAIN zeigte Hash-Joins und keinen Blockwise Nested Loop Join.

| Referenzen | Objekte | Laufzeit über vier Aufrufe |
|---:|---:|---:|
| 1’000 | 1’001 | 1,6–2,8 ms |
| 4’000 | 4’001 | 3,2–4,1 ms |
| 8’000 | 8’001 | 3,9–4,9 ms |
| 16’000 | 16’001 | 6,2–6,5 ms |

Eine zweite Reihe variierte die Zahl der Items, die Anzahl der
EXTENDS-Schritte ab Item, den Anteil der Verweise und die Anzahl der
Koordinaten eines MULTICOORD pro Item. Alle Objekte trugen denselben
kurzen Titel. Die Punkte wiederholten dieselbe XY-Koordinate. Die Zeiten
stammen aus je einem Lauf nach einem kleinen Aufwärmlauf. Der Import
umfasst Erstellen der Datei, XTF-Lesen, Projektionen, Commit und Schliessen.
Die Abfrage nach dem schreibgeschützten Öffnen war
`SELECT COUNT(*) FROM Item i WHERE i.details.owner.title = 'Parent'`.
Der Rückgabewert musste der Zahl der Verweise entsprechen.

| Items | Tiefe | Verweise | Punkte je Item | Import | Abfrage |
|---:|---:|---:|---:|---:|---:|
| 1’000 | 0 | 100 | 0 | 73,4 ms | 2,5 ms |
| 1’000 | 0 | 1’000 | 0 | 63,1 ms | 2,1 ms |
| 1’000 | 3 | 1’000 | 0 | 58,7 ms | 2,1 ms |
| 1’000 | 3 | 1’000 | 4 | 74,5 ms | 2,4 ms |
| 1’000 | 3 | 1’000 | 64 | 114,0 ms | 2,5 ms |
| 8’000 | 3 | 8’000 | 4 | 188,9 ms | 2,7 ms |

Diese Stichprobe beschreibt einen lokalen Entwicklungsstand. Wiederholte
Werte komprimieren besonders gut. Für belastbare Betriebsaussagen fehlen
produktive DMAV-Lieferungen, Messungen des Spitzenverbrauchs und mehrere
Wiederholungen mit unterschiedlichen Datenverteilungen.
