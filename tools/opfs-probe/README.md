# DuckDB-Wasm mit temporärem Browserspeicher

AP1 prüft die Speicherarchitektur getrennt vom regulären JVM-Build. Die Probe
läuft auf einem lokalen HTTP-Server an einem freien Loopback-Port. Sie lädt
Wasm, Worker und JavaScript aus den mit npm installierten Paketen.

## Ausführen

Mit Node.js 22.23 oder neuer im Verzeichnis `tools/opfs-probe` arbeiten.

```sh
npm ci
npx playwright install chromium
npm test
```

Für lokal installiertes Chrome und Edge jeweils einen eigenen Lauf starten.

```sh
BROWSER=chrome npm test
BROWSER=msedge npm test
```

Optional bezeichnet `EXECUTABLE` den Pfad zur jeweiligen Browserdatei.
Für Firefox und Safari im Zielbrowser die ausgegebene lokale URL öffnen.
Pro Aufruf nur einen Tab öffnen und bis zum Ergebnis offen lassen.

```sh
BROWSER=manual npm test
```

Der Node-Test wartet bis zu vier Minuten auf den Browser. Fehler, ein
fehlendes Ergebnis und falsche Werte müssen den Lauf fehlschlagen lassen.
Die Playwright-Varianten `BROWSER=firefox` und `BROWSER=webkit` erfordern
die entsprechenden Playwright-Downloads und ersetzen keine Produktprüfung.

## Was der Test misst

- DuckDB-Wasm verwendet das Base-Bundle in einem Worker. Der Test setzt
  `memory_limit` auf 64 MiB. Dieses Limit gilt für DuckDB und ist keine
  Obergrenze für den gesamten Browserprozess.
- Zwei Baskets gelangen über Arrow in die Datenbank. SQL erzeugt je 400 000
  Zeilen in object, scalar und reference in Schritten zu 20 000 Zeilen.
  Das vereinfachte Schema folgt den fünf Tabellen der Webprojektion.
  Die Testwerte sind synthetisch. Der Test liest keine XTF-Dateien.
- Nach CHECKPOINT muss die tatsächliche Datenbankdatei grösser als das
  konfigurierte Budget sein. Die Referenzauflösung aus StoreProjection
  läuft für jeweils 20 000 Quellen gegen die vollständige Zielmenge.
  Jedes Objekt verweist zwei Positionen voraus in denselben Basket.
  Genau die letzten zwei Ziele fehlen. Der Test vergleicht jede Position
  und prüft für beide Baskets Anzahl und Summe der skalaren Werte.
- Eine gesonderte Sortierung über 1,6 Millionen Zeilen lässt den ersten
  Schlüssel aus. Die Summe der verbleibenden Positionen plus der separat
  ermittelten ersten Position muss die vollständige Summe ergeben.
  Währenddessen beobachtet die Probe das temporäre OPFS-Verzeichnis.
  Mindestens eine Datei mit Daten muss sichtbar sein. Eigentümerdateien
  zählen nicht. `spillBytes` ist die grösste beobachtete Einzeldatei,
  keine kumulierte Schreibmenge. Kurze Auslagerungen können zwischen zwei
  Stichproben liegen. Die Messung belegt Auslagerung für die Sortierung,
  nicht für den Referenz-Join.
- Der physische OPFS-Pfad `duckdb/fs` ist versionsabhängig. Nach dem
  Schliessen des Workers entfernt die Probe ihr eigenes zufällig benanntes
  Verzeichnis. Ein gewaltsam beendeter Tab kann Daten zurücklassen.
  Der Server verwendet bei jedem Lauf einen neuen Port und damit in der
  Regel eine neue Origin. Für manuelle Läufe ein Testprofil verwenden.

## Grenzen

Die Zahlen erlauben keine Hochrechnung auf Transfers ab 1 GB. Die Zielmenge
des Joins wird je Paket erneut berücksichtigt. Laufzeit, Indexspeicher,
OPFS-Quota und Gesamtverbrauch müssen mit realen Daten separat geprüft
werden. Ein späteres Update von DuckDB-Wasm oder Arrow erfordert eine
erneute Prüfung des Versionspaars und des physischen OPFS-Pfades.

## Messung auf macOS 27.0.1 (Apple Silicon, 24 GiB)

Ausgangsstand 434d1dc mit dieser Probe, Node.js 22.23.1, DuckDB-Wasm
1.33.1-dev136.0 (Engine v2.0.1) und Arrow 17.0.0. Alle vier Läufe
lieferten nach dem Checkpoint 108 277 760 Bytes, 399 998 richtige Ziele,
zwei erwartete fehlende Ziele und die korrekten Gruppen und Sortiersummen.

| Browser | Aufruf | Grösste beobachtete Einzeldatei beim Auslagern | Laufzeit |
|---|---|---:|---:|
| Chrome 159 | BROWSER=chrome mit EXECUTABLE, headless | 2,25 MiB | 7,735 s |
| Edge 159 | BROWSER=msedge mit EXECUTABLE, headless | 1,25 MiB | 7,246 s |
| Firefox 162 | BROWSER=manual, Firefox headless mit Testprofil | 4,25 MiB | 8,697 s |
| Safari 27.0.1 | BROWSER=manual, Safari über lokale URL | 3,50 MiB | 6,663 s |

Die Einzelmessungen beginnen vor der Wasm-Initialisierung und enden nach
der Sortierprüfung. Browserstart und Aufräumen sind ausgenommen.
Die Werte sind kein Leistungsvergleich. Das erfolgreiche Testergebnis
setzt zusätzlich die Entfernung des Sitzungsverzeichnisses voraus.

## AP5 mit lokalen XTF-Dateien

Vorausgesetzt sind benachbarte Checkouts von interlis-explorer,
interlis-compiler und interlis-web. Die Node-Abhängigkeiten des
TeaVM-Moduls gemäss dessen Buildanleitung installieren. Ab diesem
Verzeichnis mit der von interlis-web verlangten Node-Version ausführen.

```sh
npm ci
(cd ../../interlis-browser-catalog && npm ci && npm test)
(cd ../../../interlis-web && ./gradlew --include-build ../interlis-compiler --include-build ../interlis-explorer prepareBrowserHarness xtfBrowserSmoke)
npm run test:import
BROWSER=firefox npm run test:import
BROWSER=webkit npm run test:import
```

Der Test bündelt session.js als ES-Modul und import-worker.js als
klassischen Worker ohne externe Imports. Der Host liefert die Artefakte
unter den in import.test.js verwendeten Pfaden. Die Modellabrufe der
Solothurner URLs werden mit den lokalen ILI-Fixtures beantwortet.
DuckDB-Wasm lädt die JSON-Erweiterung von extensions.duckdb.org nach.
Dafür ist Netzwerkzugriff erforderlich. Das temporäre Playwright-Profil
ermöglicht OPFS auch in WebKit.

Der Test prüft mehrere Blöcke, XTF 2.3 und 2.4, exakte DECIMAL-Werte,
Referenzziele, zwei gleichzeitige Sitzungen, Abbruch, einen späten
XML-Fehler und die Bereinigung verwaister Datenbanken.

```js
const session = await importXtf(file, { client, catalog, signal });
try {
  const result = await session.query(
    'SELECT type_name, count(*) AS n FROM object GROUP BY type_name ORDER BY type_name LIMIT 100',
  );
  console.table(result.toArray());
} finally {
  await session.close();
}
```

## AP7 mit Live-Modellen und grossen Dateien

Zuerst die [Web Shell bauen](../../docs/development/build.md#web-shell-ap6).
Die Tests verwenden das aktuelle Paket in `build/shell`. Nach Änderungen
`npm run build` im Verzeichnis `tools/opfs-probe` wiederholen.

| Aufruf | Prüfung |
|---|---|
| `npm run test:import` | Lokale Modelle, importierte Domäne in zweiter ILI-Datei, XTF 2.3 und 2.4, Abbruch, Fehler, Isolation |
| `npm run test:live` | Echte Mirror-Abrufe aus der Shell, Objekt- und Skalarabfrage |
| `npm run test:load` | Generierte XTF-Datei über die Dateiauswahl und anschliessende SQL-Prüfung |
| `npm run test:product` | Live-Test im normalen Produktbrowser über die ausgegebene Loopback-URL |
| `npm run test:product-load` | Lasttest über die ausgegebene Loopback-URL ohne WebDriver |

Für die beiden letzten Befehle die jeweilige URL einmal im Zielbrowser
öffnen und das Tab bis zur Abschlussmeldung offen lassen. Der Lasttest
kopiert die generierte Datei als Stream in den OPFS der Test-Origin,
übergibt das File mit dem lokalen RelationsDemo-Modell direkt an
`importXtf` und entfernt anschliessend die Kopie. Die Eingabedatei und
die Datenbank belegen gleichzeitig Platz. Für einen schnellen Probelauf
`ITEMS=4096` vor den jeweiligen Lasttest setzen.

Für die automatisierten Live- und Lasttests wählt `BROWSER` einen der
Werte chromium, chrome, msedge, firefox oder webkit. Mit `EXECUTABLE`
kann man den Pfad zum Chrome- oder Edge-Programm vorgeben. Für produktives
Firefox und Safari die Varianten ohne WebDriver verwenden.
Die Lasttests verwenden zufällige Base64-Texte mit fester Länge und
identischer Struktur. Die lokalen Katalogantworten im automatisierten
Lasttest ersetzen die Mirror-Abrufe. Der separate Live-Test benötigt
den aktuellen Katalog und Netzverbindung. Die synthetische XTF dafür
prüft den Import, keine vollständige Modellvalidierung.

Die Tests laden bei Bedarf die DuckDB-Erweiterung JSON nach. Die
Testserver sind nur lokal erreichbar. Pro Gigabyte-Lauf mehrere GiB
freien Platz für Quelldatei, Datenbank, Schreibprotokoll und temporäre
Dateien einplanen. Für Zeitvergleiche die Tests einzeln ausführen.

## IQL im Terminal

[Build mit dem benachbarten interlis-web-Checkout](../../docs/development/build.md#web-shell-ap6).
Mit `npm start` starten und unter **Beispiele** etwa **Schulen und Gemeinden**
wählen. Der Import ersetzt die aktuelle Sitzung. Nach den Beispielabfragen
steht der Prompt bereit.

```text
SHOW CLASSES WITH COUNTS;
SELECT s->Schulname, s->gemeindeRef->Ortsname FROM Schule s;
.inspect 1
.model Schulen
.help
```

Der Web-Build enthält Inter Variable, DotMatrix Mono und [OpenMono 1.002](https://github.com/anomalyco/openmono/releases/tag/v1.002)
samt OFL-Lizenzen. Logo und Beispiele liegen lokal. Die DuckDB-Erweiterungen
JSON und Spatial können eine Netzwerkverbindung benötigen.

| Kommando | Prüfung |
|---|---|
| npm run test:shell | IQL, sechs Beispiele, Tabellen, Inspektion, Tastatur |
| npm run test:iql-live | Solothurner Mirrors, XTF 2.3, Modellquellen |
| npm run test:iql-load | 1 099 845 549 Bytes, IQL-Pfad und OPFS-Bereinigung |
| npm run test:product-load | Dieselbe Datei im Produktbrowser, IQL und SQL-Kontrollsummen |
| npm run test:ap7 | Separater SQL-Testaufbau in build/ap7-shell |

Die Testvariable ITEMS reduziert die Grösse für kurze Läufe. Nur Tests
ohne Reduktion belegen den Lastfall. BROWSER wählt chromium, firefox
oder webkit. Für den IQL-Lasttest sind auch chrome und msedge sowie
EXECUTABLE verfügbar. Tests in WebKit allein sind kein Safari-Nachweis.

### JVM-Vergleich

`npm run test:parity` baut Wasm und erzeugt die Referenz aus den JUnit-Fällen.
Die [Buildanleitung](../../docs/development/build.md#iql-terminal-ap816)
enthält die Befehle für weitere Browser. Der Lauf schreibt Abweichungen nach
`build/parity-<browser>.json`. Die Datei enthält nur die letzte abgeschlossene
Auswertung des jeweiligen Browsers.
