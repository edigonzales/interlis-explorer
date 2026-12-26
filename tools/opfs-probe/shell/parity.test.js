import assert from 'node:assert/strict';
import test from 'node:test';
import { readFile, readdir, writeFile } from 'node:fs/promises';
import { build, context } from 'esbuild';
import { launchBrowser, channel } from './test-browser.js';

const root = '../../interlis-explorer/build/iql-parity/';
function differences(expected, actual, path = '') {
  if (expected === actual) return [];
  if (
    !actual ||
    !expected ||
    typeof actual !== 'object' ||
    typeof expected !== 'object' ||
    Array.isArray(actual) !== Array.isArray(expected)
  )
    return [{ path, expected, actual }];
  return [...new Set([...Object.keys(expected), ...Object.keys(actual)])].flatMap((key) =>
    differences(expected[key], actual[key], path + '.' + key),
  );
}

test('JVM ↔ Wasm IQL in ' + channel, { timeout: 300000 }, async (t) => {
  const files = (await readdir(root)).filter((f) => f.endsWith('.json')).sort();
  assert.ok(files.length >= 16, 'Run the JVM parity task first');
  const fixtures = await Promise.all(
    files.map(async (file) => ({
      file,
      data: JSON.parse(await readFile(root + file, 'utf8')),
    })),
  );
  await build({
    entryPoints: ['session.js'],
    bundle: true,
    format: 'esm',
    outfile: 'build/shell/parity-' + channel + '.js',
  });
  const server = await context({ write: false });
  const { port } = await server.serve({ servedir: 'build/shell', host: '127.0.0.1', port: 0 });
  t.after(() => server.dispose());
  const browser = await launchBrowser();
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.goto('http://127.0.0.1:' + port + '/RelationsDemo.ili');
  const failures = [];
  let queries = 0,
    errors = 0,
    completions = 0,
    lexical = 0,
    rows = 0,
    cells = 0;
  for (const {
    file,
    data: { cases, ...inputs },
  } of fixtures) {
    const payload = await page.evaluate(
      async ({ ili, xtf, model, requests, engine }) => {
        const { importXtf } = await import('/parity-' + engine + '.js');
        const localSources = new Map([['memory:/' + model + '.ili', ili]]);
        const session = await importXtf(new Blob([xtf]), { localSources });
        try {
          const output = [];
          for (const { text, caret, bindings } of requests) {
            try {
              if (caret != null) output.push({ items: await session.complete(text, caret) });
              else {
                const rows = [];
                const result = await session.execute(text, bindings, (row) => rows.push(row));
                const visible = result.count > 20 ? await session.execute(text, bindings) : result;
                for (const row of new Set([...rows, ...visible.rows]))
                  for (const cell of row.values) {
                    const value = cell.value;
                    if (value instanceof Uint8Array)
                      cell.value = Array.from(value, (b) => b.toString(16).padStart(2, '0')).join('');
                    else if (value != null) cell.value = String(value);
                  }
                output.push({ result: { ...result, rows }, visible });
              }
            } catch (e) {
              output.push({ error: e.message, corrections: e.corrections ?? [] });
            }
          }
          return JSON.stringify(output);
        } finally {
          await session.close();
        }
      },
      {
        ...inputs,
        engine: channel,
        requests: cases.map(({ text, caret, bindings }) => ({ text, caret, bindings })),
      },
    );
    const actual = JSON.parse(payload);
    assert.equal(actual.length, cases.length);
    cases.forEach(({ text, caret, bindings, ...expected }, i) => {
      if (expected.result) {
        queries++;
        const data = expected.result.rows;
        rows += data.length;
        cells += data.length * expected.result.labels.length;
        expected.visible = {
          ...expected.result,
          rows: data.filter(({ number }) => number <= 10 || number > data.length - 10),
        };
      } else if (expected.error) errors++;
      else if (caret === -2) lexical++;
      else completions++;
      const diff = differences(expected, actual[i]);
      if (diff.length) failures.push({ file, text, caret, diff });
    });
  }
  const summary = {
    channel,
    files: files.length,
    queries,
    errors,
    completions,
    lexical,
    rows,
    cells,
    failed: failures.length,
  };
  console.log(summary);
  await writeFile('build/parity-' + channel + '.json', JSON.stringify({ summary, failures }, null, 2));
  assert.equal(failures.length, 0, JSON.stringify(failures.slice(0, 2)).slice(0, 1300));
});
