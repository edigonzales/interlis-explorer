# INTERLIS Object Explorer

Öffne lokale XTF-2.3- und XTF-2.4-FULL-Lieferungen in Swing oder DBeaver,
frage sie mit IQL ab und folge Referenzen und Rollen. Java-Anwendungen
können dafür dasselbe [Explorer-SDK](docs/usage/explorer-sdk.md) verwenden.

## Voraussetzungen und Installation

Für den Build genügt ein JDK 25 mit `JAVA_HOME`. Der Gradle-Wrapper bezieht
die Bibliotheken über Maven. Unter Windows verwende `gradlew.bat`.
Für DBeaver CE 26.2.4 gibt es eine [Installationsanleitung](docs/usage/dbeaver.md).

## Schnellstart

Starte Swing aus dem Checkout.

```sh
./gradlew :interlis-explorer-gui:run
```

Wähle **Open dataset…** und [relations-demo.xtf](testdata/reference/iox/ili24/relations-demo.xtf).
Die Anwendung findet [RelationsDemo.ili](testdata/reference/iox/ili24/RelationsDemo.ili) im selben Ordner.
Führe im IQL-Editor diese Abfrage aus.

```sql
SELECT i->title FROM RelationsDemo.Data.Item i ORDER BY i->title;
```

Die zwei Zeilen enthalten `Item with an unresolved reference` und
`Item with relationships`. Die fehlende Referenz ist beabsichtigt.

## Dokumentation

[Bedienung, IQL, SDK, Architektur und Entwicklung](docs/README.md)
