import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { build } from 'esbuild';
import { chromium, firefox, webkit } from 'playwright';

const browser = process.env.BROWSER || 'chromium';
test('XTF to Arrow to temporary OPFS database in ' + browser, { timeout: 120000 }, async (t) => {
  const engine = { chromium, firefox, webkit, chrome: chromium, msedge: chromium }[browser];
  const instance = await engine.launchPersistentContext('', {
    executablePath: process.env.EXECUTABLE,
    channel: ['chrome', 'msedge'].includes(browser) ? browser : undefined,
  });
  t.after(() => instance.close());
  const page = await instance.newPage();
  page.on('console', (m) => console.log(m.text().slice(0, 500)));
  page.on('pageerror', console.error);
  const dist = 'node_modules/@duckdb/duckdb-wasm/dist/';
  const web = '../../../interlis-web/interlis-wasm-teavm/build/';
  const assets = new Map([
    ['/', '<!doctype html>'],
    ['/duckdb-worker.js', await readFile(dist + 'duckdb-browser-base.worker.js')],
    ['/duckdb.wasm', await readFile(dist + 'duckdb-base.wasm')],
    ['/xtf.wasm', await readFile(web + 'xtf/xtf.wasm')],
    ['/runtime.js', await readFile(web + 'generated/teavm/wasm-gc/interlis-compiler.wasm-runtime.js')],
  ]);
  for (const name of ['session.js', 'import-worker.js']) {
    const result = await build({ entryPoints: [name], bundle: true, format: 'esm', write: false });
    assets.set('/' + name, result.outputFiles[0].text);
  }
  await page.route('http://localhost/**', async (route) => {
    const path = new URL(route.request().url()).pathname;
    const contentType = path === '/' ? 'text/html' : path.endsWith('.wasm') ? 'application/wasm' : 'text/javascript';
    const body = assets.get(path);
    if (body) return route.fulfill({ body, contentType });
    if (!/^\/[\w.-]+\.(js|wasm|json)$/.test(path)) return route.abort();
    return route.fulfill({ path: web + 'web' + path, contentType });
  });
  await page.goto('http://localhost/');
  const base = 'https://geo.so.ch/models/mirror/test/';
  const models = [];
  for (const v of [23, 24]) {
    const name = 'Reference' + v;
    const text = await readFile('../../testdata/reference/iox/ili' + v + '/' + name + '.ili', 'utf8');
    const url = base + name + '.ili';
    models.push({ name, url, schema: 'ili2_' + v % 10, version: v === 23 ? '2026-11-06' : '2026-11-11', selected: true,
      md5: createHash('md5').update(text).digest('hex') });
    await page.route(url, (route) => route.fulfill({ body: text, headers: { 'Access-Control-Allow-Origin': '*' } }));
  }
  // Only Labels appears in the XTF header. The imported domain must be
  // bound by the worker-local SDK workspace after catalog resolution.
  for (const name of ['Labels', 'LabelTypes']) {
    const text = await readFile('shell/fixtures/' + name + '.ili', 'utf8');
    const url = base + name + '.ili';
    models.push({ name, url, schema: 'ili2_3', version: '1', selected: true,
      md5: createHash('md5').update(text).digest('hex') });
    await page.route(url, route => route.fulfill({ body: text, headers: { 'Access-Control-Allow-Origin': '*' } }));
  }
  const labels = await readFile('shell/fixtures/labels.xtf', 'utf8');
  const catalog = { formatVersion: 1, repositories: [{ base, models }] };
  const xml = await readFile('../../testdata/reference/iox/ili24/structures-and-link.xtf', 'utf8');
  const identity = await readFile('../../testdata/reference/iox/ili23/identity.xtf', 'utf8');
  const result = await page.evaluate(async ({ xml, identity, labels, catalog }) => {
    const { CompilerClient } = await import('/compiler-client.js');
    const { importXtf } = await import('/session.js');
    const client = new CompilerClient();
    const load = (data, extra) => importXtf(new File([data], 'local.xtf'), { client, catalog, ...extra });
    try {
      const large = xml.replace(/<Parent .*<\/Parent>/, Array.from({ length: 5000 }, (_, i) =>
        '<Parent i:tid="p' + i + '"><title>row' + i + '</title></Parent>').join(''));
      const entries = async () => {
        const root = await navigator.storage.getDirectory();
        const mount = await root.getDirectoryHandle('duckdb');
        const fs = await mount.getDirectoryHandle('fs');
        const names = [];
        for await (const key of fs.keys()) if (key.startsWith('interlis-explorer-v1-')) names.push(key);
        return names;
      };
      const origin = await navigator.storage.getDirectory();
      const mount = await origin.getDirectoryHandle('duckdb', { create: true });
      const fs = await mount.getDirectoryHandle('fs', { create: true });
      await fs.getDirectoryHandle('interlis-explorer-v1-' + crypto.randomUUID(), { create: true });
      const value = '99999999999999999999.999999999999999999';
      const batches = [];
      const a = await load(large.replace('>5<', '>' + value + '<'), {
        progress: counts => batches.push(counts.object),
      });
      let result;
      try {
        const b = await load(identity);
        try {
          const row = (await a.query(`SELECT s.decimal_value::VARCHAR AS exact, t.tid, b.bid
            FROM scalar s JOIN reference r USING (source_position)
            JOIN object t ON r.target_position=t.position JOIN basket b ON t.basket_position=b.position
            WHERE s.number_text IS NOT NULL`)).get(0);
          const target = (await b.query('SELECT target_position FROM reference')).get(0);
          const stored = (await a.query(`SELECT fields::VARCHAR AS fields FROM object WHERE tid='p4999'`)).get(0);
          if (!stored.fields.includes('row4999') || batches.length < 3) throw new Error('Missing batch');
          if ((await entries()).length !== 2) throw new Error('Expected independent directories');
          result = { counts: a.counts, exact: row.exact, tid: row.tid, bid: row.bid, target: Number(target.target_position) };
        } finally { await b.close(); }
      } finally { await a.close(); }
      await a.close();
      if ((await entries()).length) throw new Error('Leaked successful import');
      for (const cancel of [true, false]) {
        const controller = new AbortController();
        let batches = 0;
        try {
          const session = await load(cancel ? large : large.replace('</Data>', '</Broken>'), {
            signal: controller.signal,
            progress() {
              batches++;
              if (cancel) controller.abort();
            },
          });
          await session.close();
          throw new Error('Unexpected import success');
        } catch (e) {
          if (!batches || !(cancel ? e.name === 'AbortError' : /XTF24:/.test(e.message))) throw e;
        }
        if ((await entries()).length) throw new Error('Leaked incomplete import');
      }
      const imported = await load(labels);
      try {
        result.label = (await imported.query('SELECT text_value FROM scalar')).get(0).text_value;
      } finally {
        await imported.close();
      }
      if ((await entries()).length) throw new Error('Leaked multi-model import');
      return result;
    } finally { await client.dispose(); }
  }, { xml, identity, labels, catalog });
  assert.deepEqual(result, { counts: { transfer: 1, basket: 1, object: 5001, scalar: 5005, reference: 1 },
    exact: '99999999999999999999.999999999999999999', tid: 'p1', bid: 'b1', target: 1, label: 'Grüezi' });
});
