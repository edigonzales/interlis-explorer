import { examples } from './datasets.js';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import assert from 'node:assert/strict';
import { build, context } from 'esbuild';
import { launchBrowser } from './test-browser.js';

test('TeaVM IQL cursor and model completion after EOF', async (t) => {
  await build({
    entryPoints: ['session.js'],
    bundle: true,
    format: 'esm',
    outfile: 'build/shell/test-session.js',
  });
  const server = await context({ write: false });
  const { port } = await server.serve({ servedir: 'build/shell', host: '127.0.0.1', port: 0 });
  t.after(() => server.dispose());
  const browser = await launchBrowser();
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.on('console', (m) => console.log(m.text().slice(0, 350)));
  await page.goto('http://127.0.0.1:' + port + '/RelationsDemo.ili');
  const result = await page.evaluate(async () => {
    const { importXtf } = await import('/test-session.js');
    const localSources = new Map([
      ['memory:/RelationsDemo.ili', await (await fetch('/RelationsDemo.ili')).text()],
    ]);
    const db = await importXtf(await (await fetch('/relations-demo.xtf')).blob(), { localSources });
    try {
      const suggestions = await db.complete('SELECT title FROM Pa', 20);
      const rows = await db.execute('SELECT title FROM Parent;');
      const invalid = await db.execute('SELECT xyz FROM Parent').then(
        () => false,
        (e) => e.message,
      );
      const catalog = [];
      for (const text of [
        'SHOW MODELS',
        'SHOW CLASSES WITH COUNTS',
        'DESCRIBE Parent',
        'PROFILE Item',
        'SELECT title FROM Item LIMIT 1',
        'SELECT title FROM Item WHERE title == "absent"',
      ]) {
        catalog.push((await db.execute(text)).count);
      }
      const refs = await db.execute('SELECT i->details->owner->title, STATE(i->details->owner) FROM Item i');
      const parameterized = await db.execute('SELECT title FROM Parent WHERE title == :name', {
        name: 'Parent',
      });
      const literal = await db.execute('SELECT title FROM Parent WHERE title == :name', {
        name: 'Parent" OR TRUE !!',
      });
      return { suggestions, rows, invalid, catalog, refs, bound: [parameterized.count, literal.count] };
    } finally {
      await db.close();
    }
  });
  assert.deepEqual(result.bound, [1, 0]);
  assert.deepEqual(result.rows.labels, [{ name: 'title', type: 'TEXT' }]);
  assert.deepEqual(result.rows.rows[0].values[0], {
    value: 'Parent',
    state: 'VALUE',
    source: { id: '1', path: '/RelationsDemo.Data.Parent.title' },
  });
  assert.deepEqual(result.rows.rows[0].source, { id: '1', path: '' });
  assert.ok(result.catalog.slice(0, 4).every((n) => n > 0));
  assert.deepEqual(result.catalog.slice(-2), [1, 0]);
  assert.equal(result.refs.rows[0].values[0].value, 'Parent');
  assert.equal(result.refs.rows[1].values[0].state, 'UNKNOWN');
  assert.equal(result.refs.rows[1].values[1].value, 'UNRESOLVED');
  assert.ok(result.suggestions.some(([name]) => name.includes('Parent')));
  assert.ok(result.rows.rows[0].source);
  assert.match(result.invalid, /\[7, 10\).*xyz/);

  async function fixture(version, file, queries) {
    const dir = '../../testdata/reference/iox/ili' + version + '/';
    const name = 'Reference' + version;
    const source = await readFile(dir + name + '.ili', 'utf8');
    const xml = await readFile(dir + file + '.xtf', 'utf8');
    return page.evaluate(
      async ({ name, source, xml, queries }) => {
        const { importXtf } = await import('/test-session.js');
        const localSources = new Map([['memory:/' + name + '.ili', source]]);
        const db = await importXtf(new Blob([xml]), { localSources });
        try {
          const output = [];
          for (const text of queries) {
            const result = await db.execute(text);
            const first = result.rows[0];
            output.push({
              values: result.rows.map((row) => row.values.map((cell) => String(cell.value))),
              tree: first?.source ? await db.inspect(first.source) : null,
            });
          }
          return output;
        } finally {
          await db.close();
        }
      },
      { name, source, xml, queries },
    );
  }
  await t.test('2.3 identifiers and original basket', async () => {
    const [r] = await fixture(23, 'identity', ['SELECT TID(i), i->code FROM Item i ORDER BY i->code']);
    assert.deepEqual(r.values, [
      ['item-2', 'other'],
      ['item-1', 'same'],
    ]);
    assert.match(r.tree, /records-2/);
  });
  await t.test('2.4 collection order and link attribute', async () => {
    const [r, link] = await fixture(24, 'structures-and-link', [
      'SELECT d->label FROM Item i EXPAND i->details AS d',
      'SELECT note FROM Link',
    ]);
    assert.deepEqual(r.values, [['second'], ['first']]);
    assert.deepEqual(link.values, [['linked']]);
  });
  await t.test('WKB and original geometry', async () => {
    const [r] = await fixture(24, 'geometry', ['SELECT points, trace, traces, shape, shapes FROM Item']);
    assert.equal(r.values[0].length, 5);
    assert.match(r.values[0][0], /^1,4,0,0,0,/);
    assert.match(r.tree, /MULTIPOINT[\s\S]*1\.00, 2\.00/);
  });

  await t.test('close during execution and isolate replacement session', async () => {
    const status = await page.evaluate(async () => {
      const { importXtf } = await import('/test-session.js');
      const base = '/examples/Baumkataster';
      const localSources = new Map([['memory:/Baumkataster.ili', await (await fetch(base + '.ili')).text()]]);
      const file = await (await fetch(base + '.xtf')).blob();
      const db = await importXtf(file, { localSources });
      const result = db.execute('SELECT * FROM Baum').then(
        () => false,
        (e) => e.name,
      );
      await Promise.all([db.close(), db.close()]);
      const next = await importXtf(file, { localSources });
      try {
        const trees = await next.execute('SELECT Baumart FROM Baum WHERE Pflanzjahr >= :year', {
          year: { type: 'decimal', value: '1954' },
        });
        return [await result, trees.count];
      } finally {
        await next.close();
      }
    });
    assert.deepEqual(status, ['AbortError', 25]);
  });
  await t.test('failed OPFS allocation leaves no session directory', async () => {
    const result = await page.evaluate(async () => {
      const { importXtf } = await import('/test-session.js');
      const file = await (await fetch('/relations-demo.xtf')).blob();
      const localSources = new Map([
        ['memory:/RelationsDemo.ili', await (await fetch('/RelationsDemo.ili')).text()],
      ]);
      const proto = FileSystemDirectoryHandle.prototype;
      const original = proto.getDirectoryHandle;
      let reason;
      try {
        proto.getDirectoryHandle = function (key, opts) {
          if (key === 'tmp' && this.name.startsWith('interlis-explorer-v1-'))
            return Promise.reject(new DOMException('Quota exceeded', 'QuotaExceededError'));
          return original.call(this, key, opts);
        };
        await importXtf(file, { localSources });
      } catch (e) {
        reason = e.name;
      } finally {
        proto.getDirectoryHandle = original;
      }
      const root = await navigator.storage.getDirectory();
      const fs = await (await root.getDirectoryHandle('duckdb')).getDirectoryHandle('fs');
      const leftovers = [];
      for await (const key of fs.keys()) if (key.startsWith('interlis-explorer-v1-')) leftovers.push(key);
      return [reason, leftovers];
    });
    assert.deepEqual(result, ['QuotaExceededError', []]);
  });
  const additionalFixtures = [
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
  for (const [name, , queries] of [...examples, ...additionalFixtures])
    await t.test(name, async () => {
      const output = await page.evaluate(
        async ([name, queries]) => {
          const { importXtf } = await import('/test-session.js');
          const source = '/examples/' + name;
          const localSources = new Map([
            ['memory:/' + name + '.ili', await (await fetch(source + '.ili')).text()],
          ]);
          const db = await importXtf(await (await fetch(source + '.xtf')).blob(), { localSources });
          try {
            const output = [];
            for (const [, query] of queries) {
              const result = await db.execute(query);
              output.push([result.count, result.rows[0]?.values.map((c) => String(c.value))]);
            }
            return output;
          } finally {
            await db.close();
          }
        },
        [name, queries],
      );
      switch (name) {
        case 'Quartier':
          assert.deepEqual(output, [[3, ['Scheune', '1910']], [3, ['Scheune', '0']]]);
          break;
        case 'Wetterstation':
          assert.deepEqual(output, [[3, ['08:00', '12']], [1, ['3', '2']]]);
          break;
        case 'Baumkataster':
          assert.deepEqual(
            output.map((r) => r[0]),
            [25, 10],
          );
          break;
        case 'Schulen':
          assert.deepEqual(output[1], [3, ['Sonnenrain', 'Solothurn']]);
          break;
        case 'Bibliothek':
          assert.deepEqual(output[1], [3, ['Anna', '2']]);
          break;
        case 'Wohnen':
          assert.deepEqual(output[1], [5, ['Dorfstrasse 8', '2']]);
          break;
        case 'Veloverleih':
          assert.deepEqual(output, [
            [3, ['Bahnhof', '3']],
            [3, ['Altstadt', '14']],
            [3, ['2026-06-02', 'Altstadt', '2.5']],
          ]);
          break;
        case 'Grundstuecke':
          assert.deepEqual(output[1], [2, ['P-21']]);
          break;
        default:
          assert.fail(name);
      }
    });
});
