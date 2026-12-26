# IQL 2 im INTERLIS Object Explorer

IQL fragt eine einzelne importierte Lieferung anhand ihres Transferplans ab.
Die Einstiegsbeispiele verwenden die Modelle
[RelationsDemo](../../testdata/reference/iox/ili24/RelationsDemo.ili)
und [Reference24](../../testdata/reference/iox/ili24/Reference24.ili).
Weitere Beispiele beziehen sich auf DMAV 1.1, das amtliche
Ortschaftenverzeichnis und die Solothurner Gebäudeinformationen.
Die [Java-Anleitung](explorer-sdk.md) zeigt die Ausführung.

## Erste Abfrage

Welche Grundstücke sind vollständig? Verwende die Klassennamen und
Attribute aus dem Modell. Ein boolesches Attribut ist bereits eine Bedingung.

```sql
SELECT Nummer
FROM Grundstueck
WHERE IstVollstaendig
```

Für ein unbekanntes Modell beginne mit `SHOW CLASSES WITH COUNTS` und
`DESCRIBE Klassenname`. Mit `PROFILE Klassenname` siehst du, welche
Attribute tatsächlich Werte enthalten.

| Aufgabe | Einstieg |
|---|---|
| Ein Objekt oder seine Nachbarn untersuchen | [Objektpfade](#objektpfade) und [Identität](#quellen-identität-und-reihenfolge) |
| Mehrere Elemente desselben Besitzers prüfen | [Sammlungen](#listen-bags-und-rollen) |
| Unterkategorien auswählen | [Aufzählungen](#aufzählungen) |
| Eine Abweichung berechnen | [Aliase](#aliase-und-berechnete-spalten) und [Einheiten](#koordinaten-und-einheiten) |
| Lücken und Fehler finden | [Wertzustände](#wertzustände) und [Modellbedingungen](#modellbedingungen-untersuchen) |
| Ergebnisse zusammenfassen | [Gruppierung](#gruppierung-und-aggregate) |
| Lage und Fläche prüfen | [Räumliche Abfragen](#räumliche-abfragen) |
| Namen und Datentypen entdecken | [Modell und Daten erkunden](#modell-und-daten-erkunden) |
| Syntax nachschlagen | [Grammatik](#grammatik) und [Funktionen](#funktionsübersicht) |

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
WHERE Grundstueck->Grundstuecksart == #Liegenschaft
```

### Zum Besitzer einer Struktur zurückkehren

`PARENT` führt von einer eingebetteten Struktur genau eine Ebene zurück.
Das gilt für einzelne Strukturen, Elemente von LIST und BAG und ausgewählte
Listenpositionen. Im Elementfilter kannst du direkt `PARENT` oder
`THIS->PARENT` schreiben. Bei verschachtelten Strukturen erreichst du mit
`PARENT->PARENT` den Besitzer der äusseren Struktur.

```sql
SELECT TID(i), d->description, d->PARENT->code, i->code, pos
FROM Records.Item i
LEFT EXPAND i->details AS d AT pos
```

Für jedes vorhandene Element liefern beide Wege denselben Code. Bleibt die
Expansion leer, behält `i->code` seinen Wert. `d->PARENT->code` liefert dann
NULL ohne Zellherkunft. Dasselbe gilt für eine fehlende Listenposition.
Bei einer Expansion ohne Treffer ist der Besitzer über `d` unerreichbar.
`DEFINED(d->PARENT->code)` ergibt dann UNKNOWN. Bei einer fehlenden
Listenposition ergibt `DEFINED(i->details[3]->PARENT->code)` dagegen
FALSE, weil die Position selbst fehlt.
Bei einer Projektionsview ist der Besitzer das tatsächliche Objekt, in dem
die Struktur eingebettet ist.

Der Rückweg endet bei einem Klassenobjekt oder Link. Rollen und Referenzen
führen zu eigenständigen Objekten. Eine Struktur am Ziel hat wiederum
dieses Ziel als Besitzer. `PARENT` akzeptiert weder Index noch Filter.

Nur die exakte Schreibweise `PARENT` bezeichnet den Besitzer. Im Pfad
`d->PARENT->parent->title` ist `parent` eine gewöhnliche Rolle. Ein expliziter
Alias `PARENT` hat am Pfadanfang Vorrang. Mit `THIS->PARENT` kannst du dann
im Strukturfilter weiterhin den Besitzer ansprechen.

### Modellkontext

Ein Klassenname genügt, wenn er im Transferplan eindeutig ist. Mit dem
Topic kannst du gleichnamige Klassen unterscheiden. Der Punkt gehört zum
Namen der Deklaration, der Pfeil führt zu einem Mitglied des Objekts.

```sql
SELECT g->Nummer, l->Flaechenmass
FROM Grundstuecke.Grundstueck g
EXPAND g->Liegenschaft AS l
```

| Form | Beispiel | Voraussetzung |
|---|---|---|
| Kurzname | `Grundstueck` | Eindeutig im aktuellen Kontext |
| Topic und Name | `Grundstuecke.Grundstueck` | Eindeutig im gewählten Modell oder im gesamten Transferplan |
| Vollname | `DMAV_Grundstuecke_V1_1.Grundstuecke.Grundstueck` | Deklarierter Name im Transferplan |

`USING` ergänzt fehlende Namensteile für genau eine Anweisung. Zwischen
Kontext und Anweisung steht kein Semikolon. So wählst du bei einem
Transferplan mit den Gefahrenkartenmodellen LV03 und LV95 gezielt LV95.

```sql
USING Hazard_Mapping_LV95_V1_3
SELECT h->main_process, h->hazard_level, COUNT(*) AS Anzahl
FROM hazard_mapping.hazard_area h
GROUP BY ALL
ORDER BY Anzahl DESC
```

Bei `USING Reference24.More` steht `Item` für `Reference24.More.Item`.
Mit `Data.Item` wählst du ausdrücklich `Reference24.Data.Item`. Fehlt diese
Klasse im Modell, meldet IQL einen Fehler. Die tatsächliche Belegung
der Klassen spielt dabei keine Rolle.

Ein vollständiger deklarierter Name hat auch ausserhalb des Kontexts
Vorrang. So bezeichnet `SHOW ENUM Reference24.ExtendedCover` die
modellweite Domäne. Für die gleichnamige Domäne im Topic `Reference24`
eines zweiten Modells gib dessen Namen mit an, beispielsweise
`SHOW ENUM Zusatz.Reference24.ExtendedCover`.

Die Namensformen gelten auch bei `ONLY`, räumlichen Abfragen, `IS OF`,
`VIA`, `parent[Data.Link]`, Klassenliteralen und Katalogbefehlen.
`SHOW ENUM Data.State` sucht eine Domäne, `SHOW ENUM Data.Item->art` ein
Attribut. Jede Verwendung berücksichtigt nur die dort zulässigen
Deklarationen. Gebundene Rollen und Referenzen dürfen Modellgrenzen
überschreiten.

## Quellen, Identität und Reihenfolge

- Die Quelle ist eine Klasse, Assoziation oder einfache Projektionsview. Bei mehrdeutigen Kurznamen
  ergänze das Topic wie in `Data.Item` oder den Vollnamen `RelationsDemo.Data.Item`.
  `FROM Item` schliesst Unterklassen ein. `FROM ONLY Item` beschränkt die
  Quelle auf genau diese Deklaration.
- `CLASSNAME(i)` liefert den qualifizierten konkreten Typ. `TID(i)`,
  `OID(i)` und `BID(i)` lesen Objekt- und Basketidentitäten. Eingebettete
  Links erhalten keine erfundene TID oder OID.
- Ohne Alias gilt der letzte Teil des Quellnamens. `SELECT *` folgt der
  effektiven Reihenfolge der übertragbaren Slots. Einzelne Strukturen und
  Referenzen lassen sich direkt über `->` verfolgen.
- `ELEMENT_COUNT(path)` zählt je Besitzer die LIST- oder BAG-Einträge oder die
  navigierbaren Vorkommen einer mehrwertigen Rolle wie bei `EXPAND`.
  Ein fehlendes Feld oder kein erreichbares Ziel ergibt 0. Eine explizit
  undefinierte oder fehlerhafte Sammlung ergibt NULL. Einwertige Rollen
  und einzelne Rollenenden eines Assoziationsobjekts sind keine Sammlungen.
  LIST-Positionen beginnen bei 1. Ein BAG erhält Duplikate
  und erlaubt kein AT. Jedes weitere EXPAND beginnt beim vorherigen Alias.
- Eine Rollenprojektion auf einem **Link** liefert den Schlüssel des
  Teilnehmers, auch bei einer n:m-Beziehung. Beim impliziten Ende verwendet
  sie die Objektidentität des Trägers. `SELECT subject, reviewer FROM Review`
  fragt so beide Enden ab. Eine mehrwertige Rolle auf einem **Teilnehmer**
  zählt die navigierbaren Linkvorkommen. EXPAND und EXISTS verwenden dieselben
  eindeutigen, typkompatiblen Ziele. Mehrere Links zum selben Ziel bleiben
  mehrere Vorkommen. Unerreichbare Enden untersucht man an der Assoziation.
- AT an einer geordneten Rolle liefert die übertragene Position.
  Tests wie `WHERE pos IS INVALID` erkennen fehlerhafte Positionsangaben. Die
  Standardsortierung innerhalb des Besitzers berücksichtigt diese vor
  Zielposition und Link-ID. Für ungeordnete Rollen gilt die Zielposition
  mit Link-ID als weiterem Schlüssel. Für Objekte gilt die Transferreihenfolge.
  ORDER BY hat Vorrang, Nullwerte kommen in beiden Richtungen zuletzt.
  Ein SELECT-Alias darf als Sortierschlüssel dienen.

`alias->*` wählt alle übertragbaren Slots des Alias in effektiver Reihenfolge.
Die Kurzform lässt sich mit anderen Spalten kombinieren. Auch hier erscheint
bei Geometrien eine Zusammenfassung. Identitätsfunktionen auf einwertigen
Rollen oder Referenzen liefern die Identität des aufgelösten Zielobjekts.
Ohne erreichbares Ziel ergibt sich NULL. Der direkt selektierte Schlüssel
bleibt wie geliefert.

```sql
SELECT TID(l), TID(l->Grundstueck), l->* FROM Liegenschaft l
```

`LEFT EXPAND` erhält Besitzer ohne erreichbare Elemente mit einer Zeile.
Elementspalten und Position sind dann NULL, der Besitzer bleibt inspizierbar.
Filter in WHERE werden nach der Erweiterung ausgewertet.

```sql
SELECT g->EGID, e->* FROM Gebaeude g LEFT EXPAND g->Gebaeudeeingang AS e
```

Die folgende DMAV-Abfrage ergibt eine Zeile je Grundstück mit mehreren
Liegenschaften. `COUNT(*)` würde dagegen die Ergebniszeilen zählen.

```sql
SELECT g->Nummer, ELEMENT_COUNT(g->Liegenschaft) AS Anzahl
FROM Grundstueck g
WHERE ELEMENT_COUNT(g->Liegenschaft) > 1
ORDER BY Anzahl DESC
```

`EXISTS(path)` prüft, ob mindestens ein Element erreichbar ist. Ohne
Elemente ist das Ergebnis FALSE, auch bei einem fehlenden Feld. Für die
Unterscheidung von fehlenden, undefinierten und fehlerhaften Sammlungen
stehen die Zustandstests zur Verfügung. Der optionale Filter berücksichtigt
nur Elemente, für die seine gesamte Bedingung TRUE ergibt. Sein Alias
gilt innerhalb der Klammern. Die äussere Zeilenzahl bleibt beim Zählen
erhalten. Im Beispiel zählen wir nur Liegenschaften über 1’000 m².

```sql
SELECT g->Nummer,
       ELEMENT_COUNT(g->Liegenschaft AS l WHERE l->Flaechenmass > 1000) AS Anzahl
FROM Grundstueck g
WHERE EXISTS(g->Liegenschaft)
```

### Objekte vergleichen

`==` prüft, ob zwei Pfade dasselbe Objekt erreichen. `<>` und `!=` prüfen,
ob sie verschiedene Objekte erreichen. In der DMAV findet diese Abfrage
Grundstücke, die zusammen mit mindestens einem weiteren Grundstück
entstanden sind.

```sql
SELECT g->Nummer
FROM Grundstueck g
WHERE EXISTS(g->Entstehung->entstehendes_Grundstueck[THIS <> g])
```

`THIS` bezeichnet hier ein Grundstück der Nachführung, `g` das
Ausgangsgrundstück. Beide Seiten müssen einzelne Objekte sein. Für eine
Sammlung wähle ein Element über einen Filterkontext, EXPAND oder eine
zulässige Position. Eine Projektionsview behält die Identität ihres
Basisobjekts.

Fehlt ein Ziel oder ist es ungültig, nicht eindeutig auflösbar oder
typfremd, liefern beide Vergleiche UNKNOWN. Das gilt auch bei zwei
identischen unaufgelösten Schlüsseln. `NOT` erhält UNKNOWN. Mit `STATE`
lässt sich die Ursache am Originalpfad untersuchen. Für einen Vergleich
mit einem Text verwende etwa `TID(i->parent) == "p1"`. Die Objektauflösung berücksichtigt den Basketkontext.

### Konkrete Klassen prüfen

`o IS OF Klasse` schliesst Unterklassen ein, `o IS OF ONLY Klasse` trifft
genau die genannte Klasse. Auch einwertige Rollen, Referenzen und Aliase
von Assoziationen sind zulässig. Ohne erreichbares Ziel ist auch
`IS NOT OF` unbekannt. Kurznamen müssen in der zum Pfad passenden
Vererbungshierarchie eindeutig sein. Die Prüfung schränkt die Zeilen ein,
der statische Typ des Pfades bleibt gleich.

```sql
SELECT CLASSNAME(o), COUNT(*)
FROM Hazard_Mapping_LV95_V1_3.hazard_mapping.basic_object o
WHERE o IS OF parameter
GROUP BY CLASSNAME(o)
```

### Klassenwerte

```sql
SELECT INTERLIS.myClass(THIS) AS Typ, COUNT(*) AS Anzahl
FROM basic_object
WHERE INTERLIS.isSubClass(Typ, >basic_object)
GROUP BY ALL
```

`INTERLIS.myClass(objekt)` liefert den tatsächlichen Typ des Objekts oder
der Struktur. Im Cursor erscheint der voll qualifizierte Name als Text.
In Ausdrücken ist der Klassenwert typisiert. Für exakte Gleichheit verwende
`INTERLIS.myClass(THIS) == >hazard_area`. Mit
`INTERLIS.isOfClass(THIS, >hazard_area)` sind auch Unterklassen enthalten.
`INTERLIS.isSubClass` vergleicht zwei Klassenwerte einschliesslich Identität.
Bei Mehrdeutigkeit verwende etwa `>hazard_mapping.hazard_area` oder
den Vollnamen nach `>`. Ein fehlendes Navigationsziel ergibt UNKNOWN.
`CLASSNAME` bleibt für Textausgaben und Textvergleiche verfügbar.

### Projektionsviews

```sql
SELECT TID(g), g->Nummer, g->EGRID
FROM Grundstueck_Gueltig g
WHERE IS_DUPLICATE(g->EGRID)
```

IQL verwendet die gebundene INTERLIS-View im selben Modell. Unterstützt sind
`PROJECTION OF` über einer Klasse, `ALL OF` und benannte Ableitungen über
einwertige Pfade zu Attributen. Für die Selektion sind `DEFINED`, `NOT`,
`AND` und `OR` zulässig. Mehrere Selektionen gelten gemeinsam. Die Selektion
erfolgt vor EXPAND, Duplikatprüfung, WHERE, Gruppierung und LIMIT.
Modellconstraints wie UNIQUE bleiben Aufgabe der Validierung.

Die Reihenfolge und die sichtbaren Spalten folgen der View. Ein Attribut
oder eine Rolle der Basisklasse ist nur über eine entsprechende Projektion
erreichbar. TID, OID, BID, CLASSNAME und Zeileninspektion beziehen sich auf
das konkrete Basisobjekt. Eine Zelle verweist auf das tatsächlich gelesene
Attribut, auch bei Navigation zu einem anderen Objekt. ONLY beschränkt die
Basis auf den exakten Typ. Andere Formationen, View-Vererbung, erweiterte
Basen und komplexere Ausdrücke führen zu einem Bindungsfehler.

## Listen, BAGs und Rollen

| Ziel | Ausdruck |
|---|---|
| Einen Besitzer mit passendem Element finden | `EXISTS(Gebaeudeeingang WHERE EDID == 0)` |
| Sämtliche Elemente prüfen | `ALL(Gebaeudeeingang WHERE EDID == 0)` |
| Passende Elemente zählen | `ELEMENT_COUNT(Gebaeudeeingang[PLZ == 4500])` |
| Eine Zeile pro Element erzeugen | `EXPAND Gebaeudeeingang AS e` |
| Auch Besitzer ohne Treffer zeigen | `LEFT EXPAND Gebaeudeeingang AS e` |

Bei einer Assoziation mit mehr als zwei Rollen ist die Navigation von
einem Teilnehmer zu den anderen mehrwertig. Selbst eine Zielrolle mit
Obergrenze 1 kann für verschiedene Kombinationen der übrigen Teilnehmer
verschiedene Objekte erreichen. Verwende dafür EXPAND oder ein
Elementaggregat. Auf dem konkreten Link bleibt jedes Rollenende einzeln.

### Beispiele aus RelationsDemo und Reference24

```sql
SELECT TID(i), i->title, i->details->owner
FROM Item i
WHERE i->details->owner IS UNRESOLVED
```

Die letzte Spalte enthält den gelieferten Schlüssel. Ein weiterer Schritt
wie `i->details->owner->title` braucht ein eindeutiges, typkompatibles Ziel.

```sql
SELECT TID(i), d->label, pos
FROM Item i EXPAND i->details AS d AT pos
WHERE d->label == "first"
```

`EXPAND` erzeugt eine Zeile je Element. `EXISTS` prüft alle Bedingungen
innerhalb der Klammern am selben Element und erhält die Zeilenzahl der
äusseren Abfrage.

```sql
SELECT p->title
FROM Parent p
WHERE EXISTS(p->items AS i WHERE i->title == "Item with relationships")
```

### Mengen zählen

`ELEMENT_COUNT(details)` zählt erreichbare Vorkommen einschliesslich
Duplikaten. Eine fehlende Sammlung zählt als leer. Bei unerreichbarem
Besitzer, undefinierter oder fehlerhafter Sammlung ist die Anzahl unbekannt.
`INTERLIS.elementCount(details)` verlangt eine LIST oder BAG von Strukturen.
`INTERLIS.objectCount(items)` verlangt eine mehrwertige Rolle. Schon ein
fehlerhaftes, unauflösbares oder typfremdes Linkende ergibt NULL, auch
bei einem Filter. `ELEMENT_COUNT(DISTINCT details->label)` zählt über
genau einen Sammlungsschritt unterschiedliche Skalarwerte ohne NULL.

### Sammlungen am Pfad filtern

Eine Bedingung in eckigen Klammern gilt für genau ein LIST-, BAG- oder
Rollenvorkommen. Nur TRUE übernimmt das Element. FALSE und UNKNOWN lassen
es weg. Unqualifizierte Namen beziehen sich auf das Element. Äussere
Aliase bleiben sichtbar. `THIS` bezeichnet das aktuelle Element, etwa
in `ELEMENT_SUM(i->scores[THIS >= 5])`. Verschachtelte Filter eröffnen
jeweils einen neuen Elementkontext.

```sql
SELECT g->EGID, ELEMENT_COUNT(g->Gebaeudeeingang[PLZ == :plz]) AS Anzahl
FROM Gebaeude g
WHERE EXISTS(g->Gebaeudeeingang[Strassenname == "Hauptstrasse" AND Hausnummer == "1"])
```

Strasse und Hausnummer müssen hier zum selben Eingang gehören. Zwei
getrennte EXISTS-Prüfungen können auch an verschiedenen Eingängen zutreffen.

```sql
SELECT g->Nummer, ELEMENT_SUM(g->Liegenschaft[Flaechenmass > 100]->Flaechenmass)
FROM Grundstueck g
WHERE EXISTS(g->Liegenschaft[Flaechenmass > g->Gesamtflaechenmass])
```

Alle Elementaggregate sowie ALL, EXPAND und LEFT EXPAND verwenden dieselbe
Auswahl. Bei LEFT EXPAND bleibt der Besitzer auch ohne Treffer erhalten.
AT gibt die ursprüngliche Position zurück. Doppelte Werte und Links bleiben
einzeln erhalten. Für EXISTS und ELEMENT_COUNT ist `[PLZ == :plz]` gleichwertig
zu `AS e WHERE e->PLZ == :plz`.

Pro Schritt ist nur ein Selektor zulässig. Bei ELEMENT_COUNT darf man
Klammerfilter und AS … WHERE am selben Schritt nicht kombinieren.

EXISTS und ALL können die ausgewählten Elemente anschliessend mit WHERE
prüfen. Ohne AS bezieht sich die Bedingung auf das aktuelle Element.
`EXISTS(Gebaeudeeingang WHERE EDID == 0)` sucht mindestens einen Treffer.
FALSE und UNKNOWN zählen dabei nicht. Beide Bedingungen im folgenden
Beispiel gelten für denselben Eingang.

```sql
SELECT EGID FROM Gebaeude
WHERE EXISTS(Gebaeudeeingang[PLZ == 4500] WHERE DEFINED(Hausnummer))
```

Gefilterte Sammlungen lassen sich über EXPAND oder Elementaggregate ausgeben.
Gruppenaggregate und EXISTS mit eigener FROM-Quelle sind im Filter unzulässig.

### Leere Sammlungen prüfen

`items IS EMPTY` prüft, ob kein Element erreichbar ist. Ein fehlendes
Feld und eine vorhandene leere Sammlung zählen als leer. Bei Rollen zählen
nur aufgelöste, typkompatible Ziele. `IS MISSING` prüft dagegen, ob überhaupt
ein Link vorliegt. Bei einer undefinierten oder fehlerhaften Sammlung oder
einem unerreichbaren Besitzer liefern sowohl IS EMPTY als auch IS NOT EMPTY
UNKNOWN. Einzelwerte und einwertige Rollen sind hier unzulässig.

```sql
SELECT g->EGID FROM Gebaeude g
WHERE g->Gebaeudeeingang[PLZ == 4500] IS EMPTY
```

### Alle Elemente prüfen

`ALL(pfad WHERE bedingung)` prüft die Bedingung für jedes ausgewählte
LIST- oder BAG-Element und für jedes navigierbare Rollenziel. Ein Filter
in eckigen Klammern wählt zuerst die Vorkommen aus. Die Bedingung nach
WHERE prüft diese Auswahl. Beide Kontexte haben Zugriff auf die äusseren
Aliase. Für das aktuelle Element kann man einen Alias angeben.

```sql
SELECT g->EGID
FROM Gebaeude g
WHERE ALL(g->Gebaeudeeingang[Status == "real"] WHERE DEFINED(Hausnummer))
```

| Auswahl und Prüfergebnisse | ALL |
|---|---|
| Mindestens ein FALSE, auch zusammen mit UNKNOWN | FALSE |
| Mindestens ein UNKNOWN und kein FALSE | UNKNOWN |
| Ausschliesslich TRUE | TRUE |
| Keine ausgewählten Elemente, fehlende Sammlung oder Rolle ohne erreichbare Ziele | TRUE |
| Undefinierte oder fehlerhafte Sammlung, unerreichbarer Besitzer | UNKNOWN |

Wer mindestens ein Element verlangt, ergänzt IS NOT EMPTY. Im Beispiel
muss das Gebäude mindestens einen Eingang haben und alle Eingänge müssen
in derselben Postleitzahl liegen.

```sql
SELECT g->EGID
FROM Gebaeude g
WHERE g->Gebaeudeeingang IS NOT EMPTY
  AND ALL(g->Gebaeudeeingang AS e WHERE e->PLZ == 4500)
```

Für skalare Elemente steht `THIS` zur Verfügung, zum Beispiel
`ALL(i->scores WHERE THIS >= 5)`. Die Prüfung kann weitere ALL- und
EXISTS-Ausdrücke oder Elementaggregate enthalten. Gruppenaggregate sind
innerhalb der Prüfung unzulässig. ALL liefert einen booleschen Wert je
Besitzer und kann selbst gruppiert oder in COUNT_IF verwendet werden.

```sql
SELECT ALL(g->Gebaeudeeingang WHERE EDID == 0) AS Ergebnis, COUNT(*) AS Anzahl
FROM Gebaeude g
GROUP BY ALL
```

### Aggregate je Besitzer

`ELEMENT_SUM`, `ELEMENT_AVG`, `ELEMENT_MIN` und `ELEMENT_MAX` werten pro
Besitzer genau einen mehrwertigen Schritt aus. Der Pfad kann an einer
skalaren LIST oder BAG enden oder über das Element zu einem Attribut führen.
Die äussere Zeilenzahl bleibt erhalten. Duplikate zählen einzeln.
Typen, Einheiten, Präzision und NULL folgen den entsprechenden Gruppenaggregaten.
Ohne auswertbaren Wert ist das Ergebnis NULL.

```sql
SELECT g->Nummer, g->Gesamtflaechenmass,
       ELEMENT_SUM(g->Liegenschaft->Flaechenmass) AS Berechnet
FROM Grundstueck g
WHERE ELEMENT_COUNT(g->Liegenschaft) > 1
```

### Positionen und Linkattribute

```sql
SELECT i->details[FIRST]->label, i->details[2]->label, i->details[LAST]->label
FROM Item i
```

Positionen beginnen bei 1. Bei LIST zählt die Transferreihenfolge, bei
mehrwertigen ORDERED-Rollen die übertragene Position der navigierbaren
Links. FIRST und LAST verwenden die kleinste und grösste gültige Position.
Lücken bleiben bestehen. Ein fehlendes Element ist MISSING, eine mehrfach
belegte Rollenposition INVALID. Die Auswahl vervielfacht keine Zeilen.
Bei BAG und ungeordneten Rollen lehnt der Binder den Index ab.

```sql
SELECT TID(p), TID(i), TID(r), r->remark
FROM Parent p LEFT EXPAND p->subject AS i VIA Review AS r
```

VIA bindet das zum jeweiligen Ziel gehörende Assoziationsvorkommen.
Mehrere Links zu demselben Ziel bleiben unterscheidbar. Auch eingebettete
Links stellen ihre Attribute bereit. Der Assoziationsname muss zur Rolle
passen. Bei geordneten Rollen folgt `AT pos` nach dem Linkalias.
Ohne Treffer erhält LEFT EXPAND den Besitzer und lässt beide Aliase leer.

### Assoziationsobjekte auswählen

```sql
SELECT p->title, r->remark, r->subject, STATE(r->subject)
FROM Parent p EXPAND p->\subject AS r
```

`p->subject` erreicht die Teilnehmer. `p->\subject` wählt die zugehörigen
Review-Links des Besitzers aus. Jeder Link zählt einmal, auch bei fehlendem,
unauflösbarem oder typfremdem Zielende. Der Besitzer muss über die
Ausgangsrolle eindeutig zuordenbar sein. `LEFT EXPAND` erhält den Besitzer
auch ohne Link. `VIA` bleibt bei der Expansion von Teilnehmern verfügbar.

Die Kardinalität der Assoziation selbst zählt mit. Erlaubt das Modell
zwei Links für ein Teilnehmerpaar, kann `\subject` auch bei einer
einwertigen Rolle mehrere Links liefern. Eine Expansion über
`reviewer[Review]->subject` behält dann beide Zielvorkommen.

Ein Linkalias aus `VIA` und ein Assoziationspfad bezeichnen das konkrete
Linkvorkommen. Der erste Vergleich prüft den Teilnehmer, der zweite den Link.

```sql
SELECT TID(i),
       i->parent == p AS gleicherTeilnehmer,
       i->\parent == a AS gleicherLink
FROM Parent p
EXPAND p->items AS i VIA Link AS a
```

Zwei verschiedene Links zum selben Teilnehmer bleiben verschieden.
Auch eingebettete Links ohne eigene TID sind vergleichbar. Ein eindeutig
gewählter Link behält seine Identität, wenn ein Rollenende unaufgelöst ist.
Liefert ein einwertiger Pfad mehrere Links, ergibt der Vergleich UNKNOWN.

Bei einwertigem Zugriff ist `i->\parent->note` direkt möglich.
Mehrere Vorkommen bei einwertiger Navigation ergeben INVALID.
Eingebettete Links haben den Basket des Trägers und keine eigene TID
oder OID. Im Java-Quelltext ist der Backslash doppelt zu schreiben.

Bei mehreren möglichen Ausgangsrollen benennt man die Rolle des
aktuellen Objekts und die Assoziation ausdrücklich.

```sql
SELECT TID(p), r->remark FROM Parent p EXPAND p->reviewer[Review] AS r
SELECT TID(p), TID(i) FROM Parent p EXPAND p->reviewer[Review]->subject AS i
```

Die erste Abfrage erhält jeden Link. Die zweite folgt dem gewählten
Rollenende und erreicht nur auflösbare, typkompatible Teilnehmer.
Bei mehrwertigem Zugriff kann auf die Qualifikation ein Elementfilter
folgen. Ein gleichnamiges boolesches Elementattribut hat bei einem
einfachen Namen Vorrang. Mit `reviewer[RelationsDemo.Data.Review]` wird
die Assoziation eindeutig bezeichnet. Eine verdeckte oder externe
Ausgangsrolle kann durch Qualifikation nicht sichtbar gemacht werden.

```sql
SELECT TID(p), TID(r), pos FROM Parent p
LEFT EXPAND p->reviewer[Review][subject IS UNRESOLVED] AS r AT pos
```

Bei einer geordneten Gegenrolle liefert `AT` die übertragene Position
auch für Links mit unauflösbarem Ziel. `\subject[FIRST]`, `\subject[2]`
und `reviewer[Review][LAST]` wählen über diese Position. Ein Link ohne
Position erscheint in der Expansion am Schluss. Bei gleicher Position
mehrerer Links liefert der Einzelzugriff INVALID. Bei einer n-ären
Assoziation gibt die Ausgangsrolle allein keine Reihenfolge vor.

`ELEMENT_SUM(\subject->amount)` summiert Linkattribute pro Besitzer.
`ELEMENT_COUNT(\subject)` zählt jeden Link, `ELEMENT_COUNT(subject)`
jedes erreichbare Zielvorkommen. `VIA` ist bei der Teilnehmerexpansion
möglich. Bei direkter Linkexpansion bezeichnet der Alias bereits den Link.

## Aufzählungen

Boolesche Werte und Aufzählungen unterstützen Gleichheit und Ungleichheit.
Aufzählungswerte wie `#active.today` müssen im gebundenen Typ vorkommen.
Zwei Aufzählungstypen müssen vergleichbar sein.

Mit `IN #zweig` wählt man einen ganzen Zweig der effektiven Aufzählung.
IQL berücksichtigt alle gültigen Werte darunter, auch geerbte und ergänzte
Einträge. Ein Blatt trifft sich selbst. Bei `ALL OF` zählt auch der
Knoten selbst. `==` und `IN (...)` vergleichen weiterhin einzelne Werte.
Für `IN :zweig` übergibt Java einen `Iql.EnumValue`. Bei fehlendem oder
undefiniertem Wert bleibt auch `NOT IN #zweig` unbekannt.

### Standardfunktionen für Aufzählungen

`INTERLIS.isEnumSubVal(art, #befestigt)` prüft auf echte Nachkommen.
`art IN #befestigt` schliesst den Knoten selbst ein. Bei `ALL OF` kann auch
ein innerer Knoten der geprüfte Wert sein.

`INTERLIS.inEnumRange(art, #a, #b)` prüft die inklusive Modellreihenfolge
vom Beginn des ersten bis zum Ende des letzten Teilbaums. Das erste Argument
ist ein gewöhnlicher Aufzählungswert. Ungeordnete und umgekehrte Bereiche
ergeben FALSE. Beide Funktionen akzeptieren modellverwandte Pfade und
typisierte Aufzählungsparameter. Mindestens ein Argument liefert den
Modelltyp. Unbekannte Knoten in der Abfrage sind Bindungsfehler, unbekannte
Lieferwerte und fehlende Argumentwerte ergeben UNKNOWN.

### Geordnete Aufzählungen

`Prioritaet >= #hoch` und `Prioritaet BETWEEN #mittel AND #kritisch`
verwenden die gemeinsame effektive Modellreihenfolge. Die Aufzählung
muss ORDERED und nicht zirkulär sein. Unbekannte Lieferwerte ergeben
UNKNOWN. Für die Darstellung bleibt ENUM_ORDER auch ohne ORDERED möglich.

### Nach Modellreihenfolge sortieren

`ORDER BY hazard_level` verwendet wie `ORDER BY ENUM_ORDER(hazard_level)`
die effektive Modellreihenfolge. Das gilt auch für Aliase, berechnete
Aufzählungen, DISTINCT und Gruppen. Gruppierte Werte wurden früher
alphabetisch sortiert. Ohne ausdrückliches ORDER BY bleibt die bisherige
Reihenfolge erhalten.

`ENUM_ORDER(ausdruck)` liefert die Position in der effektiven Aufzählung als
Zahl ab 1. Bei normalen Aufzählungen zählen nur Blätter. Bei `ALL OF`
zählen auch innere Knoten. Geerbte und ergänzte Werte folgen der
Compilerreihenfolge. Für ungeordnete und zirkuläre Aufzählungen gilt die
deklarierte Darstellungsreihenfolge. Die fachlichen Vergleichsoperatoren
bleiben unverändert.

```sql
SELECT h->hazard_level, COUNT(*) AS Anzahl
FROM Hazard_Mapping_LV95_V1_3.hazard_mapping.hazard_area h
GROUP BY ALL
ORDER BY h->hazard_level
```

Die Reihenfolge ist `not_in_danger`, `residual_hazard`, `slight`, `mean`,
`substantial`. Fehlende, undefinierte und modellfremde Werte liefern NULL
und stehen auch bei DESC am Schluss. Modelländerungen können Positionen
verschieben. Verwende die Position nur innerhalb der jeweiligen Modellversion.

### Hierarchie einer Aufzählung auswerten

Für den Wert `#humusiert.Intensivkultur.Reben` liefern die Funktionen
folgende Ergebnisse.

| Ausdruck | Ergebnis |
|---|---|
| `ENUM_ROOT(art)` | `humusiert` |
| `ENUM_NAME(art)` | `Reben` |
| `ENUM_PARENT(art)` | `humusiert.Intensivkultur` |
| `ENUM_DEPTH(art)` | 3 |
| `ENUM_LEVEL(art, 2)` | `humusiert.Intensivkultur` |

Die Tiefe ist eine Zahl, die Pfade sind Texte ohne `#`. Die Wurzel hat
Tiefe 1 und keinen Elternknoten, daher ergibt `ENUM_PARENT` dort NULL.
`ENUM_LEVEL(art, 1)` entspricht `ENUM_ROOT(art)`. Die Ebene ist eine positive
ganze Zahl bis 2’147’483’647, auch als Parameter. Bei kürzeren Pfaden bleibt
der vollständige Wert erhalten. Dekodierbare modellfremde Pfade lassen sich
ebenfalls untersuchen. Fehlende, undefinierte und nicht projizierbare Werte
ergeben NULL.

```sql
SELECT ENUM_LEVEL(Bodenbedeckungsart, 2) AS Kategorie, COUNT(*) AS Anzahl
FROM Bodenbedeckung
GROUP BY ALL
ORDER BY Anzahl DESC
```

```sql
SELECT COUNT(*) FROM Bodenbedeckung WHERE Bodenbedeckungsart IN #befestigt

SELECT ENUM_ROOT(Bodenbedeckungsart) AS Kategorie, COUNT(*) AS Anzahl,
       SUM(AREA(Geometrie)) AS Flaeche
FROM Bodenbedeckung
GROUP BY Kategorie
ORDER BY Flaeche DESC
```

## Koordinaten und Einheiten

`Geometrie[1]` bis `Geometrie[3]` wählen eine im COORD-Typ
vorhandene Achse. MULTICOORD, FIRST und LAST sind hier unzulässig.
Der Transferplan unterstützt zwei- und dreidimensionale Koordinaten.
Der Wert ist eine exakte Zahl mit dem Bereich und Bezugssystem der Achse.
`sourceValue()` liefert die vollständige Originalkoordinate.
Numerische Literale und Parameter erlauben eine Einheit, etwa
`Flaechenmass > :minimum [Units.m2]`. Bei einer Einheit im Topic ist auch
`Data.lm` als Bindungsname in `1 [Data.lm]` oder `CONVERT_UNIT(length, Data.lm)`
zulässig. Bei einem einfachen Kürzel hat die modellweite Einheit des
gewählten Modells Vorrang. Sonst muss das Kürzel eindeutig sein.
Der Radius von WITHIN_DISTANCE verwendet
Meter. Positionen, LIMIT und Rundungsstellen bleiben einheitenlos.

Zahlen werden dezimal und unabhängig vom Modellbereich verglichen,
sortiert und gruppiert. `5.10` und `5.1` sind numerisch gleich. Das
Originallexem bleibt im Store. Die normalisierte Darstellung ist auf
65’536 für die Summe aus Präzision und absoluter Skala begrenzt.
Zwei Zahlenattribute brauchen dieselbe Einheit, denselben Bezugsrahmen
einschliesslich Achse, dieselbe Richtung und Zirkularität. Es gibt keine
automatische Einheitenumrechnung. Literale stehen in der Einheit des Feldes.

### Einheiten explizit umrechnen

```sql
SELECT Nummer, CONVERT_UNIT(Gesamtflaechenmass, Units.ha) AS Hektaren
FROM Grundstueck
WHERE INTERLIS.convertUnit(Gesamtflaechenmass) > 1 [Units.ha]
```

`INTERLIS.convertUnit(x)` übernimmt die Einheit des direkten Gegenübers
im Vergleich, auf beiden Seiten des Operators. Ein Zahlenliteral ohne
Einheit belässt die Einheit von x. Zwei kontextabhängige Operanden
liefern kein Ziel. Mit `CONVERT_UNIT(x, Einheit)` gibst du es direkt an,
auch für Berechnungen wie `ROUND(CONVERT_UNIT(SUM(AREA(Geometrie)), Units.ha), 2)`.
Das Ergebnis trägt die Zieleinheit. Meter und Quadratmeter der
Geometriemessungen folgen denselben Regeln.

Die Umrechnung benötigt konkrete, numerisch definierte Einheiten gleicher
Dimension. Funktionale Einheiten, Richtungen und Achsen mit Bezugssystem
sind ausgeschlossen. Die Umrechnung kürzt die Faktoren vor der Rechnung.
Die Dezimalgrenzen gelten auch für Faktoren und Zwischenergebnisse.
Fehlende Werte bleiben NULL.

### Rechnen mit Einheiten

Addition und Subtraktion werden von links nach rechts ausgewertet.
Klammern ändern die Reihenfolge. Die Operanden brauchen kompatible
Einheiten wie beim Vergleich. Unqualifizierte Zahlenliterale und Zahlenparameter stehen
in der Einheit des anderen Operanden. `ABS` berechnet den Betrag.
`ROUND(x)` rundet auf ganze Zahlen, `ROUND(x, n)` auf n Nachkommastellen
(−19 bis 18, negative Stellen links vom Dezimalpunkt). Bei halbem Abstand
wird von null weg gerundet. Die Rechenoperationen behalten die Einheit,
geben NULL für fehlende Operanden zurück und verwenden DECIMAL(38,18).
Wie bei SUM führt eine Überschreitung zur Diagnose PRECISION.

Multiplikation und Division binden stärker als Addition und Subtraktion.
IQL rechnet mit DECIMAL(38,18) und rundet halbe Schritte weg von null.
Eine Division durch null liefert NULL. Die Multiplikation mit einer
dimensionslosen Zahl und die Division durch eine solche Zahl erhalten
die Einheit. Der Quotient gleichartiger Grössen ist dimensionslos.
Weitere zusammengesetzte Einheiten sind ausgeschlossen.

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
ORDER BY Differenz DESC
```

Ein fehlendes Gesamtflächenmass kann modellkonform sein. Die Beurteilung
beschreibt hier allein, ob sich die beiden Flächen vergleichen lassen.

### Boolesche Ergebnisspalten

Bedingungen lassen sich auswählen, gruppieren und sortieren. Klammern
bestimmen die Auswertung. Ohne Klammern bindet Arithmetik vor Vergleichen,
danach folgen NOT, AND und OR. Ein Vergleich mit einem fehlenden Wert
ergibt UNKNOWN. Die berechnete Spalte enthält dann SQL-NULL. Zum Beispiel
ergibt FALSE AND UNKNOWN den Wert FALSE und TRUE OR UNKNOWN den Wert TRUE.

```sql
SELECT g->EGID,
       g->Gebaeudeeingang IS EMPTY AS OhneEingang,
       ELEMENT_COUNT(g->Gebaeudeeingang) > 1 AS Mehrere,
       EXISTS(g->Gebaeudeeingang[PLZ == 4500]) AS InSolothurn
FROM Gebaeude g
WHERE OhneEingang OR Mehrere
```

```sql
SELECT INTERSECTS(h->impact_zone, BOX(2597500,1197500,2602500,1202500)) AS ImGebiet,
       COUNT(*) AS Anzahl
FROM Hazard_Mapping_LV95_V1_3.hazard_mapping.hazard_area h
GROUP BY ALL
```

Die zweite Abfrage bildet für fehlende Geometrien eine eigene NULL-Gruppe.
Projektionsfehler bleiben Diagnosen. Ein boolescher Ausdruck mit einem
Gruppenaggregat wie `COUNT(*) > 1` ist selbst ein Aggregatausdruck.

### Berechnete Spalten im Filter

```sql
SELECT TID(l), ABS(AREA(l->Geometrie) - l->Flaechenmass) AS Differenz
FROM Liegenschaft_Gueltig l
WHERE Differenz > 1
ORDER BY Differenz DESC
```

Im äusseren WHERE dürfen skalare Ausdrücke eindeutige SELECT-Aliase verwenden.
Objektaliase und Modellpfade haben Vorrang. Die Auflösung geschieht einmal.
In SELECT sind frühere Spaltenaliase sichtbar, auch aggregierte Ausdrücke.
Gruppenaggregate können in HAVING geprüft werden. Sie dürfen weder
verschachtelt noch in WHERE oder GROUP BY verwendet werden. In HAVING
und ORDER BY haben Ergebnisaliase Vorrang. Elementfilter behalten ihren
lokalen Kontext. Ein Alias erzeugt kein neues Modellattribut.

Ein Pfadalias behält Typ, Einheit und ursprüngliches Vorkommen. Damit sind
etwa `AREA(geom)`, `STATE(fl)` und `fl IS MISSING` auf passenden Pfadaliasen
zulässig. Textsuche und Aufzählungsfunktionen akzeptieren auch berechnete
Werte des jeweiligen Typs. `STATE` und Transferzustände erfordern einen
ursprünglichen Pfad. Verwende für weitere Navigation mit `->` einen
Objektalias aus FROM oder EXPAND.

```sql
SELECT Bodenbedeckungsart AS art, ENUM_ROOT(art) AS Kategorie
FROM Bodenbedeckung
WHERE Kategorie == "befestigt"
```

`CASE WHEN count > 5 THEN "gross" ELSE "klein" END` verwendet das Ergebnis
der ersten wahren Bedingung. Falsch und unbekannt führen zum nächsten
Zweig. Ohne Treffer und ELSE ist das Resultat NULL. Alle Ergebnisse müssen
typ- und einheitenverträglich sein. Das Resultat ist ein berechneter Skalar.

`COALESCE(count, 0)` liefert den ersten von SQL-NULL verschiedenen Skalar.
Mindestens zwei Argumente müssen typkompatibel sein. Es gelten die
Einheits- und Aufzählungsregeln des Vergleichs. Sind alle Argumente NULL,
ist auch das Ergebnis NULL. Die berechnete Spalte hat kein eigenes
Transfervorkommen. Für die Ursache eines NULL verwende STATE am Originalpfad.

## Wertzustände

| Frage | Prüfung |
|---|---|
| Ist der Modellwert oder das Ergebnis definiert? | `DEFINED(x)` |
| Wie wurde das Attribut übertragen? | `STATE(x)` |
| Ist eine Bedingung unentscheidbar? | `Regel IS UNKNOWN` |
| Welche Objekte erfüllen eine Regel nicht eindeutig? | `Regel IS NOT TRUE` |

`THIS` bezeichnet das aktuelle Objekt von FROM, auch nach EXPAND.
In Elementfiltern, ALL und EXISTS wechselt es zum lokalen Element oder
zur lokalen Quelle. Äussere Objekte bleiben über ihren Alias erreichbar.

`x == UNDEFINED` entspricht `NOT(DEFINED(x))`, `x != UNDEFINED` und
`x <> UNDEFINED` entsprechen `DEFINED(x)`. Nur `x IS UNDEFINED` prüft
den expliziten Transferzustand. Bei fehlendem Slot und leerem Text ist
diese Prüfung falsch und `NOT(DEFINED(x))` wahr.

Bei einem berechneten Skalar prüft `DEFINED(ausdruck)` das Ergebnis.
NULL und leerer Text ergeben FALSE. Null als Zahl, #false und Text mit
Leerzeichen ergeben TRUE. Das gilt auch für Aggregate und Katalogspalten.
Eine Division durch null, ein CASE ohne Treffer und ELSE oder ein unbekanntes
Prädikat liefern NULL. Die Ursache untersucht man am Originalpfad.
Diagnosen wie Präzisions- und Projektionsfehler bleiben erhalten.

```sql
SELECT Nummer, ELEMENT_AVG(Liegenschaft->Flaechenmass) AS Durchschnitt
FROM Grundstueck
WHERE DEFINED(Durchschnitt)
```

Bei einem ursprünglichen Modellpfad oder seinem Alias prüft
`DEFINED(x)` den ganzen Pfad. Ein fehlendes oder explizit undefiniertes
Glied und ein leerer TEXT ergeben FALSE. Ein fehlerhafter Wert oder ein
unauflösbarer oder typfremder Verweis ergibt unbekannt. `NOT(DEFINED(x))`
negiert diese Prüfung dreiwertig. Die folgenden fünf Tests beziehen sich
jeweils auf den letzten Schritt.

| Prädikat | Bedeutung am letzten Pfadschritt |
|---|---|
| `IS MISSING` | Der Besitzer existiert und der Slot fehlt. Bei Rollen fehlt ein entsprechender Link. |
| `IS UNDEFINED` | Das Transferfeld ist explizit undefiniert. |
| `IS INVALID` | Darstellungsfehler, ungültige Ordnungsposition, unmögliches Kalenderdatum oder mehrere Enden an einer einwertigen Rolle |
| `IS UNRESOLVED` | Für den Einzelverweis fehlt ein eindeutiger Identitätstreffer im zulässigen Basketkontext. Das funktioniert auch für ANYCLASS. |
| `IS INCOMPATIBLE` | Die Identität ist eindeutig, die Zielklasse passt nicht zum Verweis. |

Ist bereits der Besitzer unerreichbar, ist das Ergebnis des Tests unbekannt,
auch bei IS NOT. Vergleiche mit SQL-NULL sind ebenfalls unbekannt. WHERE
übernimmt nur TRUE. NOT, AND und OR folgen der dreiwertigen SQL-Logik.
Nur Einzelverweise und einzelne Rollenenden erlauben die beiden Zieltests.
Ein fehlender Fremdschlüssel, ein nicht projizierbarer Kreisbogen und ein
Wert ausserhalb eines Modellbereichs haben unterschiedliche Ursachen.
Der Validator entscheidet über fachliche Modellverletzungen.

`STATE(path)` liefert den Zustand eines Attributs, einer Rolle oder einer
Position als Text. Neben den fünf Zuständen der Tabelle gibt es `VALUE` für
vorhandene Werte, `UNKNOWN` für unerreichbare Besitzer und `PROJECTION_ERROR`
für eine gescheiterte Geometrieprojektion. Ein Darstellungsfehler hat
Vorrang vor einem Projektionsfehler. `STATE` bezeichnet den Zustand des
Pfades selbst. Bei einer mehrwertigen Rolle bedeutet `MISSING`, dass
kein Link vorliegt. Ein Link mit fehlerhaftem Ziel lässt sich am
einzelnen Assoziationsobjekt prüfen.

```sql
SELECT STATE(i->details->owner) AS Zustand, COUNT(*) AS Anzahl
FROM Item i
GROUP BY STATE(i->details->owner)
ORDER BY Anzahl DESC
```

Die Textwerte lassen sich auch filtern, etwa mit
`WHERE STATE(i->details->owner) IN ("INCOMPATIBLE", "UNRESOLVED")`.
Der Ausdruck selbst liefert einen Text auch bei unbekanntem Besitzer.
Das unterscheidet ihn von den dreiwertigen IS-Prädikaten.

## Text und Zeitwerte

`INTERLIS.len(text)` und `INTERLIS.lenM(mtext)` zählen die Zeichen mit
Kombinationsklasse 0 nach kanonischer Zerlegung (Unicode 17). So zählen
„é“ und „é“ jeweils als ein Zeichen. `INTERLIS.trim` und `INTERLIS.trimM`
entfernen ausschliesslich äussere Leerzeichen U+0020. Texte ohne zählbares
Zeichen und leere Ergebnisse sind undefiniert (NULL). Die Varianten mit M
akzeptieren auch TEXT, die übrigen verlangen einzeiligen Text.

```sql
SELECT INTERLIS.trim(required) AS Titel, INTERLIS.len(Titel) AS Zeichen
FROM Item
```

Textsuche ist literal und berücksichtigt die Schreibweise. Für INTERLIS-Daten
des Typs XMLDate gilt das ISO-Kalenderformat wie `"2026-02-28"`.
TIMEOFDAY bzw. XMLTime und DATETIME bzw. XMLDateTime sind lokale Werte
ohne Zeitzone. Literale verwenden ISO-Schreibweise wie "09:08:07.125"
oder "2024-02-29T09:08:07.125". Die Auflösung beträgt eine Millisekunde.
Auch die kürzeren Transferformate von INTERLIS 2.3 sind lesbar. Bei
unmöglichen Kalenderwerten bleiben der Zustand INVALID und das Lexem
erhalten. BETWEEN schliesst beide Grenzen ein und unterstützt Zahlen und
alle drei Zeittypen. DATE extrahiert das Datum, YEAR, MONTH und DAY die
entsprechende Zahl aus einem Datum oder Zeitstempel.

```sql
SELECT DATE(stamp) AS Tag, MIN(clock), MAX(clock)
FROM Item WHERE YEAR(stamp) == 2024 GROUP BY Tag ORDER BY Tag
```

## Gruppierung und Aggregate

```sql
SELECT CLASSNAME(i) AS className, MIN(i->count), MAX(i->count),
       SUM(i->count), AVG(i->count), COUNT(*) AS n
FROM Item i
GROUP BY CLASSNAME(i)
ORDER BY n DESC
```

```sql
SELECT g->BFS_Nr, ELEMENT_COUNT(g->Gebaeudeeingang[PLZ == 4500]) AS Anzahl,
       COUNT(*) AS Gebaeude
FROM Gebaeude g
GROUP BY ALL
ORDER BY Gebaeude DESC
```

```sql
SELECT g->BFS_Nr, COUNT(*) AS Total,
       COUNT_IF(g->Gebaeudeeingang IS EMPTY) AS OhneEingang,
       COUNT_IF(g->Gebaeudeflaeche_AV > 500) AS Gross
FROM Gebaeude g
GROUP BY ALL
HAVING OhneEingang > 10
ORDER BY OhneEingang DESC
```

- GROUP BY fasst die Zeilen nach EXPAND und WHERE zusammen. Werte
  ausserhalb eines Aggregats müssen Gruppenschlüssel oder daraus
  berechnete arithmetische Ausdrücke sein. Identische Pfade dürfen mehrfach ausgewählt werden. DISTINCT
  dedupliziert skalare Projektionen. Gruppierung und DISTINCT unterscheiden
  die Zustände fehlender, undefinierter und ungültiger Werte.
- `GROUP BY ALL` übernimmt die ausgewählten skalaren Ausdrücke ohne
  Gruppenaggregate in SELECT-Reihenfolge. Identische Schlüssel zählen einmal.
  Berechnungen wie `YEAR(datum)` und Elementaggregate bleiben ganze Schlüssel.
  Reine Aggregatabfragen liefern weiterhin eine globale Zeile. In gemischten
  Ausdrücken müssen die übrigen Operanden gruppiert sein. Sterne und
  zusätzliche explizite Schlüssel sind mit ALL unzulässig. Ein Modellattribut
  namens `all` lässt sich qualifiziert als `i->all` verwenden.
- GROUP BY akzeptiert eindeutige SELECT-Aliase für Gruppenschlüssel.
  Ein gleichnamiger Modellpfad hat hier Vorrang. HAVING filtert nach der
  Gruppierung und akzeptiert Gruppenschlüssel, Aggregate und eindeutige
  SELECT-Aliase. Bei HAVING und ORDER BY hat der Alias Vorrang. Qualifiziere
  einen gleichnamigen Modellpfad mit dem Objektalias. Element- und Raumfilter
  für einzelne Zeilen gehören in WHERE.
- ORDER BY kann Aufzählungsfunktionen auf einem gruppierten Pfad verwenden,
  ohne dass deren Resultat in SELECT stehen muss. Auch Arithmetik,
  Kalenderfunktionen und COALESCE auf gruppierten Werten sind möglich.
  Diese Regel gilt ebenso für DISTINCT.
- COUNT(*) zählt alle Zeilen. COUNT(value) zählt skalare Projektionen ohne
  SQL-NULL. COUNT(DISTINCT value) zählt deren unterschiedliche Werte,
  beispielsweise `5.1` und `5.10` zusammen nur einmal. Alle drei liefern bei
  leerer Eingabe 0 und lassen sich kombinieren. Mit COUNT(STATE(path))
  zählen auch die als Text dargestellten Fehlerzustände.
- `COUNT_IF(Bedingung)` zählt pro Gruppe die Zeilen mit TRUE. FALSE und UNKNOWN
  tragen nichts bei. Bei leerer Eingabe liefert die globale Zählung 0.
  Nach EXPAND zählen die erweiterten Zeilen. Für eine Zählung je Besitzer
  steht `ELEMENT_COUNT(pfad[...])` zur Verfügung. COUNT_IF ist in SELECT
  und HAVING zulässig. Die Bedingung bezieht sich auf die Eingabezeilen
  und darf keine Gruppenaggregate enthalten.
- MIN und MAX akzeptieren Zahlen, Daten, Uhrzeiten und Zeitstempel. SUM und AVG arbeiten auf Zahlen.
  Diese vier Aggregate ignorieren NULL und ergeben bei leerer Eingabe NULL.
  MIN und MAX behalten die exakte Dezimaldarstellung. SUM und AVG verlangen
  DECIMAL(38,18) für die Operanden und die Summe. Zu hohe Genauigkeit
  oder Überlauf führen zur Diagnose PRECISION. AVG rundet auf 18
  Nachkommastellen, bei halbem Abstand von null weg. Die Einheit bleibt erhalten.
  Für eine einzelne Aggregatzeile entfällt ORDER BY.

Das folgende Beispiel liefert pro Gemeinde mit über 1’000 Gebäuden die
Anzahl Gebäude und die Anzahl unterschiedlicher vorhandener EGID.

```sql
SELECT g->BFS_Nr AS Gemeinde, COUNT(*) AS Anzahl, COUNT(DISTINCT g->EGID) AS Kennungen
FROM Gebaeude g
GROUP BY Gemeinde
HAVING Anzahl > 1000
ORDER BY Anzahl DESC
```

## Räumliche Abfragen

Eine explizite Geometriespalte oder GEOMETRY(path) liefert die native
Projektion. Der Cursor liefert WKB, CRS, Quellpfad und gegebenenfalls
einen Projektionsfehler. Der ursprüngliche Transferwert bleibt verfügbar.
In SELECT * steht eine Zusammenfassung.

INTERSECTS, WITHIN und DISJOINT testen die projizierte Geometrie gegen ein
Rechteck oder eine zweite Geometrie derselben Ergebniszeile. Für
`WITHIN(a, b)` muss a innerhalb von b liegen. Bei BOX müssen die Minima
kleiner als die Maxima sein. Beide Pfade brauchen dasselbe bekannte CRS.
Fehlt einer der beiden Werte, ist der Vergleich auch unter NOT unbekannt.

```sql
SELECT z->ZIP4, z->Locality->LocalityName
FROM ZIP z
WHERE DISJOINT(z->Geometry, z->Locality->Geometry)
```

### Räumliche Beziehungen zwischen unabhängigen Objekten

```sql
SELECT TID(b), b->Bodenbedeckungsart
FROM Bodenbedeckung b
WHERE EXISTS(
    FROM Grundstueck g EXPAND g->Liegenschaft AS l
    WHERE g->Nummer == "320" AND INTERSECTS(b->Geometrie, l->Geometrie)
)
```

Beide Quellen gehören zur selben Lieferung. Die innere Quelle ist eine
Klasse oder unterstützte View mit eigenem Alias. Ein oder mehrere EXPAND
sind möglich. Genau ein INTERSECTS oder WITHIN verbindet zwei explizit
qualifizierte Geometrien, eine je Seite. Die Argumentreihenfolge von WITHIN
bleibt massgeblich. Zusätzliche lokale Filter werden mit AND verbunden.
Ein weiteres verschachteltes FROM, DISJOINT als Korrelation oder ein OR
über die Korrelation sind ausgeschlossen.

Ein Treffer reicht aus. Mehrere Treffer vervielfachen die äussere Zeile
nicht. Ohne Geometriepaar ist EXISTS falsch und NOT(EXISTS(...)) wahr.
Bei vorhandenen Paaren müssen die beteiligten Geometrien projizierbar
sein und dasselbe bekannte CRS haben. Die Vorprüfung berücksichtigt
die Einschränkungen der beiden Seiten und bildet keine Paartabelle.

### Flächen vergleichen

```sql
SELECT TID(l), ABS(AREA(l->Geometrie) - l->Flaechenmass) AS Differenz
FROM Liegenschaft l
WHERE Differenz > 1
ORDER BY Differenz DESC
```

### Messen in LV95

```sql
SELECT l->Flaechenmass, AREA(l->Geometrie) AS Berechnet
FROM Liegenschaft l
ORDER BY Berechnet DESC
```

| Funktion | Argument | Ergebnis |
|---|---|---|
| `AREA(path)` | SURFACE, AREA oder deren Mehrfachgeometrie | Fläche in m² |
| `LENGTH(path)` | POLYLINE oder MULTIPOLYLINE | Länge in m |
| `DISTANCE(path, POINT(x, y))` | Geometrie und Punkt | Kürzester Abstand in m |

DuckDB Spatial berechnet die Messwerte planar aus den XY-Koordinaten der
nativen Projektion in LV95 (EPSG:2056). Z bleibt in der Geometrie erhalten.
Kreisbögen können in der Projektion durch Strecken angenähert sein.
Für LENGTH summiert IQL die euklidischen XY-Abstände aufeinanderfolgender
Punkte je Linienzug. Zwischen getrennten Linienzügen entsteht keine Strecke.
Die Messungen sind Gleitkommaberechnungen. IQL überführt die Ergebnisse
für Vergleiche, Gruppierung und Aggregate in DECIMAL(38,18). Fehlende
Geometrien und Abstände zu leeren Geometrien ergeben NULL. Zahlenliterale
stehen in der Einheit des Messwerts. Vergleiche mit Attributen setzen
Meter bzw. Quadratmeter ohne Umrechnung voraus.

Für eine reine Umkreissuche mit eingeschlossener Grenze ist
`WITHIN_DISTANCE` dem Ausdruck `DISTANCE(...) <= radius` vorzuziehen.
DuckDB kann bei der Umkreissuche den räumlichen Index verwenden.

```sql
SELECT g->EGID, DISTANCE(g->Geometrie, POINT(2606000, 1227500)) AS Abstand
FROM Gebaeude g
WHERE WITHIN_DISTANCE(g->Geometrie, POINT(2606000, 1227500), 500)
ORDER BY Abstand
```

WITHIN_DISTANCE verwendet einen Punkt und einen nichtnegativen Abstand in
Metern in LV95 (EPSG:2056). Die Zahlen müssen endlich sein. Es gibt keine
Transformation. Diese Filter benötigen DuckDB Spatial.

Vor dem Filter prüft der Explorer den betroffenen Datenbereich auf
Projektionsfehler und einen einheitlichen bekannten CRS. Räumlich unabhängige
Bedingungen begrenzen diesen Bereich. Gleichartige AND- oder OR-Ketten
werden gemeinsam betrachtet. Zusätzliche Klammern innerhalb einer solchen
Kette ändern das Ergebnis der Vorprüfung nicht.

## Modell und Daten erkunden

### Das Modell erkunden

```sql
SHOW MODELS
```

```sql
USING DMAV_Grundstuecke_V1_1.Grundstuecke
SHOW CLASSES
```

Die Übersichten beschreiben den Transferplan einschliesslich importierter
Modelle. Sie enthalten auch Deklarationen ohne Objekte in der Lieferung.
`USING` begrenzt die angezeigten Einträge. Die Zähler in SHOW MODELS
beschreiben stets das gesamte jeweilige Modell.

| Anweisung | Spalten in Ergebnisreihenfolge |
|---|---|
| SHOW MODELS | name, language_version, model_version, is_root, topic_count, class_count |
| SHOW TOPICS | name, model, qualified_name, abstract, base_topic |
| SHOW CLASSES | name, model, topic, qualified_name, abstract, base_class, attribute_count, transferable |
| SHOW STRUCTURES | name, model, topic, qualified_name, abstract, base_type, attribute_count, transferable |
| SHOW ASSOCIATIONS | name, model, topic, qualified_name, abstract, base_type, attribute_count, transferable |
| SHOW VIEWS | name, qualified_name, view_kind, base_class, queryable, attribute_count |
| SHOW DOMAINS | name, model, topic, qualified_name, type, mandatory, generic |

`is_root` kennzeichnet ein Wurzelmodell des Transferplans.
`transferable` gibt an, ob der Typ als konkretes Objekt auftreten kann.
`attribute_count` zählt die effektiven übertragbaren Attribute.
Nicht unterstützte Views bleiben mit `queryable == #false` sichtbar.
Die Reihenfolge folgt dem Transferplan, bei Domänen und Views dem
qualifizierten Namen. Eine Übersicht ist eine vollständige Anweisung.
Zusätzliche SELECT-Klauseln wie WHERE oder LIMIT sind hier unzulässig.

### Attribute und Beziehungen entdecken

```sql
DESCRIBE Grundstueck
```

DESCRIBE liefert die Spalten `name`, `kind`, `type`, `cardinality`,
`mandatory`, `unit`, `target`, `declared_in`, `inherited`, `ordered` und
`navigable`. Die übertragbaren Attribute und Rollenenden folgen der
effektiven Slotreihenfolge von SELECT *. Bei Klassen folgen anschliessend
die über Assoziationen erreichbaren Rollen. Views zeigen ihre eigenen
Projektionen. `mandatory` bezeichnet eine positive Untergrenze.
`navigable` setzt einen eindeutigen Namen und einen bekannten Zieltyp voraus.

```sql
DESCRIBE Grundstueck->Liegenschaft
```

Ein Pfad beschreibt den Zieltyp einer Rolle, einer Referenz oder einer
Struktur, bei LIST und BAG den Elementtyp. Die Beschreibung von
`Gebaeude->Gebaeudeeingang` funktioniert auch ohne gespeicherte Eingänge.
Ein skalares Endattribut liefert eine einzelne Beschreibungszeile.
Indizes, Aliase und Elementfilter gehören zur Objektabfrage und sind
bei der Modellbeschreibung ausgeschlossen.

```sql
SHOW RELATIONSHIPS Grundstueck
```

Das Ergebnis enthält `name`, `kind`, `target`, `association`, `source_role`,
`cardinality`, `multiple`, `ordered`, `embedded`, `external` und `navigable`.
Die folgenden drei Spalten ergänzen den Zugriff auf den Link selbst.
`link_path` enthält den eindeutigen Kurzzugriff wie `\subject`,
`qualified_link_path` die qualifizierte Form wie `reviewer[Review]` und
`link_cardinality` die Kardinalität des Linkzugriffs über die Ausgangsrolle.
Ein nicht verfügbarer Pfad ist NULL. Bei Referenzattributen und konkreten
Linkenden sind alle drei Spalten NULL.

Die Kardinalität beschreibt die Modelldeklaration. `multiple` beschreibt
die Navigation vom konkreten Ausgangstyp. So ist Liegenschaft von
Grundstueck aus mehrwertig. Am einzelnen Link GrundstueckLiegenschaft
bezeichnet die Rolle einen Teilnehmer. Referenzattribute haben keine
Assoziation. Bei ANYCLASS ohne gemeinsamen Zieltyp ist `target` NULL.

### Aufzählungen erkunden

```sql
SHOW ENUM Bodenbedeckungsart
```

```sql
SHOW ENUM Bodenbedeckung->Bodenbedeckungsart
```

```sql
USING Hazard_Mapping_LV95_V1_3
SHOW ENUM hazard_area->hazard_level
```

Gib eine Aufzählungsdomäne oder einen Attributpfad an. Der Pfad eignet
sich auch für direkt am Attribut deklarierte Aufzählungen. Qualifiziere
mehrdeutige Domänen mit Modell und gegebenenfalls Topic. Das Ergebnis
enthält alle Knoten der effektiven Aufzählung in Modellreihenfolge,
einschliesslich Erweiterungen und in der Lieferung unbenutzter Werte.

| Spalte | Bedeutung |
|---|---|
| path | Vollständiger Pfad ohne `#`, z. B. `befestigt.Strasse_Weg` |
| depth | Anzahl Pfadsegmente ab 1, wie `ENUM_DEPTH` |
| parent | Übergeordneter Pfad oder NULL auf oberster Ebene, wie `ENUM_PARENT` |
| leaf | TRUE für einen Knoten ohne Kinder |
| selectable | TRUE, wenn der Wert im Gleichheitsvergleich zulässig ist |
| ordinal | Position ab 1 unter den wählbaren Werten, wie `ENUM_ORDER`, sonst NULL |
| name | Letztes Pfadsegment, wie `ENUM_NAME` |
| root | Erstes Pfadsegment, wie `ENUM_ROOT` |
| ordered | Die Aufzählung ist geordnet |
| circular | Die Aufzählung ist zyklisch |

Bei einer gewöhnlichen Aufzählung sind nur Blätter wählbar.
Bei `ALL OF` erhalten auch innere Knoten eine Position. Mit
`IN #befestigt` kannst du in beiden Fällen einen ganzen Zweig abfragen.

### Klassenstatistik

`SHOW CLASSES WITH COUNTS` ergänzt `direct_count` für den exakten Typ
und `total_count` für alle Objekte einschliesslich Unterklassen. Beide
Zähler sind bei leeren Klassen 0. USING begrenzt die sichtbaren Klassen.
Die Zählung berücksichtigt weiterhin alle Unterklassen der Lieferung.

### Datenprofile

`PROFILE Gebaeude` liefert pro effektivem übertragbarem Attribut eine
Zeile in Modellreihenfolge. Geerbte Attribute sind enthalten. Rollen
erscheinen in SHOW RELATIONSHIPS. Profile unterstützen Klassen und
direkte Aufzählungsattribute.

| Spalten | Bedeutung |
|---|---|
| name, type, unit | Attributname, Typ und gegebenenfalls qualifizierte Einheit |
| object_count | Grundgesamtheit einschliesslich Unterklassen |
| value_count, missing_count, undefined_count, invalid_count | Wert, fehlender Slot, explizit undefiniert und Darstellungsfehler |
| unresolved_count, incompatible_count | Ziel fehlt oder Zieltyp passt nicht |
| projection_error_count, unknown_count | Fehlgeschlagene Projektion und unbekannter Zustand |
| distinct_count | Anzahl verschiedener gültiger Skalarwerte, bei anderen Typen NULL |
| minimum, maximum | Exakte numerische Extremwerte, sonst NULL |

Jedes Objekt trägt pro Attribut genau einmal zur Zustandsverteilung bei.
Eine Sammlung zählt als ein Attribut, auch wenn ein Element fehlerhaft ist.
Bei einer leeren Klasse sind die Zähler 0 und die Extremwerte NULL.

```sql
SELECT name, missing_count,
       ROUND(100 * missing_count / object_count, 2) AS FehlendProzent
FROM (PROFILE Gebaeude)
WHERE missing_count > 0
ORDER BY FehlendProzent DESC
```

Das Aufzählungsprofil ergänzt die Spalten von SHOW ENUM um zwei Zähler.
`direct_count` erfasst den wählbaren Wert selbst und bleibt bei
nicht wählbaren Knoten NULL. `total_count` schliesst seine Nachkommen
ein. Modellfremde Werte tragen zu keinem Knoten bei.

```sql
SELECT path FROM (PROFILE Bodenbedeckung->Bodenbedeckungsart)
WHERE selectable AND direct_count == 0
ORDER BY ordinal
```

### Katalog als Quelle

`SELECT c->name FROM (SHOW CLASSES) AS c WHERE c->transferable`
fragt alle Katalogzeilen vor dem Ergebnislimit ab. Auch DESCRIBE, SHOW ENUM
und SHOW RELATIONSHIPS sind zulässig. Ohne Sortierung bleibt die Reihenfolge
des Katalogs erhalten. Die typisierten Spalten unterstützen skalare Ausdrücke,
Gruppen und Aggregate. Sie besitzen keine Objektidentität und keine
Transferzustände. USING gilt für die gesamte Anweisung.

### Doppelte Schlüssel finden

```sql
SELECT TID(g), g->* FROM Grundstueck g WHERE IS_DUPLICATE(g->EGRID)
SELECT g->* FROM Grundstueck g WHERE IS_DUPLICATE(g->NBIdent, g->Nummer)
```

`IS_DUPLICATE` prüft die Kombination der skalaren Pfade über alle
Vorkommen der FROM-Quelle inklusive Unterklassen, ausser bei FROM ONLY.
Jedes Vorkommen eines doppelten Schlüssels trifft zu. Weitere WHERE-Filter,
EXPAND und LIMIT ändern die Vergleichsmenge nicht. Der Test verwendet ausschliesslich Pfade der äusseren FROM-Quelle.
Er ist zum Beispiel in SELECT und im äusseren WHERE zulässig.
Fehlt ein Schlüsselteil (SQL-NULL), ist das Ergebnis unbekannt, auch unter
NOT. Zahlen werden wie beim Gruppieren nach ihrem Dezimalwert verglichen.
Die Prüfung dient der Inspektion und ersetzt keine UNIQUE-Validierung.

## Modellbedingungen untersuchen

Die Bedingung CH040701 aus DMAV_Grundstuecke_V1_1 lässt sich direkt in
SELECT übernehmen. Das Kürzel nach AS benennt die Ergebnisspalte.

```sql
SELECT Nummer, IstVollstaendig, Gesamtflaechenmass,
       IstVollstaendig == NOT(DEFINED(Gesamtflaechenmass)) AS CH040701
FROM Grundstueck
WHERE CH040701 IS NOT TRUE
```

Mit `WHERE Bedingung IS NOT TRUE` siehst du auch Objekte mit unbekanntem
Prüfergebnis. `WHERE NOT(Bedingung)` zeigt nur die falschen Fälle.

### Unterschiede zwischen INTERLIS-Ausdrücken und IQL

IQL 2 verwendet dieselben Ausdrücke über Transferplänen für INTERLIS 2.3
und 2.4. SELECT, WHERE, EXPAND und die Gruppierung bestimmen, welche
Vorkommen ausgewertet werden. Prädikate können unbekannt sein.
`ALL(items WHERE DEFINED(count))` prüft jedes Element einer Sammlung.
Beliebige externe INTERLIS-Funktionen und der Objektmengenausdruck
`ALL(Klasse)` gehören nicht zur IQL. Der Validator bleibt für die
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

Für `SELECT i->details->label FROM Item i` zeigt die Meldung die Kardinalität
der LIST an. Mit `SELECT d->label FROM Item i EXPAND i->details AS d` entsteht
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

## Migration auf IQL 2

Die SQL-Klauseln bleiben erhalten. Im Ausdruck wird aus `i.title = 'Haus'`
neu `i->title == "Haus"`. Dasselbe gilt für `i->*` und Katalogpfade.
Punkte qualifizieren Namen und Aufzählungswerte. Verwende `NOT(...)`,
`#true`, `#false` und `!!` für Zeilenkommentare. Für natives SQL
gelten weiterhin die Regeln von DuckDB.

## Grammatik

Eckige Klammern markieren optionale Teile, geschweifte Klammern Wiederholungen.
Schlüsselwörter sind unabhängig von Gross- und Kleinschreibung. Der
Besitzerschritt `PARENT` ist nur in Grossbuchstaben gültig.
Modellnamen, Member, Aliase und Parameternamen müssen exakt stimmen.

```text
statement   = [USING name ["." name]] (query | listing | description | profile) [";"]
listing     = SHOW (MODELS | TOPICS | CLASSES [WITH COUNTS] | STRUCTURES | ASSOCIATIONS | VIEWS | DOMAINS)
profile     = PROFILE qualifiedName ["->" name]
description = (DESCRIBE | SHOW RELATIONSHIPS | SHOW ENUM) qualifiedName {"->" name}
query       = SELECT [DISTINCT] ("*" | column {"," column})
              FROM ([ONLY] qualifiedName | "(" (listing | description | profile) ")") [[AS] name]
              {[LEFT] EXPAND path AS name [VIA qualifiedName AS name] [AT name]}
              [WHERE predicate]
              [GROUP BY (ALL | value {"," value})] [HAVING predicate]
              [ORDER BY sort {"," sort}] [LIMIT integer]
column      = name "->" "*" | (value | GEOMETRY "(" path ")") [AS name]
aggregate   = COUNT "(" ("*" | [DISTINCT] value) ")"
              | COUNT_IF "(" predicate ")"
              | (MIN | MAX | SUM | AVG) "(" value ")"
sort        = value [ASC | DESC]
value       = predicate
operand     = product {("+" | "-") product}
product     = term {("*" | "/") term}
term        = path | aggregate | literal | "(" value ")"
              | ABS "(" value ")" | ROUND "(" value ["," integer] ")"
              | CASE WHEN predicate THEN value {WHEN predicate THEN value} [ELSE value] END
              | COALESCE "(" value "," value {"," value} ")"
              | (DATE | YEAR | MONTH | DAY) "(" value ")"
              | (TID | OID | BID | CLASSNAME | STATE) "(" path ")"
              | (ENUM_ROOT | ENUM_NAME | ENUM_PARENT | ENUM_DEPTH | ENUM_ORDER) "(" value ")"
              | ENUM_LEVEL "(" value "," (integer | ":" name) ")"
              | ELEMENT_COUNT "(" (DISTINCT path | path [elementFilter]) ")"
              | ("INTERLIS.len" | "INTERLIS.lenM" | "INTERLIS.trim" | "INTERLIS.trimM") "(" value ")"
              | "INTERLIS.isEnumSubVal" "(" value "," value ")"
              | "INTERLIS.inEnumRange" "(" value "," value "," value ")"
              | "INTERLIS.myClass" "(" path ")"
              | "INTERLIS.isOfClass" "(" path "," value ")"
              | "INTERLIS.isSubClass" "(" value "," value ")"
              | "INTERLIS.convertUnit" "(" value ")" | CONVERT_UNIT "(" value "," qualifiedName ")"
              | ("INTERLIS.elementCount" | "INTERLIS.objectCount") "(" path [elementFilter] ")"
              | (ELEMENT_MIN | ELEMENT_MAX | ELEMENT_SUM | ELEMENT_AVG) "(" path ")"
              | (AREA | LENGTH) "(" path ")"
              | DISTANCE "(" path "," POINT "(" x "," y ")" ")"
elementFilter = AS name WHERE predicate
qualifiedName = name {"." name}
path        = step {"->" step}
step        = "PARENT" | (name ["[" qualifiedName "]"] | "\" name) [selector]
selector    = "[" (positiveInteger | FIRST | LAST | predicate) "]"
predicate   = disjunction ["=>" disjunction]
disjunction = conjunction {OR conjunction}
conjunction = truth {AND truth}
truth       = condition [IS [NOT] (TRUE | FALSE | UNKNOWN)]
condition   = NOT "(" predicate ")" | operand
              | operand ("==" | "!=" | "<>" | "<" | "<=" | ">" | ">=") operand
              | DEFINED "(" value ")" | operand ("==" | "!=" | "<>") UNDEFINED
              | path IS [NOT] EMPTY
              | path IS [NOT] OF [ONLY] qualifiedName
              | path IS [NOT] (MISSING | UNDEFINED | INVALID | UNRESOLVED | INCOMPATIBLE)
              | operand [NOT] IN "(" literal {"," literal} ")"
              | operand [NOT] IN ("#" qualifiedName | ":" name)
              | operand [NOT] BETWEEN literal AND literal
              | (CONTAINS | STARTS_WITH) "(" value "," text ")"
              | IS_DUPLICATE "(" path {"," path} ")"
              | ALL "(" path [AS name] WHERE predicate ")"
              | EXISTS "(" path [[AS name] WHERE predicate] ")"
              | EXISTS "(" FROM [ONLY] qualifiedName [AS] name
                {EXPAND path AS name [VIA qualifiedName AS name] [AT name]}
                WHERE predicate ")"
              | (INTERSECTS | WITHIN | DISJOINT) "(" path "," spatialTarget ")"
              | WITHIN_DISTANCE "(" path "," POINT "(" x "," y ")" "," radius ")"
spatialTarget = path | BOX "(" x1 "," y1 "," x2 "," y2 ")"
literal     = text | ">" qualifiedName | (number | ":" name) ["[" qualifiedName "]"] | "#true" | "#false" | "#" qualifiedName
```

Wahrheitstests wie `(count > 0) IS NOT TRUE` ergeben immer wahr oder falsch.
UNKNOWN erfasst ein unbekanntes boolesches Resultat. `A => B` bedeutet
`NOT(A) OR B` und bindet schwächer als OR. Weitere Implikationen
benötigen Klammern.

Gruppenaggregate sind nur in SELECT und HAVING zulässig und können
arithmetisch kombiniert werden. Sie dürfen keine weiteren Gruppenaggregate
enthalten. Zahlen und Parameter sind innerhalb von Rechenausdrücken
zulässig. Als einzelne Literale lassen sich `#true`, `#false` und Klassenwerte wie `>Item` projizieren.

In WHERE, HAVING und Elementfiltern muss das Ergebnis boolesch sein. Doppelte Anführungszeichen begrenzen Text. Zulässige Escape-Sequenzen sind `\"`, `\\` und `\uXXXX`. Zahlen verwenden den
Dezimalpunkt und optional einen Exponenten mit `e` oder `E`.
`!!` und `/* … */` leiten Kommentare ein. Parameter stehen auch anstelle
von Text- und Zahlenliteralen in Funktionen. Namen und LIMIT sind statisch.
LIMIT ist ganzzahlig von 0 bis 2’147’483’647. Pro Abfrage gelten maximal
32’768 UTF-16-Codeeinheiten, 1’024 Tokens, 16 Pfadsegmente und 16
Verschachtelungsebenen in Bedingungen und Rechenausdrücken. Pro Ebene
sind höchstens 16 aufeinanderfolgende Rechenoperationen je Prioritätsstufe zulässig.

## Funktionsübersicht

| Funktion | Verwendung |
|---|---|
| `TID`, `OID`, `BID`, `CLASSNAME` | Identität und konkrete Klasse des aufgelösten Objekts |
| `INTERLIS.myClass`, `INTERLIS.isOfClass`, `INTERLIS.isSubClass` | Klassenwerte und Vererbung |
| `INTERLIS.len`, `INTERLIS.lenM`, `INTERLIS.trim`, `INTERLIS.trimM` | Kanonische Textlänge und äussere Leerzeichen |
| `INTERLIS.isEnumSubVal`, `INTERLIS.inEnumRange` | Echte Nachkommen und inklusive Bereiche |
| `INTERLIS.convertUnit`, `CONVERT_UNIT` | Umrechnung mit kontextabhängiger oder expliziter Zieleinheit |
| `STATE`, `DEFINED` | Transferzustand eines Pfads bzw. Definiertheit eines Werts |
| `EXISTS`, `ALL` | Einen Treffer suchen bzw. alle ausgewählten Elemente prüfen |
| `ELEMENT_COUNT`, `INTERLIS.elementCount`, `INTERLIS.objectCount` | Vorkommen, Strukturen bzw. vollständig bekannte Rollenziele zählen |
| `ELEMENT_MIN`, `ELEMENT_MAX`, `ELEMENT_SUM`, `ELEMENT_AVG` | Pro Besitzer über einen Sammlungsschritt aggregieren |
| `COUNT`, `COUNT_IF`, `MIN`, `MAX`, `SUM`, `AVG` | Ergebniszeilen gruppenweise auswerten |
| `ENUM_ROOT`, `ENUM_NAME`, `ENUM_PARENT`, `ENUM_LEVEL`, `ENUM_DEPTH`, `ENUM_ORDER` | Aufzählungshierarchie und Modellposition |
| `ABS`, `ROUND`, `COALESCE` | Betrag, Rundung und Ersatz für NULL |
| `DATE`, `YEAR`, `MONTH`, `DAY` | Datum und Kalenderbestandteile |
| `CONTAINS`, `STARTS_WITH`, `IS_DUPLICATE` | Textsuche und Prüfung doppelter Schlüssel |
| `GEOMETRY`, `AREA`, `LENGTH`, `DISTANCE` | Geometrieprojektion und Messungen |
| `INTERSECTS`, `WITHIN`, `DISJOINT`, `WITHIN_DISTANCE` | Räumliche Beziehungen und Umkreissuche |
