export const shellCommands = [
  ['.open', 'XTF-Datei auswählen'],
  ['.datasets', 'Beispiele öffnen'],
  ['.model [Name]', 'Modelle auflisten oder Quelltext anzeigen'],
  ['.inspect [N:]Z', 'Zeile Z aus Ergebnis N oder dem letzten Ergebnis öffnen'],
  ['.history', 'Eingaben anzeigen'],
  ['.clear', 'Ausgabe leeren'],
  ['.reset', 'Sitzung beenden'],
  ['.help', 'Diese Hilfe anzeigen'],
];

const sections = [
  ['Modell erkunden', [
    ['SHOW MODELS;', 'Geladene Modelle auflisten'],
    ['SHOW TOPICS;', 'Themen der Modelle anzeigen'],
    ['SHOW CLASSES WITH COUNTS;', 'Klassen mit Objektanzahl auflisten'],
    ['SHOW STRUCTURES;', 'Strukturen anzeigen'],
    ['SHOW ASSOCIATIONS;', 'Assoziationen anzeigen'],
    ['SHOW VIEWS;', 'Sichten anzeigen'],
    ['SHOW DOMAINS;', 'Wertebereiche anzeigen'],
    ['DESCRIBE <Klasse>;', 'Attribute und Rollen anzeigen'],
    ['SHOW RELATIONSHIPS <Klasse>;', 'Beziehungen der Klasse anzeigen'],
    ['SHOW ENUM <Klasse>-><Attribut>;', 'Aufzählungswerte anzeigen'],
    ['PROFILE <Klasse>;', 'Daten der Klasse zusammenfassen'],
  ]],
  ['Objekte abfragen', [
    ['SELECT * FROM <Klasse>;', 'Alle Spalten abfragen'],
    ['SELECT <Attribut> FROM <Klasse>;', 'Eine Spalte auswählen'],
    ['SELECT DISTINCT <Attribut> FROM <Klasse>;', 'Jeden Wert nur einmal ausgeben'],
    ['SELECT * FROM ONLY <Klasse>;', 'Unterklassen ausschliessen'],
    ['SELECT * FROM <Klasse> WHERE <Bedingung>;', 'Objekte filtern'],
    ['SELECT * FROM <Klasse> ORDER BY <Attribut> DESC;', 'Absteigend sortieren'],
    ['SELECT * FROM <Klasse> LIMIT 10;', 'Höchstens zehn Zeilen ausgeben'],
  ]],
  ['Objektpfade und Beziehungen', [
    ['<Rolle>-><Attribut>', 'Attribut des Zielobjekts lesen'],
    ['<Struktur>-><Attribut>', 'Verschachteltes Attribut lesen'],
    ['TID(THIS)', 'Transferkennung des Objekts'],
    ['BID(THIS)', 'Kennung des Baskets'],
    ['CLASSNAME(THIS)', 'Konkrete Klasse des Objekts'],
  ]],
  ['Listen und Mehrfachrollen', [
    ['<Liste>[FIRST]-><Attribut>', 'Attribut des ersten Elements lesen'],
    ['ELEMENT_COUNT(<Pfad>)', 'Elemente pro Objekt zählen'],
    ['ELEMENT_SUM(<Liste>-><Zahl>)', 'Werte der Elemente pro Objekt summieren'],
    ['EXISTS(<Pfad> AS e WHERE <Bedingung>)', 'Mindestens ein Element erfüllt die Bedingung'],
    ['EXPAND <Pfad> AS e', 'Nach FROM eine Zeile je Element erzeugen'],
    ['LEFT EXPAND <Pfad> AS e AT pos', 'Auch leere Sammlungen behalten und Position ausgeben'],
  ]],
  ['Wertzustände und Prüfungen', [
    ['STATE(<Pfad>)', 'Wertzustand anzeigen'],
    ['DEFINED(<Wert>)', 'Prüfen, ob ein Wert definiert ist'],
    ['<Pfad> IS MISSING', 'Fehlende Werte finden'],
    ['<Pfad> IS INVALID', 'Ungültige Werte finden'],
    ['<Rolle> IS UNRESOLVED', 'Nicht aufgelöste Verweise finden'],
    ['IS_DUPLICATE(<Pfad>)', 'Doppelte Schlüssel finden'],
    ['COALESCE(<Wert>, <Ersatz>)', 'Bei NULL einen Ersatzwert verwenden'],
  ]],
  ['Text, Zahlen, Datum und Einheiten', [
    ['<Attribut> == "<Text>"', 'Auf exakte Übereinstimmung prüfen'],
    ['CONTAINS(<Attribut>, "<Text>")', 'Teiltext suchen'],
    ['STARTS_WITH(<Attribut>, "<Text>")', 'Textanfang prüfen'],
    ['<Attribut> == #<Eintrag>', 'Aufzählungswert vergleichen'],
    ['ROUND(<Zahl>, 2)', 'Auf zwei Nachkommastellen runden'],
    ['YEAR(<Datum>)', 'Jahr auslesen, analog MONTH und DAY'],
    ['CONVERT_UNIT(<Wert>, <Modell>.<Einheit>)', 'In die Zieleinheit umrechnen'],
  ]],
  ['Gruppierung und Aggregate', [
    ['SELECT <Attribut>, COUNT(*) FROM <Klasse> GROUP BY ALL;', 'Zeilen je Attributwert zählen'],
    ['GROUP BY <Attribut>', 'Zeilen nach gleichen Werten gruppieren'],
    ['HAVING COUNT(*) > 1', 'Gruppen mit mehreren Zeilen auswählen'],
    ['COUNT_IF(<Bedingung>)', 'Passende Zeilen zählen'],
    ['SUM(<Zahl>), AVG(<Zahl>)', 'Summe und Mittelwert berechnen'],
    ['MIN(<Wert>), MAX(<Wert>)', 'Kleinsten und grössten Wert ermitteln'],
  ]],
  ['Räumliche Abfragen', [
    ['GEOMETRY(<Pfad>)', 'Geometrie in SELECT ausgeben'],
    ['AREA(<Fläche>)', 'Fläche in m² berechnen (LV95)'],
    ['LENGTH(<Linie>)', 'Länge in m berechnen (LV95)'],
    ['DISTANCE(<Pfad>, POINT(<X>, <Y>))', 'Abstand zum Punkt in m berechnen (LV95)'],
    ['INTERSECTS(<Pfad>, BOX(<X1>, <Y1>, <X2>, <Y2>))', 'Geometrien im Ausschnitt oder an dessen Rand finden'],
    ['WITHIN_DISTANCE(<Pfad>, POINT(<X>, <Y>), <Radius>)', 'Im angegebenen Radius suchen'],
  ]],
];

function rows(entries) {
  const list = document.createElement('dl');
  for (const [syntax, description] of entries) {
    const term = document.createElement('dt');
    const meaning = document.createElement('dd');
    let offset = 0;
    for (const match of syntax.matchAll(/(<[^>]+>|\[[^\]]+\])|\.[a-z]+|[A-Z_]+/g)) {
      const token = document.createElement('span');
      token.className = match[1] ? 'argument' : 'keyword';
      token.textContent = match[0];
      term.append(syntax.slice(offset, match.index), token);
      offset = match.index + match[0].length;
    }
    term.append(syntax.slice(offset));
    meaning.textContent = description;
    list.append(term, meaning);
  }
  return list;
}

export function renderHelp() {
  const block = document.createElement('section');
  block.className = 'help';
  function heading(tag, text) {
    const el = document.createElement(tag);
    el.textContent = text;
    block.append(el);
  }
  heading('h2', 'Shell-Befehle');
  block.append(rows(shellCommands));
  heading('h2', 'IQL-Kurzreferenz');
  heading('p', 'Nach dem Import Platzhalter wie <Klasse> samt spitzen Klammern ersetzen.');
  heading('p', 'Ein Semikolon markiert eine vollständige Abfrage.');
  for (const [title, entries] of sections) {
    heading('h3', title);
    block.append(rows(entries));
  }
  for (const [path, label] of [
    ['blob/main/docs/usage/iql.md', 'IQL in der Praxis'],
    ['tree/main/docs/iql', 'IQL-Sprachreferenz (AsciiDoc-Quellen)'],
  ]) {
    const link = document.createElement('a');
    link.href = 'https://github.com/edigonzales/interlis-explorer/' + path;
    link.target = '_blank';
    link.rel = 'noopener noreferrer';
    link.textContent = label + ' auf GitHub ↗';
    block.append(link);
  }
  return block;
}
