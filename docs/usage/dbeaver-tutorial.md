# Tutorial: XTF in DBeaver erkunden

Dieses Tutorial öffnet eine kleine INTERLIS-Lieferung, zeigt ihre Objekte
mit IQL und verfolgt eine Referenz. Die Screenshots stammen aus einer
isolierten DBeaver-CE-26.2.4-Instanz auf macOS mit dem INTERLIS-Plugin.
Auf anderen Plattformen können Fenster und Tastenkürzel leicht abweichen.

## Vorbereitung

Baue und installiere das Plugin gemäss der [DBeaver-Anleitung](dbeaver.md#bauen).
Verwende diese beiden Dateien im selben lokalen Ordner:

- [`relations-demo.xtf`](../../testdata/reference/iox/ili24/relations-demo.xtf)
- [`RelationsDemo.ili`](../../testdata/reference/iox/ili24/RelationsDemo.ili)

Im Repository liegen sie unter `testdata/reference/iox/ili24/`.
Die Lieferung enthält zwei `Item`-Objekte, ein `Parent`-Objekt und Beziehungen.
Eine Referenz ist absichtlich nicht auflösbar.

## 1. INTERLIS-Verbindung wählen

Öffne **Database → New Database Connection**, suche nach `INTERLIS`,
wähle die Kachel und klicke **Next**.

![INTERLIS in der Verbindungsauswahl](images/dbeaver/select-interlis.png)

## 2. XTF auswählen und den Header prüfen

Wähle im Abschnitt **XTF file** neben **Path** über **Browse…** die Datei `relations-demo.xtf`.
Klicke **Check XTF**. Die Rückmeldung nennt `RelationsDemo`.

![XTF-Header und Modellquellen](images/dbeaver/check-xtf.png)

**Check XTF** liest nur den Header. Es lädt keine Modelle herunter und
importiert keine Objekte. Die Meldung bestätigt daher weder die vollständige
Lesbarkeit der Lieferung noch ihre fachliche Gültigkeit.
Der native Knopf **Test Connection** baut dagegen eine vollständige Verbindung
auf und importiert die Lieferung.

Der Abschnitt **Model sources** erklärt die feste Suchreihenfolge:

1. Ordner der XTF-Datei;
2. **Extra model sources**, sofern eingetragen, in Listenreihenfolge;
3. `https://models.interlis.ch/` als letzte Quelle.

Für dieses Beispiel bleiben **Extra model sources** und **Explicit ILI files**
leer: `RelationsDemo.ili` liegt neben der XTF-Datei. Über
**Show model source options** lassen sich die im Bild aufgeklappten Optionen
ein- und ausblenden. Explizite ILI-Dateien sind nur nötig, wenn du bestimmte
Modelldateien vorgeben möchtest.

Klicke **Finish** und öffne die gespeicherte Verbindung. Jetzt werden die
Modelle aufgelöst und die Daten im Hintergrund importiert.

## 3. Objekte aus dem Navigator öffnen

Klappe links unter **Connections** (Database Navigator)
`relations-demo.xtf → RelationsDemo → Data` auf.
`Parent (1)` enthält ein Objekt, `Item (2)` zwei.
Beim Aufklappen einer Klasse siehst du ihre Attribute und Rollen.

Wähle **Item (2)** und dann im Kontextmenü **Browse objects**.

![Die ausgewählte Klasse Item (2) unter RelationsDemo → Data](images/dbeaver/browse-objects.png)

Der IQL-Editor führt die folgende Abfrage sofort aus. Das abschliessende
Semikolon ist optional.

```sql
SELECT *
FROM RelationsDemo.Data.Item;
```

![IQL-Abfrage mit zwei Ergebniszeilen](images/dbeaver/iql-results.png)

Die beiden Zeilen enthalten die Titel `Item with relationships` und
`Item with an unresolved reference`. `details` ist ein Strukturwert.
**Filter preview** filtert die bereits geladenen Zeilen; **Run IQL** führt
den Abfragetext erneut aus. Die Vorschau zeigt höchstens 1’000 Zeilen.

## 4. Ein Objekt und seine Referenz ansehen

Wähle die erste Ergebniszeile und klicke **Open in Object Inspector**.
Klappe dort **details** auf. Der Kopf zeigt `RelationsDemo.Data.Item — TID i1`,
unter `details` steht die Referenz **owner → TID p1**.

![Objekt i1 mit aufgeklappter Referenz owner](images/dbeaver/object-inspector.png)

Klicke auf das blaue **TID p1**. Der Inspektor zeigt nun das Zielobjekt:

![Referenzziel Parent mit TID p1](images/dbeaver/reference-target.png)

**Back** führt zu `i1` zurück und stellt dessen Aufklappzustand wieder her.
Unter den Attributen stehen die Beziehungen **Link** und **Review** mit
ihren Rollen. Bei der zweiten Ergebniszeile (`i2`) verweist `owner` auf
`p404`: Der übertragene Wert bleibt sichtbar, besitzt aber kein Sprungziel.

## 5. IQL-Vorschläge verwenden

Ersetze den Editorinhalt zunächst durch:

```sql
SELECT
FROM RelationsDemo.Data.Item i
```

Tippe in der ersten Zeile hinter `SELECT` ein Leerzeichen und `i->`.
Nach einer kurzen Tipp-Pause öffnet sich die Vorschlagsliste automatisch.
Die `FROM`-Zeile bindet `i` an die Klasse `Item`, sodass deren Attribute
und Rollen zur Auswahl stehen. Wenn du `ti` weitertippst, bleibt `title`
als passender Vorschlag übrig.

![IQL-Vorschläge nach i->](images/dbeaver/iql-suggestions.png)

Wähle `title` und bestätige mit **Enter**. Ergänze am Ende der zweiten
Zeile ein Semikolon.

```sql
SELECT i->title
FROM RelationsDemo.Data.Item i;
```

**Run IQL** zeigt die beiden Titel. Alternativ führt **Ctrl+Enter**
(macOS **⌘Enter**) die Abfrage aus. Ohne Textmarkierung gilt das ganze Dokument.

**Esc** schliesst die Liste. Willst du sie ohne Weitertippen erneut öffnen,
verwende **Suggest** oder **Ctrl+Space**. Auf macOS kann `Ctrl+Space` vom
System belegt sein. Schlüsselwörter und eingebaute Funktionen werden auch
ohne Verbindung vorgeschlagen. Modellvorschläge benötigen eine offene,
oben unter **INTERLIS connection** ausgewählte Verbindung.

## 6. Abfrage aufbewahren und Verbindung schliessen

**File → Save** (**Ctrl+S**, macOS **⌘S**) speichert die bisher ungespeicherte
Abfrage. Wähle im Dialog beispielsweise den Workspace-Ordner **General**
und den Dateinamen `Item.iql`. Über **New IQL Script** im Navigator kannst du
auch von Anfang an eine separate `.iql`-Datei anlegen.

Trenne die Verbindung mit **Disconnect**. Der temporäre Objektstore wird
geschlossen und gelöscht. Beim erneuten Öffnen wird die gespeicherte
XTF-Datei neu importiert; die gespeicherte IQL-Datei bleibt erhalten.

Weitere Beispiele stehen in der [IQL-Praxisanleitung](iql.md).
