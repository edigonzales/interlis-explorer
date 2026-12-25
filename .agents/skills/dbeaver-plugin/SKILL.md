---
name: dbeaver-plugin
description: Baut und prüft das INTERLIS-Plugin für DBeaver CE, seine OSGi-Abhängigkeiten, p2-Updates und isolierte Testinstallation.
---

Siehe [DBeaver](../../../docs/usage/dbeaver.md) und [CI](../../../docs/development/ci.md).
Nutze das festgelegte CE-Target. Eclipse, Gson und DBeaver kommen aus dem
Target. DuckDB und das SDK lädt das Bundle privat.

```sh
./gradlew :interlis-dbeaver:pluginTest :interlis-dbeaver:p2Zip
```

Bei Paket- oder UI-Änderungen die Testinstanz schliessen und
`:interlis-dbeaver:installTestInstance` ausführen. Die Aufgabe ersetzt die
App-Kopie. Für eine Update-Prüfung zuerst eine Verbindung zu RelationsDemo
im isolierten Workspace anlegen. Dann nur das p2-Repository mit höherem
`-Pp2Qualifier` bauen und in derselben Instanz aktualisieren. Erneutes
Installieren in eine frische Kopie belegt kein Update.

Kontrolliere Feature- und Bundle-Version sowie die Abfrage aus dem
[README](../../../README.md). Prüfe bei Navigation oder Sitzungswechsel,
dass nach einem Reconnect keine alten Daten erscheinen. Dokumentiere, ob
die Prüfung im Framework, per p2-Director oder am Desktop stattfand.
