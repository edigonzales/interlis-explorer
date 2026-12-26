---
name: explorer-iql
description: Ändert und prüft IQL, Autovervollständigung, XTF-Import und Objektherkunft im INTERLIS Object Explorer.
---

Lies [Sprachreferenz](../../../docs/iql/index.adoc), [EBNF](../../../docs/iql/iql.ebnf)
und den [Vertrag](../../../docs/contracts/explorer.md)
zum betroffenen Ausdruck. Verwende dieselbe Modellauflösung für Bindung,
Vorschläge und Ausführung. Verfolge einen konkreten Wert vom `TransferPlan`
über den Store bis zum Cursor. Prüfe Typ, Wertzustand und Herkunft unabhängig
voneinander. Ein mehrfach erreichbares Ziel kann verschiedene Vorkommen haben.

Nutze `testdata/reference/iox/ili24/relations-demo.xtf` für aufgelöste und
fehlende Referenzen und `ili23/identity.xtf` für ältere Identitäten. Wähle
passende Methoden oder Klassen, beispielsweise:

```sh
./gradlew :interlis-explorer:test --tests '*ExplorerSessionTest' --tests '*IqlSyntaxCompletionTest'
```

Teste bei geänderten Ressourcenpfaden auch Abbruch und eine zweite Sitzung.
Prüfe bei geänderten Ergebnisspalten das Swing-Raster und den DBeaver-Adapter.
Ergänze für eine neue Sprachform die Sprachreferenz mit einem [geprüften Quartierbeispiel](../../../docs/development/iql.md).
