# CI und Auslieferung

Der [Workflow](../../.github/workflows/ci.yml) prüft Pull Requests, Pushes
auf `main` und manuelle Läufe unter Linux mit Java 25. Er führt die
JVM- und Plugin-Tests aus, installiert das Feature in einer isolierten Kopie,
prüft die Versionsausgabe der entpackten Swing-Anwendung und archiviert
beide ZIPs. Die ZIP-Datei für DBeaver enthält das p2-Repository direkt an
ihrer Wurzel.

## IQL-Sprachhandbuch

Der Job `iql-docs` läuft bei jedem Pull Request, Push auf `main` und manuellen
Start parallel zu `check`. Ein Fehler markiert den Lauf als fehlgeschlagen.
Die Veröffentlichung des SDK und der DBeaver-Update-Site bleibt vom
Erfolg des Jobs `check` abhängig. Das Handbuch wird nicht veröffentlicht.

Nach einem erfolgreichen Dokumentationsbuild unter **Artifacts** das
Archiv `iql-docs` herunterladen und vollständig entpacken. Die Datei
`index.html` im Hauptverzeichnis führt zum Handbuch. Das PDF liegt
neben dem HTML-Handbuch unter `iql/<Zweig>/`. Schriften, Diagramme und
Suchindex bleiben über die relative Verzeichnisstruktur erreichbar.

Der Job holt die vollständige Git-Historie für das Änderungsdatum. Bei
einem Checkout ohne Zweig legt er für Biblios einen lokalen Zweig am
ausgecheckten Commit an. So bleibt bei Pull Requests der geprüfte
Merge-Commit erhalten. Die CI baut Biblios aus einem festen Thoth-Commit
mit Java 17. Anschliessend verwendet sie Java 25 und Python 3.12 für den
[Handbuch-Build](iql.md). Der Job installiert DuckDB Spatial und führt
die SDK-Tests selbst aus, damit alle Beispiele aus demselben Lauf stammen.

## Einmalige Einrichtung

Im GitHub-Repository unter **Settings → Pages** GitHub Actions als Quelle
wählen und das Deployment für `main` zulassen. Für das SDK in der auf den Branch `main` beschränkten Umgebung
`jvm-snapshots` die Actions-Secrets
`SOGEO_MAVEN_USERNAME` und `SOGEO_MAVEN_PASSWORD` mit Schreibrecht für Snapshots
einrichten. Die optionalen Mirror-Secrets heissen `SOGEO_MAVEN_MIRROR_USERNAME`
und `SOGEO_MAVEN_MIRROR_PASSWORD`. In den Checkout gehören keine Zugangsdaten.

## Veröffentlichungen

Nur ein Push auf `main` führt nach erfolgreicher Prüfung in `check` zur Veröffentlichung.
Die CI schreibt das SDK einschliesslich Quellen, POM und Gradle-Metadaten
nach `https://jars.sogeo.services/snapshots/`. Anschliessend stellt GitHub
Pages denselben p2-Inhalt bereit wie das ZIP. Die Läufe für `main` werden
nacheinander abgearbeitet. Bei Wiederholungen verhindert ein Vergleich
mit dem aktuellen Commit von `main`, dass alte Pakete zurückgespielt werden.

Die p2-Version besteht aus der Basisversion und dem Qualifier, beispielsweise
`0.1.0.b0000000042_001` für Lauf 42, Versuch 1. Die feste Breite erhält
die Reihenfolge. Feature, Verweis auf das Plugin und Bundle müssen übereinstimmen.
Lokale Tests dürfen die öffentliche Site und die persönliche DBeaver-Installation
nicht verändern.

## Update prüfen

In einer isolierten Kopie eine frühere Ausgabe installieren, die Verbindung
aus der [Anleitung](../usage/dbeaver.md) speichern und die Abfrage aus dem
[README](../../README.md) ausführen. Eine höhere Version mit `p2Zip` bauen,
die lokale Site in derselben Kopie aktualisieren und die installierte Version
kontrollieren. Nach dem Neustart müssen dieselbe Verbindung und beide
Ergebniszeilen vorhanden sein. Die Aufgabe `installTestInstance` ersetzt die
App-Kopie und eignet sich nur für die Erstinstallation.
