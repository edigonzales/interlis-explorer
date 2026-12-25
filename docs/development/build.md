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
| `--include-build ../interlis-java` | Verwendet den lokalen Gradle-Build für passende INTERLIS-Koordinaten. Ohne diese Option werden die Snapshots bezogen. Nach der Umbenennung den Pfad anpassen. |
| `-PinterlisVersion=0.2.0-SNAPSHOT` | Überschreibt die INTERLIS-Version aus `gradle.properties` für SDK und Validator. |
| `--refresh-dependencies` | Prüft die verfügbaren Maven-Snapshots erneut, etwa nach einer SDK-Publikation. |
| `-PdbeaverHome=/pfad` | Vorhandenes CE-26.2.4-Target mit `plugins/` und `configuration/`. Vorrang vor `DBEAVER_HOME`. Fehlen beide, lädt Gradle das passende Archiv und prüft dessen SHA-256. |
| `-Pp2Qualifier=b0000000002_001` | Optionaler OSGi-Versionszusatz aus Buchstaben, Ziffern, Bindestrich oder Unterstrich. Ohne Zusatz gilt die Basisversion im Manifest. |
| `-PsogeoMirrorUsername` und `-PsogeoMirrorPassword` | Optionales Paar für den Maven-Mirror. Privat über Gradle-Benutzereinstellungen oder CI-Secrets setzen. |

Bei einem fehlgeschlagenen Test oder Build liefert Gradle einen Fehlercode.
Die [CI](ci.md) veröffentlicht dann keine neuen Pakete.

## Beispiel für die lokale Entwicklung

```sh
./gradlew --include-build ../interlis-java :interlis-explorer:test --tests '*ExplorerSessionTest'
```

Das SDK und die GUI verwenden JPMS. Das DBeaver-Bundle läuft in OSGi mit
privaten JARs. Ein im SDK erfolgreicher Import belegt daher noch keine
korrekte Bundle-Verdrahtung.
