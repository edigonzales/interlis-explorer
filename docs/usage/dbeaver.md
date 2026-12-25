# INTERLIS Object Explorer in DBeaver CE

Der Verbindungstyp **INTERLIS** öffnet lokale XTF-2.3- und XTF-2.4-FULL-Lieferungen
schreibgeschützt. Im **Database Navigator** erscheinen Modelle, Topics,
Klassen und Assoziationen mit ihren effektiven Attributen und Rollen in
Modellreihenfolge. Die Zahl neben einer Klasse zählt ihre direkt gespeicherten
Objekte. Der **INTERLIS Object Inspector** zeigt die Daten der ausgewählten
IQL-Ergebniszeile.

## Bauen

Verwende ein Java-25-JDK (`JAVA_HOME`) und [DBeaver CE 26.2.4](https://dbeaver.io/files/26.2.4/)
für deine Plattform. Auch DBeaver muss mit Java 25 laufen. Die macOS-ARM64-Ausgabe
bringt Temurin 25.0.5 mit. Der Gradle-Wrapper verwendet den Equinox-p2-Publisher
aus CE 26.2.4 (`org.eclipse.equinox.p2.publisher.eclipse`); eine separate
Eclipse-Installation ist nicht nötig.

```sh
./gradlew -PdbeaverHome=/absolute/path/to/dbeaver \
  :interlis-dbeaver:pluginTest :interlis-dbeaver:p2Repository
```

`dbeaverHome` ist das Verzeichnis mit `plugins/` und `configuration/`, auf
macOS z. B. `/Applications/DBeaver.app/Contents/Eclipse`. Der Build liest die
Target-Plattform. Die Ausgabe für die Installation ist
`interlis-dbeaver/build/repository/`. `pluginTest` prüft Konfiguration,
Import, Navigator-Metadaten, IQL-Vorschläge, Sitzungswechsel und typisierte
IQL-Ergebnisse mit dem gepackten Bundle und dem Equinox-Framework der
Target-Plattform. Er prüft auch die Zuordnung von Wertpfaden zur
Inspektionshierarchie, Referenzen und Rollen, den Verlauf sowie das
Verwerfen verspäteter und erfolgloser Ladevorgänge.

## Isoliert installieren und starten

Entpacke eine frische Kopie von CE 26.2.4 unter `build/dbeaver-test/`.
Verwende die Konfiguration dieser Kopie und einen eigenen Workspace. Auf
macOS beispielsweise, aus dem Repo-Root:

```sh
testdir="$PWD/build/dbeaver-test"
app="$testdir/DBeaver.app"
mkdir -p "$testdir/home" "$testdir/workspace"
open -n -a "$app" --args \
  -configuration "$app/Contents/Eclipse/configuration" \
  -data "$testdir/workspace" -user "$testdir/home" \
  --launcher.appendVmargs -vmargs "-Duser.home=$testdir/home"
```

Auf anderen Plattformen verwende den Launcher der entpackten Kopie mit
demselben `-data`- und `-user`-Prinzip und deren `configuration/`.
Falls die Kopie keine Java-25-Laufzeit mitbringt, gib vor `-vmargs`
zusätzlich `-vm /absoluter/pfad/zum/jdk-25/bin/java` an.

1. **Help → Install New Software → Add → Local** öffnen und
   `interlis-dbeaver/build/repository/` wählen. **INTERLIS Object Explorer**
   auswählen, die Installation abschliessen und DBeaver neu starten.
2. Unter **About DBeaver → Installation Details → Plug-ins** die Bundle-ID
   `guru.interlis.dbeaver` und Version `0.1.0` kontrollieren. Unter
   **Installation Details → Configuration** `java.version` (25) sowie
   `osgi.install.area` und `osgi.instance.area` (Testkopie) prüfen.

Für die Wiederholung nach Codeänderungen zuerst neu bauen und dann aus einer
frischen Testkopie mit eigenem Workspace installieren. Die Bootstrap-Version
bleibt `0.1.0`; die p2-Installation aktualisiert ein vorhandenes Bundle nicht
allein aufgrund geänderter JAR-Inhalte.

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

## Offline-Verbindung einrichten

1. **Database → New Database Connection** öffnen und **INTERLIS** auswählen.
2. Unter **XTF file** die lokale
   [`relations-demo.xtf`](../../testdata/reference/iox/ili24/relations-demo.xtf)
   auswählen. Unter **ILI files** die
   [`RelationsDemo.ili`](../../testdata/reference/iox/ili24/RelationsDemo.ili)
   hinzufügen. **Repository URLs** leer lassen. Es werden keine Treiberdateien
   und keine DuckDB-Spatial-Installation heruntergeladen.
3. Mit **Finish** speichern, die Verbindung öffnen und `RelationsDemo → Data`
   aufklappen. Dort stehen `Parent (1)`, `Item (2)` sowie `Link` und `Review`.
   `Item` enthält `title` und `details`; `Review` enthält die Rollen `subject`
   und `reviewer` sowie das Attribut `remark`.
4. Für INTERLIS 2.3 verwende
   [`identity.xtf`](../../testdata/reference/iox/ili23/identity.xtf) mit
   [`Reference23.ili`](../../testdata/reference/iox/ili23/Reference23.ili).
   `Reference23 → Records → Item (2)` enthält `code` und `details`.

Unter **ILI files** und **Model directories** steht je ein Pfad pro Zeile.
Relative Modellpfade beziehen sich auf den Ordner der XTF-Datei. Explizite
ILI-Dateien sind Compilerwurzeln. Modellverzeichnisse liefern nicht rekursiv
Kandidaten für die Modelle im XTF-Kopf und für fehlende Imports. **Repository URLs**
nimmt bei Bedarf pro Zeile eine HTTP-, HTTPS- oder `file:`-Basis-URL mit
`ilimodels.xml` auf. Diese Quellen werden in der angegebenen Reihenfolge
über die Beschaffungsrichtlinie des gemeinsamen Hosts verwendet.

DBeaver speichert die Einstellungen je Verbindung im Workspace. Beim Öffnen
importiert ein DBeaver-Hintergrundjob die Lieferung in einen temporären Store;
erst der vollständige Import erscheint im Navigator. Während des Öffnens lässt
sich der Import über DBeavers Fortschrittsanzeige abbrechen. Beim Trennen wird
der Store nach Abschluss seiner laufenden Zugriffe geschlossen und gelöscht.
Andere Verbindungen bleiben offen. Nach **Reconnect** oder einem Neustart
wird die gespeicherte Quelle erneut importiert.

## IQL-Skripte schreiben

1. Im **Database Navigator** eine INTERLIS-Verbindung oder einen ihrer
   Einträge rechts anklicken und **New IQL Script** wählen. Wähle einen
   neuen Dateinamen mit der Endung `.iql`. Bei einer Klasse enthält die Datei
   direkt `SELECT *` mit dem vollständig qualifizierten Klassennamen.
2. Der **IQL Editor** öffnet sich mit der gewählten Verbindung. Vorhandene
   `.iql`-Dateien lassen sich über **File → Open File** öffnen. Wähle dort im
   Editor unter **INTERLIS connection** die gewünschte Verbindung. Die
   Zuordnung gilt für den offenen Editor und kann jederzeit gewechselt werden.
3. **Ctrl+Space** zeigt Vorschläge mit Beschreibungen. Nach `->` öffnen sie
   automatisch. **Enter** übernimmt den markierten Vorschlag. Ist die
   Verbindung getrennt, bleibt der Text editierbar; Modellvorschläge sind
   erst nach dem erneuten Verbinden verfügbar.
4. Speichere mit **File → Save** (`Ctrl+S`, auf macOS `⌘S`).

## IQL ausführen und Ergebnisse filtern

Wähle eine offene INTERLIS-Verbindung. **Run IQL** oder **Ctrl+Enter**
im Editor (auf macOS **⌘Enter**) führt den markierten Text aus. Ohne
Markierung wird das ganze Dokument in der [IQL-Sprache](iql.md)
ausgeführt. Bei einem IQL-Fehler markiert der Editor den betroffenen
Abschnitt im Dokument und zeigt die Originalmeldung unter dem Raster.

Das schreibgeschützte DBeaver-Raster zeigt eine Vorschau von bis zu
1’000 Zeilen. Der Status meldet, wenn weitere Zeilen abgeschnitten wurden.
Textvorschauen sind auf 2’048 UTF-16-Codeeinheiten plus Auslassungszeichen
begrenzt. Zahlen bleiben als Dezimalwerte erhalten. Struktur- und
Geometriewerte erscheinen als Kurzvorschau. Fehlende Werte und
Projektionsfehler sind von NULL unterscheidbar.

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
