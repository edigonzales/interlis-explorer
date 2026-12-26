export const examples = [
  [
    'Quartier',
    'Quartier am Rainweg (IQL-Doku)',
    [
      ['Welche Gebäude stehen am Rainweg?', 'SELECT Name, Baujahr FROM Gebaeude ORDER BY Baujahr'],
      [
        'Wie viele Eingänge hat jedes Gebäude?',
        'SELECT Name, ELEMENT_COUNT(Eingaenge) AS Anzahl FROM Gebaeude ORDER BY Baujahr',
      ],
    ],
  ],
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
    'Wetterstation',
    'Wetterstation',
    [
      [
        'Wann wurde welche Temperatur in °C gemessen?',
        'SELECT Uhrzeit, Temperatur FROM Messung ORDER BY Uhrzeit',
      ],
      [
        'Für wie viele Messzeitpunkte liegt eine Temperatur vor?',
        'SELECT COUNT(*) AS Messzeitpunkte, COUNT(Temperatur) AS Messwerte FROM Messung',
      ],
    ],
  ],
];
