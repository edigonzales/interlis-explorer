# IQL in der Praxis

Öffne ein XTF im Explorer oder in DBeaver und führe jeweils eine Abfrage aus.
Welche Namen du verwenden kannst, hängt vom geladenen Modell ab. Die Beispiele
sind nach Aufgabe geordnet und verwenden unterschiedliche Lieferungen.
Die [Sprachreferenz](../iql/index.adoc) legt die Regeln fest. Die
[SDK-Anleitung](explorer-sdk.md) zeigt die Ausführung aus Java.

## Erste Abfrage

Lade das [Quartiermodell](../../testdata/reference/iox/quartier/Quartier.ili)
und die [Lieferung am Rainweg](../../testdata/reference/iox/quartier/quartier.xtf).
Suche zuerst nach Gebäuden mit mehr als einem Eingang.

```sql
SELECT Name, ELEMENT_COUNT(Eingaenge) AS Anzahl
FROM Gebaeude
WHERE ELEMENT_COUNT(Eingaenge) > 1;
```

Im Raster steht der Hof mit zwei Eingängen. Um alle Gebäude zu sehen, entferne
die WHERE-Zeile und setze das optionale Semikolon hinter `Gebaeude`.
Für die Scheune ist kein Eingang erfasst, für die Linde einer.

## Ein unbekanntes Modell erkunden

Für ein unbekanntes Modell beginne mit `SHOW CLASSES WITH COUNTS;` und
`DESCRIBE Klassenname;`. Mit `PROFILE Klassenname;` siehst du, welche
Attribute tatsächlich Werte enthalten.

In der amtlichen Vermessung kannst du anschliessend nach vollständigen
Grundstücken suchen. Der Wahrheitswert des Attributs genügt als Filter.

```sql
SELECT Nummer
FROM Grundstueck
WHERE IstVollstaendig;
```

## Objektpfade

Verwende die Namen aus dem Modell. Mit `THIS` beziehst du dich auf das
aktuelle Objekt. Ein Alias wie `g` macht den Besitzer in einem Elementfilter
sichtbar. Ein Vergleich innerhalb der eckigen Klammern gilt für ein
einzelnes Element. Die äussere Zeile bleibt dabei erhalten.

Mit `->` folgst du einem Attribut, einer Struktur oder einer Rolle.
Punkte trennen Bestandteile eines Modellnamens oder Aufzählungswerts.
In der folgenden Abfrage bezeichnet `Grundstueck` die Rolle der Liegenschaft.

```sql
SELECT Grundstueck->Nummer, Flaechenmass
FROM Liegenschaft
WHERE Grundstueck->Grundstuecksart == #Liegenschaft;
```

## Mehrere Liegenschaften eines Grundstücks finden

Die folgende DMAV-Abfrage ergibt eine Zeile je Grundstück mit mehreren
Liegenschaften. `COUNT(*)` würde dagegen die Ergebniszeilen zählen.

```sql
SELECT g->Nummer, ELEMENT_COUNT(g->Liegenschaft) AS Anzahl
FROM Grundstueck g
WHERE ELEMENT_COUNT(g->Liegenschaft) > 1
ORDER BY Anzahl DESC;
```

## Fehlerhafte Verweise und Listenpositionen untersuchen

Verwende für die erste und dritte Abfrage [RelationsDemo](../../testdata/reference/iox/ili24/relations-demo.xtf)
und für die zweite [Reference24](../../testdata/reference/iox/ili24/structures-and-link.xtf).

```sql
SELECT TID(i), i->title, i->details->owner
FROM Item i
WHERE i->details->owner IS UNRESOLVED;
```

Die letzte Spalte enthält den gelieferten Schlüssel. Ein weiterer Schritt
wie `i->details->owner->title` braucht ein eindeutiges, typkompatibles Ziel.

```sql
SELECT TID(i), d->label, pos
FROM Item i EXPAND i->details AS d AT pos
WHERE d->label == "first";
```

`EXPAND` erzeugt eine Zeile je Element. `EXISTS` prüft alle Bedingungen
innerhalb der Klammern am selben Element und erhält die Zeilenzahl der
äusseren Abfrage.

```sql
SELECT p->title
FROM Parent p
WHERE EXISTS(p->items AS i WHERE i->title == "Item with relationships");
```

## Bodenbedeckung nach Kategorie zusammenfassen

```sql
SELECT ENUM_LEVEL(Bodenbedeckungsart, 2) AS Kategorie, COUNT(*) AS Anzahl
FROM Bodenbedeckung
GROUP BY ALL
ORDER BY Anzahl DESC;
```

## Aliase und berechnete Spalten

Bei der Flächenkontrolle lassen sich die beiden Ausgangswerte, ihre
Differenz und die Beurteilung nebeneinander anzeigen. Kann eine Seite
nicht berechnet werden, ergibt die Differenz NULL.

```sql
SELECT Nummer,
       Gesamtflaechenmass AS Soll,
       ELEMENT_SUM(Liegenschaft->Flaechenmass) AS Ist,
       ABS(Soll - Ist) AS Differenz,
       CASE WHEN NOT(DEFINED(Differenz)) THEN "Unvollständig"
            WHEN Differenz <= 1 [Units.m2] THEN "OK"
            ELSE "Prüfen" END AS Beurteilung
FROM Grundstueck
WHERE Beurteilung != "OK"
ORDER BY Differenz DESC;
```

Ein fehlendes Gesamtflächenmass kann modellkonform sein. Die Beurteilung
beschreibt hier allein, ob sich die beiden Flächen vergleichen lassen.

## Gebäudekennungen je Gemeinde zählen

Das folgende Beispiel liefert pro Gemeinde mit über 1’000 Gebäuden die
Anzahl Gebäude und die Anzahl unterschiedlicher vorhandener EGID.

```sql
SELECT g->BFS_Nr AS Gemeinde, COUNT(*) AS Anzahl, COUNT(DISTINCT g->EGID) AS Kennungen
FROM Gebaeude g
GROUP BY Gemeinde
HAVING Anzahl > 1000
ORDER BY Anzahl DESC;
```

## Räumliche Abfragen

Diese Beispiele setzen DuckDB Spatial voraus. Verwende für die erste
Abfrage das amtliche Ortschaftenverzeichnis. Sie sucht Postleitzahlgebiete,
die ihre zugeordnete Ortschaft nicht berühren.

```sql
SELECT z->ZIP4, z->Locality->LocalityName
FROM ZIP z
WHERE DISJOINT(z->Geometry, z->Locality->Geometry);
```

### Räumliche Beziehungen zwischen unabhängigen Objekten

```sql
SELECT TID(b), b->Bodenbedeckungsart
FROM Bodenbedeckung b
WHERE EXISTS(
    FROM Grundstueck g EXPAND g->Liegenschaft AS l
    WHERE g->Nummer == "320" AND INTERSECTS(b->Geometrie, l->Geometrie)
);
```

Die Abfrage zeigt jede betroffene Bodenbedeckung einmal, auch wenn mehrere Liegenschaften des Grundstücks 320 sie schneiden.

### Flächen vergleichen

```sql
SELECT TID(l), ABS(AREA(l->Geometrie) - l->Flaechenmass) AS Differenz
FROM Liegenschaft l
WHERE Differenz > 1
ORDER BY Differenz DESC;
```

### Messen in LV95

```sql
SELECT l->Flaechenmass, AREA(l->Geometrie) AS Berechnet
FROM Liegenschaft l
ORDER BY Berechnet DESC;
```

Welche Gebäude liegen im Umkreis von 500 Metern um den angegebenen Punkt?

```sql
SELECT g->EGID, DISTANCE(g->Geometrie, POINT(2606000, 1227500)) AS Abstand
FROM Gebaeude g
WHERE WITHIN_DISTANCE(g->Geometrie, POINT(2606000, 1227500), 500)
ORDER BY Abstand;
```

## Modellbedingungen untersuchen

Die Bedingung CH040701 aus DMAV_Grundstuecke_V1_1 lässt sich direkt in
SELECT übernehmen. Das Kürzel nach AS benennt die Ergebnisspalte.

```sql
SELECT Nummer, IstVollstaendig, Gesamtflaechenmass,
       IstVollstaendig == NOT(DEFINED(Gesamtflaechenmass)) AS CH040701
FROM Grundstueck
WHERE CH040701 IS NOT TRUE;
```

Mit `WHERE Bedingung IS NOT TRUE` siehst du auch Objekte mit unbekanntem
Prüfergebnis. `WHERE NOT(Bedingung)` zeigt nur die falschen Fälle.

### Unterschiede zwischen INTERLIS-Ausdrücken und IQL

IQL verwendet dieselben Ausdrücke über Transferplänen für INTERLIS 2.3
und 2.4. SELECT, WHERE, EXPAND und die Gruppierung bestimmen, welche
Vorkommen ausgewertet werden. Prädikate können unbekannt sein.
`ALL(items WHERE DEFINED(count))` prüft jedes Element einer Sammlung.
Beliebige externe INTERLIS-Funktionen und der Objektmengenausdruck
`ALL(Klasse)` gehören nicht zu IQL. Der Validator bleibt für die
formale Prüfung von Modellbedingungen zuständig.

## Autovervollständigung

Für Deklarationen schlägt IQL die kürzeste eindeutige Schreibweise vor.
Bei zwei Topics kann `FROM It` etwa `Data.Item` und `More.Item` anbieten.
Ist `Data.It` in mehreren Modellen möglich, umfasst die Ersetzung auch
`Data.`. Ein eindeutiges Präfix bleibt erhalten. Bei mehrdeutigen Kurznamen
in `FROM` kann die Fehlerkorrektur zusätzlich ein eindeutiges `USING`
anbieten. Dies entfällt bei bestehendem Kontext, mehreren `FROM`-Quellen,
`VIA` oder `IS OF`.

Die Vorschläge verwenden den aktuellen Modellkontext und den erwarteten
Argumenttyp. Für `INTERLIS.elementCount(` schlägt IQL bei Grundstueck
die Strukturensammlung Textposition vor. Für `INTERLIS.objectCount(`
erscheinen Liegenschaft, SelbstaendigesDauerndesRecht und Bergwerk.
Nach `INTERLIS.` erscheinen die unterstützten Standardfunktionen.
`>` leitet einen Klassennamen ein. Im zweiten Argument von
`CONVERT_UNIT` erscheinen Einheiten, nach `#` bei
`INTERLIS.inEnumRange` die Knoten der Aufzählung.
Bei allgemeinen Funktionen können auch Zwischenpfade zum Weiterführen
mit `->` erscheinen. Die Beschreibung enthält nach Möglichkeit Wertebereich,
Einheit, Typ oder Rollenziel mit Kardinalität.

Kurze Einheitennamen werden angeboten, wenn sie im aktuellen Kontext eindeutig
sind. Bei mehrdeutigen Namen erscheinen die qualifizierten Varianten. Kommentare
und Textliterale erhalten keine Vorschläge.

Vollständige frühere SELECT-Spalten liefern typisierte Aliasvorschläge.
Fehlt einer Spalte noch der Typ, etwa bei einem unbekannten Parameter,
bleiben die Modellattribute verfügbar. Die verbindliche Prüfung erfolgt
beim Binden der vollständigen Abfrage.

## Hinweise bei Abfragefehlern

IQL meldet den ersten Fehler auf Englisch. Bei einem unbekannten Namen
berücksichtigt die Suche den aktuellen Modelltyp, seine effektiven Attribute
und Rollen sowie sichtbare Aliase. Im Elementfilter gehört ein unqualifizierter
Name zum Element. Ein mehrdeutiger Klassenname benötigt die Qualifikation
mit Modell und Thema.

Für `SELECT i->details->label FROM Item i;` zeigt die Meldung die Kardinalität
der LIST an. Mit `SELECT d->label FROM Item i EXPAND i->details AS d;` entsteht
eine Zeile pro Element. Zum Filtern der Besitzer eignet sich
`WHERE EXISTS(i->details[label == "first"])`.
Bei einer Aufzählung mit Blattwerten prüft `IN #road` den ganzen Teilbaum.
Bei `ALL OF` kann auch der innere Knoten selbst ein zulässiger Wert für
`== #road` sein.

Für Tippfehler, mehrdeutige Klassennamen und unzulässige Zweigvergleiche
liefert IQL konkrete Textänderungen. Dasselbe gilt für einfache
mehrwertige Pfade und ein fehlendes `GROUP BY ALL`. Bei mehreren Bedingungen
über dieselbe Sammlung entscheidet der Autor, ob sie für dasselbe Element
gelten sollen. IQL schlägt in diesem Fall keine automatische Umformung vor.
