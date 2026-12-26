export const examples = [
  [
    'Baumkataster',
    'Baumkataster',
    [
      [
        'Welche Bäume wurden wann gepflanzt?',
        'SELECT Standort, Baumart, Pflanzjahr FROM Baum ORDER BY Pflanzjahr',
      ],
      [
        'Wo stehen Linden?',
        'SELECT Standort, Pflanzjahr FROM Baum WHERE Baumart == "Linde" ORDER BY Standort',
      ],
    ],
  ],
  [
    'Schulen',
    'Schulen und Gemeinden',
    [
      ['Welche Schulen sind am grössten?', 'SELECT Schulname, Kinder FROM Schule ORDER BY Kinder DESC'],
      [
        'In welcher Gemeinde liegt die Schule?',
        'SELECT s->Schulname, s->gemeindeRef->Ortsname FROM Schule s',
      ],
    ],
  ],
  [
    'Bibliothek',
    'Bibliothek',
    [
      ['Wer hat welches Buch ausgeliehen?', 'SELECT b->Titel, b->ausgeliehenAn->Vorname FROM Buch b'],
      [
        'Wie viele Bücher hat jede Person?',
        'SELECT l->Vorname, ELEMENT_COUNT(l->buecher) AS Anzahl FROM Leser l',
      ],
    ],
  ],
  [
    'Wohnen',
    'Gebäude und Wohnungen',
    [
      [
        'Wie viele Wohnungen hat jedes Haus?',
        'SELECT h->Adresse, ELEMENT_COUNT(h->Wohnungen) AS Anzahl FROM Haus h',
      ],
      [
        'Wie viele Zimmer haben die einzelnen Wohnungen?',
        'SELECT h->Adresse, w->Zimmer FROM Haus h EXPAND h->Wohnungen AS w',
      ],
    ],
  ],
  [
    'Veloverleih',
    'Veloverleih',
    [
      [
        'Wo starten die meisten Fahrten?',
        'SELECT Station, COUNT(*) AS Anzahl FROM Fahrt GROUP BY ALL ORDER BY Anzahl DESC',
      ],
      [
        'Wie lange dauern die Fahrten im Mittel?',
        'SELECT Station, AVG(Minuten) AS Mittelwert FROM Fahrt GROUP BY ALL ORDER BY Station',
      ],
      [
        'Wie weit fuhren die Elektrovelos?',
        'SELECT Fahrtag, Station, CONVERT_UNIT(Strecke, Veloverleih.km) AS Kilometer FROM Fahrt WHERE Veloart == #Elektrovelo ORDER BY Fahrtag',
      ],
    ],
  ],
  [
    'Grundstuecke',
    'Grundstücke',
    [
      ['Welche Parzellen haben einen Mittelpunkt?', 'SELECT Nummer, Mittelpunkt FROM Parzelle'],
      [
        'Welche Mittelpunkte liegen im Kartenausschnitt?',
        'SELECT Nummer FROM Parzelle WHERE INTERSECTS(Mittelpunkt, BOX(2605900,1227400,2606200,1227600))',
      ],
    ],
  ],
];
