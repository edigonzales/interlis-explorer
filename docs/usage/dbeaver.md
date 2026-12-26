# INTERLIS Object Explorer in DBeaver CE

Der Verbindungstyp **INTERLIS** öffnet lokale XTF-2.3- und XTF-2.4-FULL-Lieferungen
schreibgeschützt. Im **Database Navigator** erscheinen Modelle, Topics,
Klassen und Assoziationen mit ihren effektiven Attributen und Rollen in
Modellreihenfolge. Die Zahl neben einer Klasse zählt ihre direkt gespeicherten
Objekte. Der **INTERLIS Object Inspector** zeigt die Daten der ausgewählten
IQL-Ergebniszeile.

Das [Tutorial mit Screenshots](dbeaver-tutorial.md) führt vom Öffnen einer
XTF-Datei bis zur IQL-Abfrage und zum Verfolgen einer Referenz.

## Installation über eine Update-Site

Öffne unter Java 25 in DBeaver CE 26.2.4 **Help → Install New Software → Add**.
Wähle **Archive** für das entpackte CI-Artefakt mit dem darin enthaltenen
`interlis-dbeaver-*.zip` oder **Local** für den Ordner `interlis-dbeaver/build/repository`.
Für Online-Updates verwende die [Update-Site](https://edigonzales.github.io/interlis-explorer/)
mit der Adresse `https://edigonzales.github.io/interlis-explorer/`.
Blende bei leerer Liste die Gruppierung nach Kategorien aus.
Wähle **INTERLIS Object Explorer**, prüfe die angezeigte Quelle und starte
DBeaver nach der Installation neu. Unter **Help → Check for Updates**
kannst du später eine neuere Version von derselben Site beziehen.

## Bauen

Verwende ein Java-25-JDK (`JAVA_HOME`). Für die Plugin-Aufgaben bezieht der
Gradle-Wrapper DBeaver CE 26.2.4 für die erkannte Plattform einmalig vom
GitHub-Release, prüft die im Build hinterlegte SHA-256-Summe und entpackt das
Target unter `build/dbeaver-target/26.2.4/`. Alternativ kann eine vorhandene
CE-26.2.4-Installation mit `-PdbeaverHome=/absolute/path/to/dbeaver` oder
`DBEAVER_HOME` als Target dienen. `dbeaverHome` ist das Verzeichnis mit
`plugins/` und `configuration/`, auf macOS z. B.
`/Applications/DBeaver.app/Contents/Eclipse`. Andere Versionen werden
abgelehnt. Eclipse ist weder für den Build noch für Tests nötig.

```sh
./gradlew :interlis-dbeaver:pluginTest :interlis-dbeaver:p2Repository
```

Die Ausgabe für die Installation ist `interlis-dbeaver/build/repository/`.
`pluginTest` prüft Konfiguration, Import, Navigator-Metadaten, IQL-Vorschläge,
Sitzungswechsel und typisierte IQL-Ergebnisse mit dem gepackten Bundle und dem
Equinox-Framework der Target-Plattform. Er prüft auch die Zuordnung von
Wertpfaden zur Inspektionshierarchie, Referenzen und Rollen, den Verlauf sowie
das Verwerfen verspäteter und erfolgloser Ladevorgänge.

## Isoliert installieren und starten

Die Plugin-Aufgaben installieren und starten das Feature in einer isolierten
Testinstanz unter `build/dbeaver-test/`:

```sh
./gradlew :interlis-dbeaver:installTestInstance
./gradlew :interlis-dbeaver:runTestInstance
```

`installTestInstance` baut das p2-Repository, kopiert das Target als frische
App-Kopie (`build/dbeaver-test/DBeaver.app` auf macOS, `build/dbeaver-test/dbeaver`
auf anderen Plattformen), installiert das Feature mit dem Equinox-p2-Director
und prüft den Eintrag in `bundles.info`. `runTestInstance` installiert den
aktuellen Stand auf dieselbe Weise und startet die Testinstanz danach mit
eigener Konfiguration, eigenem Workspace (`build/dbeaver-test/workspace`),
Home (`build/dbeaver-test/home`) und Temp-Verzeichnis (`build/dbeaver-test/tmp`).
Die persönliche DBeaver-Installation bleibt unberührt.

Workspace und Home bleiben bei erneuten Läufen erhalten, damit Verbindungen
bestehen bleiben. Die App-Kopie wird dagegen jedes Mal frisch ersetzt, weil die
p2-Installation ein bereits installiertes Bundle `0.1.0` nicht allein aufgrund
geänderter JAR-Inhalte aktualisiert. Schliesse die Testinstanz vor einem
erneuten Lauf; zum vollständigen Zurücksetzen lösche `build/dbeaver-test/`.
Die Installationsausgabe steht in `build/dbeaver-test/install.log`, DBeaver
schreibt seine Logs in den Workspace.

Alternativ lässt sich `interlis-dbeaver/build/repository/` in einer eigenen
Testkopie über **Help → Install New Software → Add → Local** installieren.
Kontrolliere unter **About DBeaver → Installation Details → Plug-ins** die
Bundle-ID `guru.interlis.dbeaver` und die gebaute Version (lokal standardmässig `0.1.0`). Unter
**Installation Details → Configuration** müssen `java.version` (25) sowie
`osgi.install.area` und `osgi.instance.area` auf die Testkopie zeigen.

### Automatischer Desktop-Test auf macOS

Mit Python 3, einem Java-25-JDK (`JAVA_HOME`) und einer frisch entpackten
DBeaver-CE-26.2.4-App mit mitgelieferter Java-Laufzeit:

```sh
python3 tools/verification/dbeaver-desktop-smoke.py /pfad/zu/DBeaver.app
```

Der Prüflauf baut das p2-Repository, installiert das Feature in einer
frischen Kopie unter `build/dbeaver-desktop-smoke.*` und verbindet und trennt
`RelationsDemo` über DBeavers Kommandozeile. Nach erfolgreichem Lauf und
beendetem DBeaver-Prozess löscht er seine Testkopie. Bei einem Fehler bleibt
sie mit Workspace und Logs am ausgegebenen Pfad für die Fehlersuche erhalten.
Die als Target verwendete App und manuell angelegte Testkopien bleiben erhalten.

## XTF-Verbindung einrichten

1. **Database → New Database Connection** öffnen und **INTERLIS** auswählen.
2. Im Abschnitt **XTF file** unter **Path** die lokale
   [`relations-demo.xtf`](../../testdata/reference/iox/ili24/relations-demo.xtf)
   auswählen. Der Explorer liest die Modellnamen aus dem Header und findet
   [`RelationsDemo.ili`](../../testdata/reference/iox/ili24/RelationsDemo.ili)
   im selben Ordner. Es werden keine Treiberdateien und keine
   DuckDB-Spatial-Installation heruntergeladen.
3. **Check XTF** liest nur den Header und zeigt die erkannten Modellnamen.
   Dabei werden keine Modelle heruntergeladen und keine Daten importiert.
   **Test Connection** führt dagegen den vollständigen Verbindungsaufbau mit
   Import aus; für den schnellen Headercheck ist dieser Schritt nicht nötig.
4. Mit **Finish** speichern, die Verbindung öffnen und `RelationsDemo → Data`
   aufklappen. Dort stehen `Parent (1)`, `Item (2)` sowie `Link` und `Review`.
   `Item` enthält `title` und `details`; `Review` enthält die Rollen `subject`
   und `reviewer` sowie das Attribut `remark`.
5. Für INTERLIS 2.3 verwende
   [`identity.xtf`](../../testdata/reference/iox/ili23/identity.xtf). Das Modell
   [`Reference23.ili`](../../testdata/reference/iox/ili23/Reference23.ili) liegt daneben.
   `Reference23 → Records → Item (2)` enthält `code` und `details`.

Der Abschnitt **Model sources** erklärt die feste Reihenfolge der Modellsuche:
**XTF-Ordner → zusätzliche Suchorte → `https://models.interlis.ch/`**.
Das öffentliche Repository ist fest als letzte Quelle konfiguriert. Fehlende
lokale Modelle können deshalb Netzwerkzugriffe auslösen.

**Show model source options** öffnet die Einstellungen für abweichende Fälle.
Beim Bearbeiten einer gespeicherten Verbindung mit zusätzlichen Suchorten
oder expliziten ILI-Dateien ist der Bereich bereits aufgeklappt:

- **Extra model sources** nimmt je Zeile einen lokalen Ordner, eine
  `https:`-, `http:`- oder `file:`-Repository-URL oder einen direkten XML-Index
  entgegen. Der Explorer sucht in Listenreihenfolge. Ein Ordner ohne
  `ilimodels.xml` wird direkt und nicht rekursiv nach `.ili`-Dateien durchsucht.
  Relative Pfade beziehen sich auf den XTF-Ordner. Die Liste darf leer bleiben.
- **Explicit ILI files** legt konkrete Compilerwurzeln fest, eine pro Zeile.
  Falls deren Imports in einem anderen Ordner liegen, kann dieser als
  Suchort ergänzt werden.

Bei gespeicherten Verbindungen werden bisher getrennte Modellverzeichnisse
und Repository-URLs als zusätzliche Suchorte übernommen. Auch für diese
Verbindungen gelten der XTF-Ordner als erste und das öffentliche Repository
als letzte Quelle.

DBeaver speichert die Einstellungen je Verbindung im Workspace. Beim Öffnen
importiert ein DBeaver-Hintergrundjob die Lieferung in einen temporären Store;
erst der vollständige Import erscheint im Navigator. Während des Öffnens lässt
sich der Import über DBeavers Fortschrittsanzeige abbrechen. Beim Trennen wird
der Store nach Abschluss seiner laufenden Zugriffe geschlossen und gelöscht.
Andere Verbindungen bleiben offen. Nach **Reconnect** oder einem Neustart
wird die gespeicherte Quelle erneut importiert.

## IQL-Skripte schreiben

Zum direkten Einstieg eine Klasse wie `Item (2)` auswählen und im Kontextmenü
**Browse objects** wählen. Der Editor öffnet eine ungespeicherte IQL-Abfrage
und zeigt ihre Ergebnisse sofort. Zum Aufbewahren der Abfrage **File → Save**
verwenden und im Dialog einen Workspace-Ordner und einen `.iql`-Dateinamen wählen.
Beim Aufklappen der Klasse zeigt der Navigator ihre Modellstruktur.

1. Im **Database Navigator** eine INTERLIS-Verbindung oder einen ihrer
   Einträge rechts anklicken und **New IQL Script** wählen. Wähle einen
   neuen Dateinamen mit der Endung `.iql`. Bei einer Klasse enthält die Datei
   direkt `SELECT *` mit dem vollständig qualifizierten Klassennamen.
2. Der **IQL Editor** öffnet sich mit der gewählten Verbindung. Vorhandene
   `.iql`-Dateien lassen sich über **File → Open File** öffnen. Wähle dort im
   Editor unter **INTERLIS connection** die gewünschte Verbindung. Die
   Zuordnung gilt für den offenen Editor und kann jederzeit gewechselt werden.
3. Nach einer kurzen Tipp-Pause erscheinen passende Vorschläge mit Beschreibungen.
   Schreibe die `FROM`-Zeile mit ihrem Alias zuerst, damit z. B. `i->` aufgelöst
   werden kann. **Enter** übernimmt den markierten Vorschlag; **Esc** schliesst
   die Liste. **Suggest** oder **Ctrl+Space** ruft dieselben Vorschläge auch ohne
   Textänderung auf. Auf macOS kann das Betriebssystem `Ctrl+Space` abfangen.
   Schlüsselwörter und eingebaute Funktionen sind auch ohne Verbindung verfügbar;
   Vorschläge für Modelle, Klassen und Attribute brauchen eine offene Verbindung.
4. Speichere mit **File → Save** (`Ctrl+S`, auf macOS `⌘S`).

### Schriftart und Schlüsselwörter

Der IQL-Editor und der SQL-Editor verwenden dieselbe DBeaver-Schrifteinstellung.
Schriftart und Grösse änderst du unter **Preferences → User Interface → Appearance →
Colors and Fonts → DBeaver Fonts → Monospace font** (auf macOS öffnet **⌘,**
die Einstellungen). Das Ergebnisraster verwendet eine eigene Schrift.

**Editors → SQL Editor → Formatting → Use bold font for keywords** steuert
die Fettschrift der Schlüsselwörter auch in IQL. Eine abweichende Einstellung
der ausgewählten Verbindung hat wie im SQL-Editor Vorrang. Änderungen an
der Option sind in bereits geöffneten IQL-Editoren sichtbar.

## IQL ausführen und Ergebnisse filtern

Wähle eine offene INTERLIS-Verbindung. **Run IQL** oder **Ctrl+Enter**
im Editor (auf macOS **⌘Enter**) führt den markierten Text aus. Ohne
Markierung wird das ganze Dokument in der [IQL-Sprache](../iql/index.adoc)
ausgeführt. Bei einem IQL-Fehler markiert der Editor den betroffenen
Abschnitt im Dokument und zeigt die Originalmeldung unter dem Raster.

Das schreibgeschützte DBeaver-Raster zeigt eine Vorschau von bis zu
1’000 Zeilen. Der Status meldet, wenn weitere Zeilen abgeschnitten wurden.
Textvorschauen sind auf 2’048 UTF-16-Codeeinheiten plus Auslassungszeichen
begrenzt. Zahlen bleiben als Dezimalwerte erhalten. Struktur- und
Geometriewerte erscheinen als Kurzvorschau. Nicht übertragene Werte erscheinen
wie berechnetes NULL als graues `[NULL]`. Der Tooltip **Not present in the XTF file**
kennzeichnet nur nicht übertragene Werte. Explizit undefinierte Werte und
Projektionsfehler behalten ihre eigene Anzeige. `IS MISSING` und `STATE(...)`
unterscheiden weiterhin die Transferzustände.

Ein Klick auf einen Spaltentitel sortiert die Vorschau. **Filter preview**
filtert die geladenen Zeilen nach dem angezeigten Zelltext. Sortierung und
Filter ändern den Abfragetext nicht und lesen keine weiteren Zeilen nach. Die
Objektherkunft einer Zeile bleibt erhalten, soweit die Abfrage eine
eindeutige Herkunft liefert. Aggregate können ohne Objektherkunft erscheinen.

Die Ausführung läuft im Hintergrund mit einem JDBC-Timeout von 60 Sekunden
pro Anweisung. **Cancel** oder DBeavers Fortschrittsanzeige bricht den
laufenden Job ab. Nach einem Abbruch kannst du erneut ausführen. Eine
Textänderung, ein Verbindungswechsel oder eine neue Ausführung verwirft die
bisherige Vorschau.

## Ein Objekt inspizieren

Wähle im IQL-Raster eine einzelne Zeile und klicke **Open in Object Inspector**.
Die dockbare Ansicht folgt danach der Zeilenauswahl des aktiven IQL-Editors,
auch nach Sortierung oder Filterung. Im Kopf stehen Klasse und Identität.
**Attribute** und **Value** zeigen die effektive Modellreihenfolge und die
ursprünglichen Transferwerte. Öffne oder schliesse Strukturen, LIST und BAG
am Dreieck oder mit Pfeil rechts bzw. links. Bereits geladene Werte lassen
sich ohne weiteren Zugriff auf die Lieferung aufklappen.

Nicht übertragene Werte erscheinen wie im Raster als graues `[NULL]` mit dem
Tooltip **Not present in the XTF file**. Explizit undefinierte Werte erscheinen
als **Undefined**.

Hat die Zeile einen Wertpfad, etwa nach `EXPAND` einer LIST, öffnet der
Inspektor die Vorfahren und markiert den passenden Eintrag. Ohne passenden
Eintrag bleibt das Objekt ohne Detailmarkierung sichtbar. Nach den Attributen
folgen die Assoziationsvorkommen mit Rollen und Linkattributen. Die Ansicht
meldet, wenn mehr als 100 Beziehungen vorhanden sind.

## Referenzen und Rollen verfolgen

Erreichbare Ziele stehen in Linkfarbe. Klicke auf den Wert in **Value** oder
markiere die Referenz bzw. Rolle und drücke **Enter**. Das Ziel öffnet sich
im selben Inspektor. Fehlende oder mehrdeutige Ziele bleiben mit ihrem
übertragenen Wert sichtbar und können nicht geöffnet werden.

**Back** und **Forward** stellen Aufklappzustand und Detailauswahl jedes
Besuchs wieder her. Nach einem erfolgreichen neuen Sprung entfällt der
bisherige Vorwärtszweig. Bei Fehler oder Abbruch bleiben der letzte Besuch
und sein Verlauf erhalten. Das Skript und die Rasterauswahl ändern sich
dabei nicht.

Mit der Beispieldatei `relations-demo.xtf` kannst du bei `i1` unter
**details → owner** zu `p1` springen. Dort führen **Link → items** und
**Review → subject** zurück zu `i1`. Bei `i2` bleibt `p404` ohne Sprungziel.

Eine andere Ergebniszeile beginnt einen neuen Verlauf. Ein neues Resultat,
ein Sitzungswechsel oder eine Trennung verwirft den bisherigen Verlauf und
ausstehende Sprünge. Ohne Auswahl oder eindeutige Herkunft (z. B. bei
einem Aggregat) leert sich die Ansicht. Nach erneutem Öffnen folgt sie
wieder der aktuellen Rasterauswahl.
