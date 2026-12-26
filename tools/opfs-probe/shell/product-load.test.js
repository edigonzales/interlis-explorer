import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { createReadStream } from 'node:fs';
import { mkdtemp, rm } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';
import { build } from 'esbuild';
import { generate } from './fixture.js';

// Use an isolated origin and a disk-backed File without WebDriver or a giant in-memory upload.
test('Product browser: OPFS load', { timeout: 1800000 }, async (t) => {
  const count = Number(process.env.ITEMS || 262144);
  assert.ok(Number.isSafeInteger(count) && count > 0);
  const folder = await mkdtemp('build/ap7-');
  t.after(() => rm(folder, { recursive: true, force: true }));
  const path = folder + '/large.xtf';
  const bytes = await generate(path, count);
  const bundle = await build({ entryPoints: ['session.js'], format: 'esm', bundle: true, write: false });
  const endpoint = '/' + randomUUID();
  const result = Promise.withResolvers();
  const server = createServer(async (req, res) => {
    if (req.method === 'POST' && req.url === endpoint) {
      let data = '';
      for await (const chunk of req) data += chunk;
      res.end();
      console.log(data);
      const report = JSON.parse(data);
      if (report.done) result.resolve(report);
      return;
    }
    if (req.url === '/')
      return res
        .writeHead(200, { 'Content-Type': 'text/html' })
        .end(
          '<!doctype html><body><pre></pre><script type="module">(' +
            verify.toString() +
            ')("' +
            endpoint +
            '")</script>',
        );
    if (req.url === '/session.js')
      return res.writeHead(200, { 'Content-Type': 'text/javascript' }).end(bundle.outputFiles[0].text);
    if (req.url === '/large.xtf') {
      res.writeHead(200, { 'Content-Type': 'application/xml', 'Content-Length': bytes });
      return createReadStream(path).pipe(res);
    }
    if (!/^\/[\w.-]+\.(js|wasm|ili)$/.test(req.url)) return res.writeHead(404).end();
    res.setHeader('Content-Type', req.url.endsWith('.wasm') ? 'application/wasm' : 'text/javascript');
    createReadStream('build/shell' + req.url)
      .on('error', () => res.writeHead(404).end())
      .pipe(res);
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => {
    server.close();
    server.closeAllConnections();
  });
  console.log('http://127.0.0.1:' + server.address().port);
  const report = await result.promise;
  assert.ifError(report.error);
  assert.equal(report.bytes, bytes);
  assert.deepEqual(report.values, [count + 1, count * 4096 + 6, count, count]);
  assert.deepEqual(report.iql, [count, count]);
  assert.ok(report.cleaned);
});

async function verify(endpoint) {
  const report = { browser: navigator.userAgent };
  function send(data) {
    document.querySelector('pre').textContent = JSON.stringify(data, null, 2);
    return fetch(endpoint, { method: 'POST', body: JSON.stringify(data) });
  }
  let root, session;
  try {
    await send(report);
    const { importXtf } = await import('/session.js');
    root = await navigator.storage.getDirectory();
    const handle = await root.getFileHandle('input.xtf', { create: true });
    const response = await fetch('/large.xtf');
    await response.body.pipeTo(await handle.createWritable());
    const file = await handle.getFile();
    report.bytes = file.size;
    const model = await (await fetch('/RelationsDemo.ili')).text();
    const start = performance.now();
    let last = -1;
    session = await importXtf(file, {
      localSources: new Map([['memory:/RelationsDemo.ili', model]]),
      progress(counts, { bytesRead, total }) {
        const step = Math.floor((10 * bytesRead) / total);
        if (step > last) {
          last = step;
          send({ percent: step * 10, objects: counts.object, ms: Math.round(performance.now() - start) });
        }
      },
    });
    report.ms = Math.round(performance.now() - start);
    const result = await session.execute('SELECT COUNT(*) AS Anzahl, COUNT(i->details->owner->title) AS Treffer FROM Item i');
    report.iql = result.rows[0].values.map(cell => Number(cell.value));
    const table = await session.query(`SELECT (SELECT count(*) FROM object) AS objects,
      (SELECT sum(length(text_value))::BIGINT FROM scalar) AS chars,
      count(*) AS refs, count(*) FILTER (WHERE target_position = 1) AS hits FROM reference`);
    report.values = ['objects', 'chars', 'refs', 'hits'].map((key) => Number(table.get(0)[key]));
  } catch (error) {
    report.error = String(error);
  }
  try {
    await session?.close();
    await root.removeEntry('input.xtf');
    const fs = await (await root.getDirectoryHandle('duckdb')).getDirectoryHandle('fs');
    report.cleaned = true;
    for await (const key of fs.keys()) if (key.startsWith('interlis-explorer-v1-')) report.cleaned = false;
  } catch (error) {
    report.error ??= String(error);
  }
  await send({ ...report, done: true });
}
