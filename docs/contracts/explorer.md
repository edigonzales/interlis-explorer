# INTERLIS Object Explorer

Der Explorer bindet eine lokale DuckDB-Datei an einen unveränderlichen
`TransferPlan`. Die Anwendung kann Plan und Reader liefern oder den
gemeinsamen Host für eine lokale XTF-Datei verwenden. Die
[Java-Anleitung](../usage/explorer-sdk.md) beschreibt den Lebenszyklus,
die [Sprachreferenz](../iql/index.adoc) die Abfragesemantik.

## Modulgrenzen

`interlis-explorer` verwendet Modell, Transferkern, XTF-Codecs, DuckDB JDBC
und Gson. Das Paket `guru.interlis.explorer.host` im selben Modul bündelt Modellquellen, Repository-Zugriff,
Compiler-Gate, Transferplanung und Import. `ExplorerSession` besitzt den
temporären Store und sein Verzeichnis; die Sitzung stellt den unveränderlichen
Plan und einen geliehenen schreibgeschützten Store bereit. Gleichzeitige
Sitzungen verwenden getrennte Stores. Aufrufer schliessen offene Cursor vor
der Sitzung. Schliessen, Importfehler und erkannter Abbruch geben die
sitzungseigenen Ressourcen frei. Modellquellen und Repository-Dienste
bleiben beim Aufrufer.

Die `ExplorerSession.open`-Überladung akzeptiert lokale
Suchverzeichnisse für Header-Modelle und fehlende Imports. Verzeichnisse
werden nicht rekursiv durchsucht; ihre Dateien werden nicht automatisch zu
Compilerwurzeln. `ExplorerSession.ModelFailure` kennzeichnet Fehler der
Modellbeschaffung, Kompilierung oder Planung als Untertyp von `IOException`.
`ExplorerSession.openWithModelSources` löst Header-Modelle und Imports über
eine einzige geordnete Liste von Modellquellen auf. Die JVM-Hostauflösung
teilt die Regeln für lokale Ordner und Modellindizes mit dem Validator-CLI.
Explizite ILI-Dateien sind weiterhin Compilerwurzeln. Die Erweiterung ist
additiv und ändert weder die bisherigen `open`-Aufrufe noch die
veröffentlichte Compiler-SDK-Vertragsversion oder die Speicherprojektion.

Der DBeaver-Host setzt den XTF-Ordner vor die zusätzlichen Modellquellen und
`https://models.interlis.ch/` immer an das Ende. Bisher getrennt gespeicherte
Verzeichnisse und Repository-URLs werden in dieser Reihenfolge übernommen;
explizite ILI-Dateien bleiben erhalten. Die frühere abschaltbare öffentliche
Quelle entfällt. Diese Änderung betrifft die hostlokale Verbindungskonfiguration,
nicht die veröffentlichte Compiler-SDK-Vertragsversion.
**Check XTF** liest ausschliesslich den Header ohne Modellauflösung oder Import.
Ein lesbarer Header ist weder eine vollständige Syntax- noch eine Datenvalidierung.

Swing legt Beschriftungen und Anzeigelimits fest. Der Kern liefert die
gemeinsame [Inspektionshierarchie](#objektinspektion) aus Objektwerten und
geladenen Beziehungen. Swing erfasst den ursprünglichen Basket und die
Objektkonsistenz vor einer Einzelprüfung.
Die unabhängige Prüfung kann nach Schliessen des Stores laufen.
Die neue Host-API und die XTF-Headerabfrage sind additive JVM-Einstiege.
Die veröffentlichten Compilerverträge und das Explorer-Speicherformat
bleiben gleich.

Die Signaturen der qualifizierten IQL-Standardfunktionen werden gemeinsam
für Parser, Bindung und Vorschläge beschrieben. Die Textlänge verwendet
die Unicode-Gewichte des Modells. Die SQL-Auswertung benötigt weder eine
registrierte Java-Funktion noch zusätzliche Tabellen im Store.

`Iql.complete(text, caret)` ergänzt Schlüsselwörter und eingebaute
Funktionen ohne Transferplan. Die bestehende Überladung mit Transferplan
ergänzt zudem Modellelemente. Beide liefern unveränderliche Vorschläge mit
UTF-16-Ersetzungsbereichen und lassen Kommentare und Textliterale aus.
Die Überladung ist additiv; die veröffentlichte Compiler-SDK-Vertragsversion
bleibt unverändert.

Die Bindung löst Einheitenfaktoren über dieselbe Modellfunktion wie
Compiler und Validator auf. Umgerechnete Werte tragen einen synthetischen
numerischen Typ mit der Zieleinheit und ohne erfundene Modellgrenzen.
Klassenwerte bleiben innerhalb der IQL typisiert und erscheinen im Cursor
als voll qualifizierter Name. Die Java-Schnittstelle und die physischen
Projektionen bleiben unverändert.

## Objektinspektion

`ObjectInspection` bindet ein `StoredObject`, seinen `TransferPlan` und
das Ergebnis von `DuckDbStore.relationships` aus derselben Sitzung.
`attributes()` folgt der effektiven Modellreihenfolge, auch in konkreten
Unterstrukturen. Die unveränderlichen Einträge unterscheiden fehlende,
explizit undefinierte und fehlerhafte Transferwerte. LIST und BAG behalten
Lieferreihenfolge und Mehrfachvorkommen; nur LIST-Elemente werden einsbasiert
beschriftet. `links()` enthält eingebettete und eigenständige Links in
der Reihenfolge der Beziehungsabfrage. Ihre Kinder tragen effektive Rollen
und Linkattribute. `linksLimited()` gilt auch bei einer Grenze von null.

`Entry.path()` identifiziert einen Eintrag innerhalb des inspizierten Objekts
und bleibt beim erneuten Laden desselben Objekts in derselben Sitzung stabil.
Attributpfade verwenden qualifizierte Slotnamen und nullbasierte Indizes.
Ein Linkpfad bezieht die Position seines Trägers und den Einbettungspfad ein;
bei einem eigenständigen Link genügt die eigene Objektposition.
`Entry.occurrence()` liefert für gespeicherte Werte die Trägerposition
und den exakten `Occurrence.valuePath()` aus der Abfrageherkunft.
`pathTo(occurrence)` übersetzt diese Herkunft in den Inspektionspfad.
Bei einem eigenständigen Link hat das direkt angezeigte Attribut Vorrang
vor seiner Kopie unter dem Linkeintrag. Eine implizite Rolle hat keinen
gespeicherten Wert. Bei einer blossen eingebetteten Referenz teilen sich der
Linkeintrag und seine explizite Rolle dieselbe Herkunft; die Zuordnung wählt
den Linkeintrag.

`children()` berechnet nur die nächste Ebene aus geladenen Daten. Eindeutige
Identitätstreffer liefern die Zielposition, auch wenn die Zielklasse nicht
modellkompatibel ist. Unaufgelöste und mehrdeutige Referenzen behalten ihren
Originalwert ohne Zielposition. Der Client lädt das Ziel erst auf Benutzeraktion.
DBeaver verwendet dafür `Entry.targetPosition()` auch bei verschachtelten
Referenzen und Assoziationsrollen. Der Verlauf ist UI-Zustand der jeweiligen
Sitzung und stellt Expansion und Auswahl anhand von `Entry.path()` wieder
her. Die öffentliche Explorer-API und die Speicherprojektion bleiben durch
diese Plugin-Funktion unverändert.
Die JVM-API ergänzt den lokalen Explorer-Vertrag. `ObjectRelationships.Association`
behält seine bisherigen Accessors und seinen fünfparametrigen Konstruktor.
Die zusätzlichen Record-Komponenten `valuePath` und `bareReference` gehen
in den Record-Vergleich ein. Die veröffentlichte Compiler-SDK-API enthält
den Explorer nicht; ihre Vertragsversion und die Projektionsversion 4
bleiben gleich.

## Profile

| Eingang | Import und Abfrage | Export |
|---|---|---|
| Xtf23Reader mit FULL-Baskets | ja | Xtf23Writer |
| Xtf24Reader mit FULL-Baskets | ja | Xtf24Writer |
| Neutraler TransferReader ohne deklarierte XTF-Kodierung | ja | gesperrt |

Ein Store nimmt genau eine vollständige Lieferung mit einem frischen,
an denselben Plan gebundenen Reader auf. Inkrementelle Zustände,
OIDSPACE-Aliase und LINEATTR-Nutzdaten liegen ausserhalb des Profils.
Die Quellkodierung gemäss `TransferReader.xtfEncoding()` bleibt erhalten.
Ein Export ist eine erneute Kodierung der Ereignisse. Der Writer darf
darstellungsfehlerhafte Werte ablehnen. Ein abgebrochener Export kann einen
Teil des Zielstroms beschrieben haben. Der gemeinsame Host wählt den Reader
anhand des XTF-Headers und öffnet XTF 2.4 mit dem Leseprofil DMAV 1.1.

Die Standardmethode verwendet `ImportMode.STRICT` und verwirft den ganzen
Import bei Darstellungsfehlern oder ungültigen Ordnungspositionen.
`INSPECT` bewahrt diese Werte samt Fehlerdaten auf. Der gemeinsame Host verwendet
INSPECT. Syntax-, Protokoll- und Ressourcenfehler des Readers bleiben
in beiden Modi wirksam. Die fachliche Prüfung erfolgt separat gemäss
[Transfervertrag](https://github.com/edigonzales/interlis-transfer/blob/main/docs/contracts/transfer-and-validation.md) und [Validierungsvertrag](https://github.com/edigonzales/interlis-validator/blob/main/docs/contracts/transfer-and-validation.md).

## Persistenz und Kompatibilität

Das interne Speicherformat verwendet Projektionsversion **4**. Ein neuer
Header enthält die ursprünglichen Transferangaben, die optionale XTF-Kodierung,
einen SHA-256-Fingerabdruck und die deklarierten Slotnamen für Diagnosen.
Der Fingerabdruck berücksichtigt Modell- und Transfernamen, Versionen,
Topics, generische Bindungen, OID-Regeln, Vererbung, die geordneten
effektiven Slots, deklarierte und effektive Typen, Rollen, Kardinalitäten,
Einheiten, Bezugsrahmen, Aufzählungen und Geometriebeschreibungen.
Quellpositionen, Kommentare, lokale Symbolnummern und Snapshot-IDs gehen
nicht ein. Eine Neukompilierung derselben Deklarationen bleibt verwendbar.
Eine Abweichung oder ein alter Header ohne Signatur führt beim Öffnen zu
`IllegalArgumentException`. In diesem Fall die Originaldatei mit dem
passenden Modell in einen neuen Store importieren. Der Fingerabdruck
prüft die Transferkompatibilität und trifft keine Aussage über fachliche
Gültigkeit oder Authentizität einer fremden Datei.

| Tabelle | Inhalt |
|---|---|
| transfer, basket | Kopf, Topics, Reihenfolge, Konsistenz, generische Bindungen und Basketidentität |
| object | Position des Vorkommens, Basket, konkreter Typ, TID/OID, Identität, Konsistenz und vollständige getaggte JSON-Felder |
| reference | Originalverweis, Pfad, Schlüsselart und gegebenenfalls eindeutige Zielposition |
| scalar | Text, Wahrheitswert, Datum, Uhrzeit, Zeitstempel, Zahl und normalisierte exakte Dezimalschreibweise |
| value_state | Nur explizit undefinierte und fehlerhaft dargestellte Werte einschliesslich ungültiger Referenzpositionen |
| collection_element | Ein Eintrag je LIST- oder BAG-Element mit Objektposition, Sammlungspfad, nullbasiertem Index und gegebenenfalls konkretem Strukturtyp |
| geometry | Vorkommen, CRS, native Geometrie oder Projektionsdiagnose |
| association, association_role | Linkvorkommen, Rollenenden, Schlüssel, Ordnungspositionen und Zielpositionen |

Beim Import und beim Neuaufbau der Projektionen schreibt der DuckDB-Appender
die von `GeometryProjection` erzeugten WKB-Bytes direkt in die native Spalte
`geometry.geom`. Bei einem Projektionsfehler enthält diese Spalte NULL und
`projection_error` die Diagnose. Die Geometrien gehören zur selben Transaktion
wie die übrigen Projektionen.

Beim schreibenden Öffnen bindet der Explorer die Datei mit
`ROW_GROUP_SIZE 16384` ein. Die eigene Importverbindung verwendet dieselbe
eingebundene Datenbank. DuckDB kann so grosse Objekt- und Geometriespalten
bereits während des Imports in kleineren Zeilengruppen auf die Platte schreiben.
Der Explorer leert die Appender nach jeweils 256 Transferobjekten und am
Ende des Transfers. Die Anzahl der Tabellenzeilen pro Objekt variiert je
nach Projektion. Der gesamte Import bleibt eine einzige Transaktion.

Neue Stores verwenden ZSTD für `object.fields`. Beim Anlegen der Projektionen
setzt der Explorer `geometry_minimum_shredding_size = 0`. Damit kann DuckDB
auch in kleinen Zeilengruppen mit gleichartigen Geometrien die Koordinaten
getrennt speichern und komprimieren. Für `geometry.geom` gibt der Explorer
`USING COMPRESSION DICT_FSST` vor. So vermeidet DuckDB bei gemischten
Zeilengruppen die aufwendige ZSTD-Dekompression beim Zugriff über den R-Tree.
Zu grosse Geometrien speichert DuckDB in solchen Gruppen unkomprimiert.
Für getrennt gespeicherte Koordinaten und Listen wählt DuckDB die Kompression
weiterhin automatisch.

Die Positionsnummer eines Objekts gilt innerhalb der Datei, auch ohne
TID/OID. Der Wertpfad besteht aus qualifizierten Slots und nullbasierten
Indizes. Die IQL-LIST-Position ist einsbasiert. Die vollständigen Objektwerte
bleiben massgeblich für Rückexport und Inspektion. Beim schreibenden Öffnen
eines kompatiblen signierten Bestands mit älterer oder fehlender Projektionsversion
ersetzt der Store die abgeleiteten Tabellen und Indizes in einer Transaktion.
Die gespeicherten Objekte und deren bisherige Kompression bleiben erhalten.
Ein schreibgeschützter Store verlangt fertige Projektionen in der aktuellen
Version. Eine neuere Projektionsversion wird auch beim schreibenden Öffnen
abgelehnt. Die physischen Spalten und JSON-Indizes sind intern.

Für skalare Attribute, Geometrien und Referenzen ergibt sich MISSING aus
dem Fehlen eines typisierten Vorkommens und eines Eintrags in `value_state`
bei vorhandenem Besitzer. Ein unerreichbarer Besitzer ergibt UNKNOWN.
Ein unmögliches Datum bleibt über die Kombination aus Text und fehlendem
Datumswert als INVALID erkennbar. Gruppierung und DISTINCT berücksichtigen
dieselben Zustände. EXPAND, EXISTS und Elementaggregate verwenden dieselben
gespeicherten Sammlungselemente bzw. typkompatiblen, eindeutig aufgelösten
Linkvorkommen. Ein Filter gehört zum gebundenen Sammlungsschritt. Die
SQL-Erzeugung wertet ihn vor der optionalen Erweiterung im Elementkontext
aus und erhält Mehrfachvorkommen, ursprüngliche Positionen und Wertpfade.
Der Schlüssel für wiederverwendete Ausdrücke umfasst den Filter einschliesslich
Parameternamen. Die Projektionen bleiben auf Version 4. Die Erweiterungen
betreffen die Abfragesprache, die öffentliche Java-API bleibt unverändert.

IS EMPTY verwendet die Existenz eines passenden Vorkommens, die Erreichbarkeit
des Besitzers und bei LIST und BAG die Zustände aus `value_state`. GROUP BY ALL
leitet die Schlüssel aus den gebundenen skalaren SELECT-Ausdrücken ab und
verwendet die Zustandssemantik der expliziten Gruppierung.

Der Import verwendet eine eigene Transaktion bis einschliesslich
Referenzauflösung, Geometrieprojektion und Indizes. Fehler und erkannter
Abbruch führen zum Rollback. TID- und OID-Kandidaten bilden getrennte
Schlüsselmengen. Der Abgleich verwendet Gleichheit von Schlüsselart und
Wert, prüft lokale bzw. externe Sichtbarkeit und einen expliziten Zielbasket.
Nur ein eindeutiger Treffer erhält eine Zielposition. IQL prüft zusätzlich
die Zielklasse. Geometrieprojektionen können Kreisbögen approximieren.
Die ursprüngliche Kurve bleibt im Transferwert.

## Abfrage und Versionen

`IqlSyntax` liest die Syntax. `IqlBinder` bindet über `IqlModel` die Pfade,
Typen, Kardinalitäten, Literale, Gruppen, Sortierschlüssel und Projektionen.
Die Vervollständigung verwendet dasselbe Modell. Die gebundene Abfrage ist
unveränderlich. `IqlSql` erzeugt pro Gültigkeitsbereich die benötigten
Joins, SQL-Parameter und räumlichen Vorprüfungen. `IqlPaths` bindet die
physischen Vorkommen, `IqlScalars` rendert Berechnungen und Vergleiche,
`IqlSpatial` die Raumoperationen und `IqlResults` die sichtbaren Spalten
und die Cursor-Metadaten. DuckDB plant die
Ausführung. Bei einfachen Klassenabfragen in Transferreihenfolge ohne
Filter, EXPAND, Gruppierung, Aggregation oder DISTINCT begrenzt der
Generator die Quellobjekte vor den Projektionsjoins. Das Hostlimit
berücksichtigt eine zusätzliche Zeile für die Erkennung der Kürzung.
Das IQL-Limit bleibt eine harte Obergrenze.
`QueryCursor` trennt Werte, Zustände und Herkunft. Für den internen Cursor
ordnet der SQL-Generator jeder sichtbaren Spalte die benötigten Metadaten zu.
Konstante Wertpfade bleiben im Abfrageplan. Identische SQL-Ausdrücke für
Positionen, variable Pfade und Wertzustände werden nur einmal übertragen.
Bei abweichenden effektiven Attributen, Sammlungsindizes und Rollenenden
bleibt der konkrete Pfad der jeweiligen Zeile massgeblich. Geometrien
verwenden dieselbe Herkunft wie der Originalwert und behalten CRS und
Projektionsdiagnose. Die Spaltenfolge von `Iql.Compiled.previewSql()`
bleibt unverändert.
`ExplorerQueries` begrenzt die Vorschau und bietet daneben natives
schreibgeschütztes SQL an.

Berechnete Bedingungen liefern `Kind.BOOLEAN` und im Cursor einen
`Boolean` oder bei unbekanntem Ergebnis `null` mit `State.NULL`. Sie haben
keine eigene Transferwertquelle. Die Zeilenherkunft bleibt bei navigierbaren
Abfragen erhalten. Direkt projizierte boolesche Attribute behalten ihren
Transferzustand. Nur in Filtern, die ausschliesslich TRUE übernehmen, darf
der Generator FALSE und UNKNOWN gleich behandeln. Gruppierte Bedingungen
werden vor der Gruppierung einmal als boolesche Schlüssel gebunden.

COUNT_IF ist ein Gruppenaggregat vom Typ NUMBER. Die Bedingung wird
im Zeilenkontext der Gruppe gebunden. Der SQL-Generator verwendet
`COUNT(*) FILTER (WHERE …)`. Auch eine leere Eingabe ergibt eine
definierte Anzahl. Java-API und Projektionen bleiben unverändert.

ALL verwendet dieselbe Elementrelation wie EXISTS. Die Pfadauswahl
erfolgt vor der dreiwertigen Prüfung. Eine gemeinsame Aggregation pro
Besitzer ermittelt die Gegenbeispiele und die unbekannten Ergebnisse.
Ein Gegenbeispiel entscheidet vor UNKNOWN. Die Erreichbarkeit und der
Sammlungszustand folgen IS EMPTY. Räumliche Vorprüfungen für die Bedingung
berücksichtigen den Pfadfilter. Der Generator verwendet identische
Prüfungen im selben Kontext erneut, sofern sie keine eigenen räumlichen
Vorprüfungen benötigen.

Die IQL-Erweiterungen für Sammlungen, STATE, Aggregate und räumliche
Messungen verwenden die bestehenden Tabellen und Cursor-Typen.
Messwerte sind berechnete NUMBER-Spalten ohne Modellattribut. Der Binder
prüft ihre Einheit. Messungen und räumliche Vergleiche verwenden die native
Geometrie und prüfen Projektionen und CRS im jeweiligen Abfragekontext.
Die neuen Funktionen werden nur in Aufrufsyntax erkannt. Das Speicherformat
und die Versionen der veröffentlichten Verträge bleiben unverändert.

Auch Aufzählungszweige, Elementaggregate, Arithmetik, qualifizierte
Slotlisten, Identitätspfade, LEFT EXPAND, Klassentests und doppelte Schlüssel
erweitern ausschliesslich die Abfragesprache. Der Binder verwendet die
effektiven Aufzählungs- und Klassenhierarchien des Transferplans. Aggregation
über Elemente und Duplikatprüfung erhalten die äusseren Vorkommen. Bei
fehlendem Element in LEFT EXPAND verweist die Zeile auf den Besitzer.
Berechnete Spalten haben kein eigenes Transfervorkommen. Die zusätzlichen
Ausdrücke nutzen die bestehenden Projektionen, Parametertypen, Cursorwerte
und Diagnosecodes. Der Java-Vertrag, die veröffentlichten Vertragsversionen
und das Speicherformat bleiben unverändert.

Die Cursor- und Navigationsmethoden erweitern die Java-API des lokalen
Explorer-Moduls. Die bisherigen Einstiegspunkte und Preview-Records bleiben
erhalten. Verhaltensänderungen betreffen die beschriebenen IQL-Korrekturen,
die ausdrückliche Exportbindung und die Ablehnung alter Store-Dateien.

`IqlView` bildet einfache Projektionsviews aus dem gebundenen semantischen
Graphen auf ihre Basisklasse ab. Der Store materialisiert keine View-Zeilen.
Sichtbare Attribute, Selektionen und die Herkunft ihrer Werte stammen aus
derselben Revision. Modellconstraints werden beim Abfragen nicht validiert.
Für räumliches EXISTS verknüpft DuckDB die beiden Geometriemengen und prüft
die Zugehörigkeit der äusseren Vorkommen. Die Vorprüfung liest CRS und
Projektionsfehler für beide Mengen getrennt.

Die interne Projektionsversion steigt von 3 auf 4. `scalar.time_value` und
`scalar.datetime_value` sind lokale TIME- bzw. TIMESTAMP-Werte. Das Original
bleibt in `text_value` und im Objekt erhalten. Der reguläre Neuaufbau beim
schreibenden Öffnen erzeugt auch diese Spalten aus dem Original.
`QueryCursor.Kind` erhält TIME und DATETIME. Bisher als TEXT gelieferte
Zeitwerte haben nun Java-Zeittypen. Aufrufer mit vollständigen Enum-Switches
müssen diese Fälle ergänzen. Die IQL-Syntax wird erweitert. Das Modul ist kein
Bestandteil der veröffentlichten Compiler-API. Deren Vertragsversion sowie
die Versionen von Diagnosekatalog und Bridge bleiben unverändert.

## IQL-Diagnostik

Die Bindung erzeugt kontextbezogene Hinweise aus dem Transferplan. Dieselben
Quellen, übertragbaren Attribute und effektiven Rollen stehen der
Autovervollständigung zur Verfügung. Die Ähnlichkeitssuche läuft nur nach
einem Fehler und nennt höchstens fünf Alternativen in deterministischer
Reihenfolge. Der Datenbestand beeinflusst die Auswahl nie. Für die
maschinelle Auswertung dienen Diagnosecode und halboffener UTF-16-Bereich.
Der englische Meldungstext kann sich ändern.

`Iql.QueryException.corrections()` stellt unveränderliche Alternativen bereit.
Jede `Iql.Correction` enthält mindestens ein `Iql.TextEdit`. Bereiche beziehen
sich auf dieselbe Textrevision, sind aufsteigend sortiert und überschneiden
sich nicht. Der Host entscheidet über die Anwendung jeweils einer Alternative
und kompiliert den geänderten Text erneut. Die Erweiterung ist additiv.
Konstruktoren, Diagnosecodes, Projektionsversion 4 und veröffentlichte
Compilerverträge bleiben unverändert.

## Hierarchische Aufzählungspfade

Der Binder prüft den effektiven Aufzählungstyp. Die Ebene von `ENUM_LEVEL`
gehört zur Identität des Ausdrucks. Die Hierarchiefunktionen lesen den
übertragenen Pfad aus der Skalarprojektion, auch bei einem unbekannten
Modellwert. Das Ergebnis ist berechnet und besitzt keine eigene
Wertvorkommensidentität. Die Projektion bleibt auf Version 4.

`ENUM_ORDER` verwendet die effektive Reihenfolge aus `EnumerationType`.
Blätter und bei `ALL OF` auch innere Knoten erhalten fortlaufende Positionen
ab 1. Für kleine Aufzählungen erzeugt der SQL-Generator einen CASE-Ausdruck,
für grössere eine eindeutige VALUES-Relation mit LEFT JOIN. Die Zuordnung
bleibt in der jeweiligen Abfrage und wird bei wiederholtem Zugriff auf
dieselbe Skalarspalte geteilt. Bei explizitem ORDER BY verwendet auch der direkte Aufzählungswert diese
Position, einschliesslich ungeordneter und zirkulärer Aufzählungen.
Die frühere alphabetische Sortierung gruppierter Aufzählungen entfällt.
Die Zulässigkeit von Vergleichen bleibt unverändert.
Bei berechneten Aufzählungen in gruppierten Abfragen bestimmt CASE
die Position auf der Ergebnisebene. Ein zusätzlicher Join vor der
Gruppierung könnte hier den berechneten Schlüssel noch nicht auswerten.
Die Modellposition ist funktional vom
Gruppenschlüssel abhängig und teilt keine Gruppe. Ein unbekannter Wert hat
keine Position. An der Speicherung und am Transferplan ändert sich nichts.

## Modellkontext

Die Bindung verwendet die Deklarationen des aktuellen Transferplans.
Die Namensart ergibt sich aus der Verwendung. So berücksichtigt `DESCRIBE`
auch Strukturen, `FROM` nur abfragbare Quellen. Bei Views gilt der Name
der View, auch wenn die Basisklasse in einem anderen Topic liegt.

1. Ein deklarierter Vollname hat innerhalb der zulässigen Namensart Vorrang.
2. `Topic.Name` sucht im Modell aus `USING`, sonst in allen Modellen.
   Das explizite Topic ersetzt ein voreingestelltes Topic.
3. Ein einfacher Name muss im Kontext eindeutig sein. Ohne Kontext gilt
   der gesamte Transferplan. Einheiten behalten die Regeln für ihre
   Bindungsnamen und vordefinierte Kürzel.

`USING` gilt für eine Anweisung. Fehlende Treffer im gewählten Modell
führen zur Bindungsdiagnose. Objektzahlen, Basket und Reihenfolge der
Modelle beeinflussen die Auswahl nicht. Bei den Modellübersichten grenzt
`USING` die aufgelisteten Deklarationen ein. Dieser Listenfilter gilt
unabhängig von der Namensauflösung einzelner Katalogziele.

Gebundene Ausdrücke vergleichen Deklarationsidentitäten. Verschiedene
Schreibweisen derselben Deklaration können damit denselben Filter oder
Gruppierungsschlüssel bezeichnen. Diagnosen und Ersetzungen verwenden
die ursprünglichen UTF-16-Bereiche. Die Ergänzung um `Topic.Name` ist
additiv. IQL, Java-Signaturen, Diagnosecodes und Projektionsversion 4
bleiben unverändert. Die Auflösung benötigt keine weiteren Speicherdaten.

## Modellübersichten

Der Parser unterscheidet SELECT und Kataloganweisungen. Der Katalog
liest den Transferplan und die Deklarationen des zugehörigen semantischen
Graphen. Seine Spalten sind fest vorgegeben. DuckDB erhält die Zeilen als
einen JSON-Parameter und erzeugt mit `from_json` und `unnest` eine typisierte,
explizit sortierte Relation. Auch ein leeres Ergebnis hat ein vollständiges
Spaltenschema. Der Cursor benötigt dafür keine SELECT-Projektion.
Es gibt keine zusätzlichen Tabellen und keine Änderung der Projektionsversion.
Die Sprachergänzung lässt öffentliche Java-Verträge und deren Versionen unverändert.

DESCRIBE und SHOW RELATIONSHIPS verwenden dieselben effektiven Slots,
Rollen und gemeinsamen Zieltypen wie die Objektbindung. Die statische
Pfadauflösung kann Sammlungen ohne Zeilenvervielfachung durchlaufen.
Ihre Reihenfolge folgt bei Klassen zuerst den Attributen, dann den
sichtbaren Rollen in Transferplanreihenfolge. Assoziationsobjekte behalten
die Slotfolge einschliesslich konkreter Rollenenden. Der Katalog prüft
keine referenzielle Existenz und liest keine Transferobjekte.
Die zusätzlichen Spalten `link_path`, `qualified_link_path` und
`link_cardinality` stehen am Ende von SHOW RELATIONSHIPS. Die bisherigen
Spalten behalten ihre Positionen. Pfadvorschläge und Korrekturen verwenden
dieselben sichtbaren Ausgangsrollen wie der Binder.

SHOW ENUM verwendet die effektive Aufzählung der Domäne oder des
Attributs in der Reihenfolge des Compilers. Dieselbe Entscheidung über
Blätter und `ALL OF` steuert Gleichheitsvergleiche, `ENUM_ORDER` und
die Spalten `selectable` und `ordinal`. Eine reine Kategorie ohne
zulässigen Einzelwert behält ihre Zeile und hat keine Position.

Der Katalog serialisiert höchstens die angeforderte Anzahl Zeilen
und eine weitere Zeile zur Kürzungserkennung. Das Speicherformat und
die Projektionsversion 4 bleiben unverändert.

## IQL

Die [Sprachreferenz](../iql/index.adoc) definiert die Ausdruckssyntax.
Die interne Vertragsversion 2 kennzeichnet den inkompatiblen Syntaxwechsel.
Die [SDK-Dokumentation](../usage/explorer-sdk.md#herkunft-der-abfrageergebnisse)
beschreibt die Herkunft von Zeilen und Zellen.
Die Java-Schnittstellen, Projektionen der Version 4 und das native SQL
bleiben beim Sprachwechsel unverändert.

Kataloge als SELECT-Quellen liefern ihre vollständige, typisierte Relation
mit stabiler Reihenfolge an denselben Binder und SQL-Generator wie
Objektabfragen. Die Ausgabebegrenzung greift nach der Aggregation.
Katalogzeilen und berechnete Zellen haben keine künstliche Transferherkunft.

### Ausdrücke, Berechnung und Herkunft

Die inkompatible Änderung betrifft ausschliesslich die IQL-Sprache.
Es gibt keine neue veröffentlichte Java-, Compiler-, Transfer- oder
Validatorvertragsversion. IQL verwendet die Modellsemantik des
übergebenen Plans für INTERLIS 2.3 und 2.4.

Der Binder verweist bei Aliasen auf den bereits typisierten Ausdruck.
Direkte Wertpfade behalten ihre Vorkommensidentität. Berechnete Ergebnisse
wie CASE und arithmetische Ausdrücke sind eigenständige Skalare.
Koordinatenachsen beziehen die exakte Zahl aus der gespeicherten Koordinate
und behalten deren Herkunft. Vergleiche geordneter Aufzählungen verwenden
die gemeinsame effektive Ordnung. Die Produkt- und Quotientenberechnung
arbeitet innerhalb von DuckDB mit skalierten Ganzzahlen und einer
Ergebnisskala von 18. Division durch null liefert NULL.

Die Aliasauflösung erhält den gebundenen Pfad für Operationen mit
Transferherkunft. Wertfunktionen prüfen den effektiven Ergebnistyp.
Elementfilter und unabhängige Quellen behalten ihren eigenen Namensraum.
Die Erweiterung betrifft IQL und lässt die veröffentlichten Java-Verträge
und die Projektionsversion 4 unverändert.

EXISTS und ALL binden Auswahl und anschliessende WHERE-Prüfung
am selben Element. Die SQL-Erzeugung verwendet dafür dieselbe
Elementrelation mit getrennten Aliasbereichen. Räumliche Vorprüfungen
der WHERE-Bedingung berücksichtigen die Vorauswahl.

DEFINED unterscheidet nach Auflösung der Aliase zwischen der dreiwertigen
Pfadprüfung und der Ergebnisprüfung. Berechnete Skalare und Katalogfelder
sind bei NULL oder leerem Text undefiniert. Ausdrucksfehler werden
weitergegeben. Die Prüfung erzeugt keine zusätzlichen Transferzustände.

Die Autovervollständigung nutzt die Argumentprüfungen des Binders und
Typbeschreibungen des Katalogs. Sie kann vollständige frühere SELECT-Spalten
mit der aktuellen Quelle separat binden. Dafür sind weder eine vollständige
Abfrage noch ein Store nötig. Diagnose- und Ersetzungsbereiche beziehen
sich auf die aktuelle Eingabe. `Iql.highlights(text)` ergänzt die Editor-API
um lexikalische Bereiche für Schlüsselwörter, Zahlen und Zeichenketten.
Die Scan-Reihenfolge und halboffenen UTF-16-Offsets gelten auch für
unvollständige Eingaben. Die Ergänzung ist additiv im lokalen Explorer;
veröffentlichte Vertragsversionen und Speicherprojektion 4 bleiben gleich.

### Objektvergleiche und eingebettete Strukturen

Der Binder unterscheidet den Vergleich zweier einwertiger Objektpfade von
skalaren Vergleichen. Für `==` und `<>` zählt das aufgelöste Vorkommen
innerhalb der Lieferung. Klassenobjekte verwenden die Objektposition,
Projektionsviews die Identität des Basisobjekts. Bei eigenständigen und
eingebetteten Links verwenden alle Zugangswege dieselbe Assoziations-ID.
Die beiden Identitätsräume bleiben getrennt, auch bei dynamischen Zielen.
TID, OID und die Kombination der Teilnehmer sind keine Vergleichsschlüssel.

Jeder Pfad muss genau ein typverträgliches Ziel erreichen. Fehlt diese
Gewissheit auf einer Seite, liefern beide Operatoren UNKNOWN. Ein bekanntes
Linkvorkommen bleibt auch bei einem unaufgelösten Teilnehmer vergleichbar.
Direkt ausgegebene Referenzwerte, Zustandstests und Vergleiche mit
`UNDEFINED` behalten ihre bisherige Bedeutung.

Der exakt geschriebene Pfadschritt `PARENT` erweitert das Inspektionskonzept
in IQL. Der Binder führt den unmittelbaren Strukturkontext mit. Die
SQL-Erzeugung erhält das konkrete Besitzervorkommen einschliesslich seines
Wertpfads. Eine Rolle oder Referenz beginnt einen neuen Objektkontext.
Ein expliziter Alias `PARENT` bleibt am Pfadanfang vorrangig.

Der Rückweg setzt ein vorhandenes Strukturelement voraus. Auch bei
`LEFT EXPAND` oder einem fehlenden Listenindex darf kein Wert des Besitzers
über ein fehlendes Kind sichtbar werden. Die Zeileninspektion bleibt davon
unabhängig. Bei vorhandenen Elementen beziehen sich `occurrence(column)` und
`sourceValue(column)` direkter Originalwerte auf den erreichten Besitzerpfad.
Die Navigation erfordert keine zusätzliche Abfrage pro Zeile.

Die Erweiterungen sind additiv in IQL. Öffentliche Java-Signaturen,
Diagnosecodes, Compilerregeln, Store-Format und Projektionsversion 4
bleiben unverändert.

### Bestandsstatistiken

SHOW CLASSES WITH COUNTS verbindet die Typzählung mit den im Transferplan
bekannten Unterklassen. PROFILE verbindet effektive Slots mit der
Grundgesamtheit und den Skalar-, Geometrie-, Referenz- und Zustandsprojektionen.
Explizite Fehler haben Vorrang vor abgeleiteten Projektionsfehlern.
Bei Containern werden zusätzlich die vorhandenen Schlüssel in object.fields
ausgewertet. Die Anzahl fehlender Werte ergibt sich als Differenz zur
Grundgesamtheit. Die Aufzählungsstatistik zählt zuerst vollständige
Wertpfade und verteilt die Häufigkeiten auf die gültigen Modellknoten.
Diese Berechnungen benötigen weder weitere Tabellen noch einen Store-Umbau.

## Assoziationspfade

Die Modellpfade wurden in Kopien von RelationsDemo und
DMAV_Grundstuecke_V1_1 mit je zwei zusätzlichen Bedingungen der Form
`MANDATORY CONSTRAINT INTERLIS.objectCount(Pfad) >= 0;` beim Besitzer
geprüft. Der Compiler bindet unterschiedliche Schritte.

| Ausgangspunkt | Assoziationsvorkommen | Auswahl über die Ausgangsrolle bis zum Ziel |
|---|---|---|
| Parent | `\items` | `parent[Link]->items` |
| Grundstueck | `\Liegenschaft` | `Grundstueck[GrundstueckLiegenschaft]->Liegenschaft` |

Im ersten Fall bindet der Compiler einen `AssociationAccessStep` mit
`associationObject=true`. Im zweiten Fall folgt auf den
`AssociationSourceStep` ein `RoleStep`. Assoziation und Ausgangsrolle stimmen
in beiden Formen überein. Die Ausgangsrolle ist wesentlich, wenn dieselbe
Klasse mehrfach an der Beziehung teilnimmt. Bei n-ären Beziehungen lässt
sich die Kardinalität des gesamten Pfads nicht aus der Zielrolle allein ableiten.

In Sauge ergaben diese IQL-Abfragen nach Sortierung dieselben 1’458
Paare einschliesslich Mehrfachvorkommen. Zwei Grundstücke hatten mehrere
Liegenschaften. Kein Rollenende war unaufgelöst.

```sql
SELECT Grundstueck, Liegenschaft FROM GrundstueckLiegenschaft;
```

```sql
SELECT TID(g), TID(l) FROM Grundstueck g
EXPAND g->Liegenschaft AS l VIA GrundstueckLiegenschaft AS link;
```

Eine Gegenprobe mit zwei Review-Links desselben Besitzers, davon einem
unauflösbaren Ziel, ergibt zwei Assoziationsvorkommen und ein erreichbares
Ziel. Der Explorer wählt deshalb für `\Rolle` zuerst die Assoziationszeilen
über die Ausgangsrolle aus. Die ID der Assoziation bezeichnet das konkrete
Vorkommen. Die Zuordnung zum Träger und der ursprüngliche Wertpfad
bleiben im Cursor erhalten. Ein leerer Pfad bezeichnet eine selbständige
Assoziation. Einbettungen behalten den gelieferten Wert am Einbettungspfad.
Das Zählen der Links benötigt keinen Join auf die Zielobjekte. Der Join
auf `association_role` verwendet die Assoziations-ID, den effektiven
Rollenslot und die Objektposition des Besitzers. Nur identische Zuordnungen
dieser drei Werte werden zusammengefasst. Zwei Links zwischen denselben
Teilnehmern bleiben getrennt. Die Regeln für `EXPAND … VIA` bleiben erhalten.

Die Qualifikation `Rolle[Assoziation]` bindet die effektive Ausgangsrolle.
Bei einer mehrwertigen Beziehung bindet ein direkt folgendes anderes
Rollenende die Teilnehmernavigation desselben Assoziationswegs. Ein
Filter auf dem Link selbst erhält hingegen den Link als Element.
Ein einfacher boolescher Elementfilter behält Vorrang vor der gleichnamigen
Assoziation. Vollqualifizierte Namen bleiben eindeutig.

Die Reihenfolge eines Links stammt aus dem konkreten Gegenende.
Positionsauswahl, Filter, Aggregate und Expansion verwenden dieselbe
Vorkommensidentität. Ein mehrdeutiger Positionszugriff hat keine
Objektherkunft. Die Expansion erhält alle Vorkommen.

Die gemeinsame Kardinalitätsberechnung gehört zur internen Modelllogik.
Bei binären Beziehungen multipliziert sie die Kardinalität der Gegenrolle
mit der Anzahl zulässiger Links pro Paar. Ein einzelner Teilnehmer einer
n-ären Beziehung bestimmt keine eindeutige Kombination der übrigen Rollen.
Die IQL-Erweiterung benötigt weder eine Änderung der öffentlichen
Java-Signaturen noch der Compiler-Vertragsversion oder der
Speicherprojektionen (Version 4).

## Browserkatalog v1

Der Generator schreibt ein UTF-8-JSON-Dokument mit `formatVersion: 1`.
Das Feld `repositories` enthält die [Solothurner Mirrors](https://geo.so.ch/models/mirror/)
in der Reihenfolge interlis.ch, kgk, geoadmin, vsa und sia405. Pro Quelle
stehen `base`, `indexSha256` und `models` in der Reihenfolge des Indexes bereit.
Der Generator ersetzt die Ausgabedatei erst nach erfolgreicher Verarbeitung
aller fünf Indizes. Die Folge der Indexdigests kennzeichnet den Stand.

Ein Eintrag enthält `name`, `schema` (ili2_3 oder ili2_4), `version`, `url`,
`md5`, `browseOnly`, optional `precursorVersion` sowie zwei Entscheidungen
von `RepositoryIndex.select`. Bei fehlender Version gilt `selected`. Bei
exakter Version verhindert `ambiguous` die Wahl zwischen konkurrierenden
Kandidaten. Modellversionen bleiben unveränderte Zeichenketten.
Eine Anfrage verwendet den ersten passenden Index. Der Webhost übergibt
die Sprachversion ausdrücklich für die gesamte Sitzung. Gemischte
Sprachstände innerhalb einer Sitzung sind nicht Gegenstand dieses Prototyps.

`resolveModels` eröffnet eine neue Sitzung, lädt die Wurzeln und reicht
fehlende Imports anhand von `missingModels` revisionsgebunden nach.
Die Eingabe ist ein vertrauenswürdiger, während des Laufs unveränderter
Katalog. Nur die ausgewählten ILI-Dateien werden vom Mirror angefordert.
Anfragen enthalten keine XTF-Daten. Der Betreiber kann die Dateinamen sehen.
Die Grenze je Datei beträgt 16 MiB. Der MD5-Wert dient dem Abgleich mit
dem Index. Er belegt keine Authentizität. Redirects sind gesperrt.

Fehlende Modelle, Versionskonflikte, Mehrdeutigkeit, Abruffehler und
abweichende Inhalte bleiben unterscheidbar. Wenn der Host `refreshCatalog`
übergibt, startet die Auflösung bei abweichenden Bytes einmal mit neu
geladenem Katalog und neuer Sitzung. Bei Fehler oder Abbruch schliesst
der Resolver die Sitzung. Bei Erfolg übernimmt der Aufrufer die Sitzung
und führt `compile` aus. Erst dessen `outcome` entscheidet über die
angeforderte Closure. Der Katalog hat eine eigene Formatversion und ändert
weder die JVM-Projektion 4 noch das Bridge-Protokoll 3.1.

## Portable Projektion (AP4)

`guru.interlis.explorer.projection.Projection` verarbeitet einen frischen
FULL-Reader mit seinem eigenen Transferplan. Der Aufrufer besitzt den
Reader und die Transaktion. Ein Aufruf von `advance()` liest höchstens ein
Ereignis. Der synchrone Empfänger erhält die Zeilen in Spaltenreihenfolge
von `ProjectionSchema`. Die Projektion puffert keine Lieferung. Der
Speicherbedarf hängt auch von der Grösse des aktuellen Objekts ab.
Bei Abbruch oder Fehler verwirft der Host alle Zeilen der Sitzung.
Erst nach `false` darf er die Referenzen mit `RESOLVE_REFERENCES`
auflösen und die Transaktion abschliessen.

```java
var projection = new Projection(reader, cancellation, sink);
while (projection.advance()) {
    cancellation.throwIfCancellationRequested();
}
var catalog = ProjectionSchema.catalog(List.of("count", "sum"));
var suggestions = catalog.complete("SELECT * FROM sca", 17);
```

Basket- und Objektpositionen beginnen pro Transfer bei 1,
Referenzpositionen pro Objekt bei 1 und Listenindizes bei 0.
`target_position` bleibt bis zur eindeutigen Auflösung leer.
`number_text` und `number_plain` bleiben auch ausserhalb von BIGINT
und DECIMAL(38,18) exakt. Nicht darstellbare typisierte Werte sind null.
Die portable Ausgabe erhält fehlerhafte Werte im getaggten JSON.
Die strikte Prüfung und die zusätzlichen Tabellen für Zustände,
Listenelemente, Geometrien und Assoziationen bleiben beim JVM-Import.

Der Startkatalog enthält transfer, basket, object, scalar und reference.
Der Host kann ihn durch einen `SqlCatalog` aus den tatsächlich sichtbaren
Relationen und Funktionen ersetzen. Vorschläge ersetzen das halboffene
UTF-16-Intervall von `start` bis `end`. Die Desktop-API delegiert an
dieselbe Logik. Speicherprojektion 4 und Bridge 3.1 bleiben unverändert.

## Temporäre DuckDB-Wasm-Sitzung (AP5)

`importXtf(file, { client, catalog, signal, progress })` erwartet einen
CompilerClient und einen Browserkatalog v1. Signal und synchroner
Fortschrittscallback sind optional. Der Aufrufer besitzt den Client.
Der Import schliesst die für die Modellauflösung geöffnete Sitzung.
`progress` erhält die kumulierten Zeilenzahlen nach jedem geschriebenen Block.

Die Datenbank bleibt während des Imports privat. Erst nach vollständigem
EOF, Referenzauflösung und CHECKPOINT erhält der Aufrufer
`{ counts, query, close }`. Die Referenzauflösung verarbeitet pro Schritt
20 000 Quellpositionen gegen alle Ziele. Ein Fehler oder Abbruch verwirft
die gesamte private Datenbank. Laufende DuckDB-Schreiboperationen dürfen
vor dem Abbruch abschliessen. `query(sql)` materialisiert eine Arrow-Tabelle.
Der Host muss die Ergebnismenge begrenzen und `await close()` aufrufen.

`close()` ist idempotent und entfernt das eigene Verzeichnis einschliesslich
temporärer Dateien. Nach einem abrupten Tab-Ende bereinigt der nächste
Import verwaiste Verzeichnisse mit dem Präfix `interlis-explorer-v1-`
und UUID. Web Locks schützen aktive Sitzungen desselben Origins.
Die Integration benötigt einen sicheren Kontext, OPFS und Web Locks.

## SQL Shell (AP6, separater Regressionstest)

Die lokale Shell übernimmt pro Datei eine temporäre Sitzung. Eine neue
Dateiauswahl schliesst die alte Sitzung vor dem Import. Das mitgelieferte
Beispiel verwendet ein lokales Modell. Für eigene Dateien gilt die
Modellauflösung des Browserkatalogs. Der zweite Parameter von `progress`
enthält `bytesRead` und `total`. Der Lesefortschritt ist unabhängig vom
abschliessenden Referenzabgleich.

Der Editor führt eine einzelne Abfrage über die DuckDB-Tabellenfunktion
`query` aus. Nur die unveränderte Startabfrage läuft automatisch.
Die Anzeige umfasst maximal 1000 Zeilen in Seiten zu 50 Zeilen.
DuckDB konvertiert die Zellen vor dem Transport in Text. SQL-NULL
bleibt separat erkennbar. Die Zeilengrenze begrenzt weder die Arbeit
der Abfrage noch die Grösse einzelner Zellen.

Ctrl+Leertaste öffnet die Vorschläge, Ctrl+Enter führt die Abfrage aus
(auf macOS Cmd+Enter). Ein eigener Worker verwendet den portablen
SQL-Katalog mit den Funktionen der laufenden DuckDB-Instanz.

## Last und Abbruch (AP7)

Der Import meldet über den optionalen Callback `phase` die Zustände
`storage`, `writing`, `references` und `checkpoint`. Während eines
Schreibvorgangs können längere Pausen zwischen zwei Fortschrittsmeldungen
liegen. Nach zwei Sekunden zeigt die Shell die laufende Schreibphase an.
Ein Abbruch wartet auf die laufende DuckDB-Operation. Auch 100 Prozent
gelesene Bytes bedeuten noch keine freigegebene Sitzung.

Die Worker-Kompilation bindet alle Quellen aus der Katalogauflösung in
einem isolierten SDK-Workspace. Die lokale Beispielquelle durchläuft
dieselbe fachliche Kompilation. Die getrennten [Last- und Live-Tests](../../tools/opfs-probe/README.md#ap7-mit-live-modellen-und-grossen-dateien)
sind explizite Prüfungen ausserhalb des JVM-Builds.

## IQL Web Shell v1 (AP8–16)

Bei jedem Laden der Seite erscheint zuerst `4 8 15 16 23 42` in DotMatrix Mono.
Alle 300 ms kommt eine Zahl hinzu, danach folgt `ready` in der nächsten Zeile.
Beide Zeilen erscheinen in Grau. Nach weiteren 600 ms verschwinden sie
gemeinsam und der Starttext in OpenMono erscheint mit dem Eingabeprompt.
Eine Eingabe beendet das Intro sofort. «Neu», `.reset` und Importe zeigen
direkt den Starttext. Dasselbe gilt, wenn die Schrift nicht rechtzeitig lädt.

Die zweite Zeile des Starttexts zeigt die Explorer-Version
aus `gradle.properties`. Der Web-Build ergänzt bei verfügbarer Git-Revision
die ersten acht Hexzeichen in Klammern und bei lokalen Änderungen den Zusatz
`-dirty`. Auch neue, nicht ignorierte Dateien zählen als Änderungen.
Der Kurz-SHA öffnet den Commit auf GitHub in einem neuen Tab. Das Linkziel
verwendet den vollständigen SHA ohne den lokalen Zusatz.

Die Standardoberfläche spricht IQL. Die SQL-Oberfläche von AP6 ist ein
separater Regressionstest unter shell/ap7. Der interne Zugriff über
`query(sql)` bleibt für Speicherproben verfügbar.

- `execute(text)` akzeptiert einen IQL-Ausdruck. Eine Sitzung erlaubt eine
  laufende Abfrage. Das Ergebnis enthält `labels`, `count` und `rows`.
  Sichtbare Zeilen haben eine einsbasierte Nummer, eine optionale Herkunft
  und Zellen mit Wert, Zustand und optionaler Herkunft. Herkunft enthält die
  Objektposition als Dezimaltext und den unveränderten Projektionspfad.
- `complete(text, caret)` liefert Ersetzung, Beschreibung und zwei
  UTF-16-Offsets. Das Ende ist exklusiv. Die Shell blendet veraltete
  Antworten aus. Vorschläge erscheinen beim Tippen. Tab und Enter übernehmen
  den markierten Vorschlag, auch den automatisch markierten ersten Treffer.
  Die Übernahme führt keinen Befehl aus. Bei vollständigen Punktbefehlen
  und am abschliessenden Semikolon hat die Ausführung Vorrang. Für IQL
  prüft Enter den Abschluss mit dem gemeinsamen Scanner.
- Die angezeigte Anzahl gilt nach dem IQL-Limit. Bei mehr als 20 Zeilen
  bleiben 1 bis 10 und die letzten zehn einschliesslich ihrer Nummern.
  Es gibt keinen zweiten Abfragelauf. Das Zählen erfordert den ganzen Cursor.
- `.inspect Z`, `.inspect N:Z` und Klick verwenden dasselbe eindeutige
  Quellobjekt. Aggregatzeilen ohne Objekt und ausgeblendete Nummern sind
  gesperrt. `.clear` verwirft Ausgaben und Inspektionsverweise.
  `.reset` löscht zusätzlich Historie, Modelle und Datenbank. Import oder
  Beispielauswahl ersetzt die Sitzung. Abbrechen beendet die Sitzung.
- `.model` listet die geladenen Namen. `.model Name` gibt die zugehörige
  vollständige ILI-Datei aus, einschliesslich allfälliger weiterer Modelle.
  `.help`, `.history`, `.open` und `.datasets` laufen direkt mit Enter.
  Die Hilfe zeigt alle acht Shell-Befehle und eine modellunabhängige
  IQL-Kurzreferenz. Platzhalter wie `<Klasse>` sind samt Klammern zu ersetzen.
  Ein Semikolon kennzeichnet vollständige Abfragen. Die beiden Links am Ende
  der Hilfe öffnen die Praxisanleitung und die AsciiDoc-Quellen der
  IQL-Sprachreferenz auf GitHub jeweils in einem neuen Tab.

Der Browserhost kann `execute(text, bindings)` mit benannten Parametern
aufrufen. Namen haben keinen Doppelpunkt. Strings, Boolean, BigInt und
sichere Ganzzahlen sind direkt zulässig. Für genaue Dezimalzahlen,
Aufzählungen und Zeitwerte dient `{type, value}` mit den Typen
`decimal`, `enumeration`, `date`, `time`, `datetime` und einem
String als Wert. Die Typisierung erfolgt vor der IQL-Bindung.
[Prüfumfang und Lastlauf](../development/web-shell-iql.md).

Für den Differentialtest akzeptiert `execute(text, bindings, onRow)` einen
optionalen synchronen Beobachter. Er erhält jede dekodierte Zeile in
Cursorreihenfolge, auch ausgeblendete Zeilen. Der Beobachter darf die Daten
nicht ändern. Ohne Beobachter kann der Decoder ganze Bereiche überspringen.
Die Rückgabe bleibt auf die ersten und letzten zehn Zeilen begrenzt.

Bei IQL-Fehlern mit Korrekturvorschlägen enthält das Fehlerobjekt
`corrections` in der Reihenfolge des Binders. Jeder Eintrag hat einen
`title` und zusammengehörige `edits` mit `start`, `end` und `replacement`.
Die halboffenen UTF-16-Bereiche beziehen sich auf die ursprüngliche Eingabe.
