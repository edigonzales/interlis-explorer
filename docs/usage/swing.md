# Swing-Anwendung

Entpacke das Swing-ZIP. Starte unter Linux oder macOS
`bin/interlis-explorer-gui`, unter Windows `bin\interlis-explorer-gui.bat`.
Du benötigst Java 25. Aus dem Checkout startet
`./gradlew :interlis-explorer-gui:run` die Anwendung.

| Aufruf | Wirkung |
|---|---|
| `interlis-explorer-gui` | Öffnet das Fenster. Wähle die Dateien im Dialog. |
| `interlis-explorer-gui --version` | Schreibt Produktversion und Git-Commit des Pakets auf stdout und beendet sich mit Code 0. |

Weitere Kommandozeilenparameter sind nicht vorgesehen. Fehler beim Start
der JVM erscheinen im Terminal und führen zu einem von null verschiedenen
Exitcode. Fehler beim Öffnen eines Datensatzes erscheinen im Fenster.

## Lieferung untersuchen

1. Wähle **Open dataset…**, dann die XTF-FULL-Datei. Die Anwendung sucht die im Header genannten Modelle zuerst im XTF-Ordner. Mit **Choose specific ILI files** wählst du zusätzlich explizite Modelldateien. Deren Ordner werden vor den öffentlichen Modellrepositories durchsucht.
2. Öffne im Baum eine Klasse oder Assoziation. **Show all models** erweitert die Auswahl.
3. Wähle ein Objekt. Die Inspektion zeigt die Attribute in Modellreihenfolge. Folge einer Rolle und verwende **Back** für den Rückweg.
4. **Validate object** prüft das ausgewählte Objekt mit dem ursprünglichen Basket. Eine lokale Prüfung kann datensatzweite Regeln offenlassen.
5. Für eine tabellarische Auswertung verwende das [IQL-Beispiel](../../README.md#schnellstart). Die Ergebnisvorschau hat Zeilen- und Zeitgrenzen.

Beim Öffnen können fehlende Modelle aus Modellrepositories und die
DuckDB-Spatial-Erweiterung aus dem Netz bezogen werden. Für rein lokale
Anwendungen zeigt das [SDK-Beispiel](explorer-sdk.md#lokale-lieferung-öffnen)
die explizite Angabe der Modelle ohne Spatial-Installation.
