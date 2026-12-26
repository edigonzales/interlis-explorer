# Web Shell – Last und Kompatibilität

## Aufbau

Getestet auf macOS mit Apple Silicon und 24 GiB RAM. Die Tests liefen
teilweise gleichzeitig. Die Zeiten sind Beobachtungen für diese Maschine
und diese Datenverteilung. Sie eignen sich nicht zum Vergleich der Browser.
[Startbefehle und Testvarianten](../../tools/opfs-probe/README.md#ap7-mit-live-modellen-und-grossen-dateien).

Die Testdatei hat 1 099 845 549 Bytes. Sie basiert auf RelationsDemo
in INTERLIS 2.4. Ein Basket enthält ein Parent-Objekt und 262 144 Items.
Jedes Item hat einen zufälligen Base64-Text von 4096 Zeichen und eine in
einer Struktur eingebettete Referenz auf den Parent. Die Eingabedatei
wird blockweise erzeugt. Es gibt keine Auffüllung durch XML-Kommentare.
Alle Referenzen haben dasselbe Ziel. Die Probe misst daher weder sehr
viele verschiedene Zielschlüssel noch grosse Geometrien oder Einzelobjekte.

Die SQL-Prüfung verlangt exakt 262 145 Objekte, 1 073 741 830 Zeichen
in den skalaren Textwerten und 262 144 Referenzen mit Zielposition 1.
Anschliessend muss das Sitzungsverzeichnis verschwunden sein. Der
Lasttest verwendet ein lokales Modell. Der Live-Test prüft die
Netzwerkabhängigkeiten separat.

## Live-Mirrors

Chrome 159 und Edge 159 (headless), Firefox 162 (headless) und Safari
27.0.1 haben die XTF-2.3-Probe in der Shell geladen und sowohl das
Objekt mit TID s1 als auch den Wert Siegfriedkarte_25000 angezeigt.
Der automatisierte Abruf löste über geo.so.ch die fünf Dateien
Historische_Karten_V1_1, NonVector_Base_V3_1, CHBase_Part1_GEOMETRY_V1,
Units und CoordSys auf. Die Live-Probe enthält ein minimales Objekt.
Es erfolgte keine vollständige fachliche Validierung des Transfers.

Der erste Durchlauf zeigte fehlende Bindungen zwischen den geladenen
Modelltexten. Der XTF-Worker verwendet nun die SDK-Workspace-Auflösung
auch bei der lokalen Kompilation. Ein unabhängiger Test mit Labels
und LabelTypes prüft diesen Pfad ohne Live-Mirror.

## Zusätzliche Prüfungen

In Chromium, Playwright-Firefox und WebKit wurden jeweils der
Importtest, der Live-Test und der UI-Test ausgeführt. Dazu gehören
parallele Sitzungen, Abbruch, ein XML-Fehler nach bereits geschriebenen
Blöcken, Bereinigung verwaister Verzeichnisse, Dezimalgrenzen,
Vervollständigung, Tastaturbedienung und Blättern. Alle neun Tests
bestanden.

## Speicherbedarf

Das 128-MiB-Limit gilt für DuckDB. Es begrenzt weder den Speicher des
gesamten Browsers noch den Platzbedarf im OPFS. Die Objektfelder und
skalaren Werte enthalten denselben Text. Dazu kommen Indizes, temporäre
Dateien und das Schreibprotokoll. Die Datenbankgrösse nach CHECKPOINT
ist keine Obergrenze für den temporären Platzbedarf.

Ein erster Lauf in Chromium mit unveränderter Checkpoint-Schwelle
dauerte 783,9 Sekunden bis zur ersten Anzeige. Die Datenbank hatte
3 474 731 008 Bytes. Während längerer Pausen nahm die Grösse der
Datenbank weiter zu. Für die Produktläufe wurde die Schwelle während
des Imports auf 256 MiB gesetzt. Die Shell setzt sie danach zurück.
Auch damit können Schreibvorgänge über eine Minute dauern.

## Ergebnisse der Produktläufe

Alle vier Läufe mit 1 099 845 549 Bytes erfüllten die SQL-Prüfung
und die Prüfung auf zurückgebliebene Sitzungsverzeichnisse.

| Browser | Zeit | Datenbankdatei nach CHECKPOINT | Live-Mirror |
|---|---:|---:|---|
| Chrome 159 | 594,9 s | 2 360 356 864 Bytes | bestanden |
| Edge 159 | 658,1 s | 2 360 619 008 Bytes | bestanden |
| Firefox 162 | 881,9 s | nicht erhoben | bestanden |
| Safari 27.0.1 | 657,9 s | nicht erhoben | bestanden |

## Messgrenzen und Betrieb

Chrome und Edge erhielten die lokale Datei über den Dateieingang der
Shell. Die Zeit beginnt vor der Auswahl und endet mit dem ersten
Tabellenergebnis. Die Prüfung der Summen lief danach über den SQL-Editor.
Bei Firefox und Safari stellte der lokale Testserver dieselben generierten
Daten als Stream bereit. Die Testseite schrieb sie in eine eigene
OPFS-Eingabedatei und übergab diese als File an den Import. Gemessen
wurde vom Importstart bis zur Rückgabe der Sitzung. Übertragung,
Erzeugung der Eingabekopie und SQL-Prüfung sind dabei ausgenommen.
Die Tests verwendeten echte Produktbrowser ohne Treiber für Firefox
und Safari. Die Testdaten und die Browserprofile von Chrome, Edge und
Firefox wurden nur lokal für den Test erzeugt.

Die Shell zeigt bei längeren Schreibvorgängen die zuletzt gemeldeten
Prozentwerte und einen Hinweis auf den laufenden Schreibvorgang. Eine Abbruchanforderung
kann während eines Checkpoints erst nach Ende der laufenden Operation
greifen. Für eine Kapazitätsplanung fehlen noch Messungen mit realen
Lieferungen, insbesondere mit hoher Geometriedichte, vielen kleinen
Objekten oder verstreuten Referenzzielen. Der Test macht keine Aussage
über eine garantierte maximale Dateigrösse oder den Spitzenverbrauch
des Browserprozesses.
