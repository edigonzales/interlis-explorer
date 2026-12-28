# Bauen und testen

Verwende den Gradle-Wrapper mit einem JDK 25. Ein frischer Checkout bezieht
die INTERLIS-Bibliotheken von SOGEO und die weiteren Abhängigkeiten aus
Maven Central. Für die normalen JVM-Tests ist kein Desktop nötig.

```sh
./gradlew check
./gradlew :interlis-explorer:test --tests '*ExplorerSessionTest'
./gradlew :interlis-explorer-gui:distZip
./gradlew :interlis-dbeaver:pluginTest :interlis-dbeaver:p2Zip
./gradlew :interlis-dbeaver:installTestInstance
```

`check` umfasst das SDK und Swing. Die zweite Zeile zeigt die gezielte
Testauswahl als Alternative. Die Testberichte stehen unter
`<Projekt>/build/reports/tests/`, die ZIPs unter `<Projekt>/build/distributions/`.
Der Plugin-Test nutzt ein echtes DBeaver-Target. Die [DBeaver-Anleitung](../usage/dbeaver.md)
beschreibt den automatischen Download, das lokale Target und die isolierte Testinstanz.

## Abhängigkeiten und Parameter

| Option | Bedeutung |
|---|---|
| `--include-build ../interlis-compiler` | Ersetzt die Compiler- und Transferbibliotheken durch den lokalen Checkout. |
| `-PinterlisVersion=0.2.0-SNAPSHOT` | Wählt den Compiler-Snapshot für alle drei Teilprojekte. |
| `--include-build ../interlis-validator` | Bezieht das Validierungs-SDK und die JTS-Engine für Swing aus dem lokalen Checkout. |
| `-PtransferVersion=0.3.0-SNAPSHOT` | Wählt Transferkern und XTF unabhängig vom Compiler. |
| `-PvalidatorVersion=0.2.0-SNAPSHOT` | Wählt den Validator-Snapshot unabhängig vom Compiler. |
| `--refresh-dependencies` | Prüft die verfügbaren Maven-Snapshots erneut, etwa nach einer SDK-Publikation. |
| `-PdbeaverHome=/pfad` | Vorhandenes CE-26.2.4-Target mit `plugins/` und `configuration/`. Vorrang vor `DBEAVER_HOME`. Fehlen beide, lädt Gradle das passende Archiv und prüft dessen SHA-256. |
| `-Pp2Qualifier=b0000000002_001` | Optionaler OSGi-Versionszusatz aus Buchstaben, Ziffern, Bindestrich oder Unterstrich. Ohne Zusatz gilt die Basisversion im Manifest. |
| `-PsogeoMirrorUsername` und `-PsogeoMirrorPassword` | Optionales Paar für den Maven-Mirror. Privat über Gradle-Benutzereinstellungen oder CI-Secrets setzen. |

Bei einem fehlgeschlagenen Test oder Build liefert Gradle einen Fehlercode.
Die [CI](ci.md) veröffentlicht dann keine neuen Pakete.

## Beispiel für die lokale Entwicklung

```sh
./gradlew --include-build ../interlis-compiler :interlis-explorer:test --tests '*ExplorerSessionTest'
./gradlew --include-build ../interlis-validator :interlis-explorer-gui:test
./gradlew --include-build ../interlis-compiler --include-build ../interlis-validator :interlis-explorer-gui:distZip
```

Das SDK und die GUI verwenden JPMS. Das DBeaver-Bundle läuft in OSGi mit
privaten JARs. Ein im SDK erfolgreicher Import belegt daher noch keine
korrekte Bundle-Verdrahtung.

## DuckDB-Wasm im Browser

Die separate [OPFS-Probe](../../tools/opfs-probe/README.md) prüft die Speichergrenze, Referenzauflösung und Auslagerung in einem echten Browser. Sie gehört nicht zum Gradle-Check.

## Browserkatalog erzeugen und prüfen

Die neue Methode `RepositoryIndex.select` liegt im benachbarten
Compiler-Checkout. Solange sie im veröffentlichten Snapshot fehlt, ist
der Composite Build für die Katalogerzeugung erforderlich.

```sh
./gradlew --include-build ../interlis-compiler :interlis-browser-catalog:generateCatalog
cd interlis-browser-catalog
npm ci
npm test
```

Das Ergebnis liegt in `interlis-browser-catalog/build/catalog.json`.
Der Node-Test läuft ohne Netzwerk. Für den separaten Live-Test ein
zusammengehöriges Browserpaket aus interlis-web verwenden. Standardmässig
liegt es unter `../interlis-web/interlis-wasm-teavm/build/web` relativ zur
Explorer-Projektwurzel. Alternativ setzt `INTERLIS_WEB` den absoluten Pfad.
Die folgenden Aufrufe beginnen wieder in der Explorer-Projektwurzel.
Das Webprojekt benötigt Node 24.22.0 und seine npm-Abhängigkeiten.

```sh
(cd ../interlis-web && ./gradlew --include-build ../interlis-compiler prepareBrowserHarness)
cd interlis-browser-catalog
npx playwright install chromium
npm run test:live
```

Der Live-Test verwendet die echten Modelle StandardSymbology 2.3 und 2.4
sowie Siegfriedkarten und Dufourkarten aus einer gemeinsamen ILI-Datei.
Er prüft Browserabrufe, Importauflösung und das Compiler-Gate.

### Portable Projektion und SQL-Vervollständigung

```sh
./gradlew --include-build ../interlis-compiler :interlis-explorer:test
(cd ../interlis-web && ./gradlew --include-build ../interlis-compiler --include-build ../interlis-explorer xtfBrowserSmoke)
```

Der JVM-Test vergleicht die Zeilen mit dem physischen DuckDB-Store.
Die WasmGC-Probe benötigt die Node- und Playwright-Umgebung von
`interlis-web`. Mit `XTF_BROWSER=firefox` oder `XTF_BROWSER=webkit`
wechselt sie von Chromium zur jeweiligen Engine.

### Web Shell (AP6)

Mit Java 25 und der für interlis-web gepinnten Node-Version aus dem
Explorer-Checkout starten. Die npm-Pakete des TeaVM-Moduls gemäss
interlis-web installieren. Der Kataloggenerator benötigt die Live-Indizes.

```sh
./gradlew --include-build ../interlis-compiler :interlis-browser-catalog:generateCatalog
(cd interlis-browser-catalog && npm ci)
(cd ../interlis-web && ./gradlew --include-build ../interlis-compiler --include-build ../interlis-explorer prepareBrowserHarness xtfBrowserSmoke)
cd tools/opfs-probe
npm ci
npm start
```

[Lokale Shell öffnen](http://127.0.0.1:4173/). Für einen anderen Port
`PORT=4180 npm start` verwenden. Das statische Paket entsteht mit
`npm run build` unter `tools/opfs-probe/build/shell`. Es erwartet den
URL-Wurzelpfad und einen sicheren Kontext. Die DuckDB-JSON-Erweiterung
wird bei Bedarf von extensions.duckdb.org geladen.

`npm run test:shell` prüft die Oberfläche in Chromium. Weitere Läufe
mit `BROWSER=firefox` und `BROWSER=webkit` benötigen die jeweiligen
Playwright-Browser. Die Tests ersetzen den Katalog und den Modellabruf
durch lokale Fixtures. Sie verwenden die gebauten Wasm-Module und OPFS.

### Belastungs- und Kompatibilitätsprüfung (AP7)

Die [Anleitung](../../tools/opfs-probe/README.md#ap7-mit-live-modellen-und-grossen-dateien)
erklärt die getrennten Live- und Lasttests. Der
[Messbericht](web-shell-ap7.md) beschreibt Daten, Prüfkriterien und Grenzen.

### IQL-Terminal (AP8–16)

Der AP6-Build erzeugt jetzt das IQL-Terminal. Beide benachbarten
Composite Builds sind nötig. Bei abweichendem Node im Gradle-Daemon
`-PnodeExecutable=/absoluter/pfad/zu/node` für Node 24.22.0 setzen.
Nach Änderungen am Sprachkern zuerst das XTF-Wasm-Modul neu bauen.
Die [Prüfbefehle](../../tools/opfs-probe/README.md#iql-im-terminal)
trennen lokale Beispiele, Live-Mirror, Last und SQL-Regressionen.

Für den direkten [Vergleich mit der JVM](web-shell-iql.md#direktvergleich-mit-der-jvm)
in `tools/opfs-probe` mit Java 25, Node 24 und installierten Playwright-Browsern
`npm run test:parity` ausführen. Der Befehl baut zuerst den Wasm-Host, erzeugt
die JVM-Referenz neu und prüft Chromium. Anschliessend dieselben Daten mit
`BROWSER=firefox node --test shell/parity.test.js` und
`BROWSER=webkit node --test shell/parity.test.js` prüfen. Währenddessen
die Referenz nicht neu erzeugen.
