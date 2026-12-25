# Arbeitsregeln für interlis-explorer

- Vor Änderungen Branch, Index und Arbeitsbaum prüfen. Fremde Änderungen
  erhalten. Keine Veröffentlichung ohne konkreten Auftrag.
- Lies die [Architektur](docs/architecture.md) und die betroffenen
  [Verträge](docs/contracts/explorer.md). Produktionscode und API-Namen sind
  Englisch. Halte öffentliche Verträge, Javadoc, Verbraucher, Beispiele und
  Tests zusammen aktuell. Inkompatible Änderungen explizit versionieren.
- Modellsemantik kommt aus dem Compiler-SDK. Erhalte effektive Attributreihenfolge,
  Typen, Rollen, Assoziationsvorkommen und die Herkunft von Zeilen und Zellen.
  Teste IQL-Änderungen mit dem Skill `explorer-iql`.
- Sitzungen besitzen ihre temporären Ressourcen. Schliesse Cursor vor der Sitzung.
  Import und Einzelobjektprüfung laufen ausserhalb des UI-Threads. Späte
  Ergebnisse einer alten Sitzung verwerfen. Die Prüfung nutzt den ursprünglichen
  Basket. Keine zusätzliche Gruppierung oder Umsortierung in der Inspektion.
- Swing bleibt einfach und visuell zurückhaltend. Verschachtelte Werte erscheinen
  an ihrer Attributposition. DBeaver verwendet die nativen Ansichten und das
  vorhandene Raster. Für Bundle, Installation und Updates siehe `dbeaver-plugin`.
- Verwende den Wrapper mit Java 25, explizite Gradle-Abhängigkeiten und JPMS.
  Wähle die kleinste aussagekräftige Testauswahl aus der [Buildanleitung](docs/development/build.md).
  Prüfe fachliche Ergebnisse und Isolation. Nenne ausgelassene Prüfungen.
  Testfälle liegen direkt in JUnit und in ILI-/XTF-Dateien. Keine Testregister.
- SDK-Snapshots und die Update-Site veröffentlicht nur die [CI](docs/development/ci.md)
  nach erfolgreichem Push auf main. Installationsversuche ausschliesslich in
  einer isolierten Testinstanz durchführen.
