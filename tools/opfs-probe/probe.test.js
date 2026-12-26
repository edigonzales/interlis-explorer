import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { build } from 'esbuild';
import { chromium, firefox, webkit } from 'playwright';

const browser = process.env.BROWSER || 'chromium';
test('OPFS storage, reference targets and external sort: ' + browser, { timeout: 240000 }, async (t) => {
  const dist = 'node_modules/@duckdb/duckdb-wasm/dist/';
  const bundle = await build({ entryPoints: ['probe.js'], bundle: true, write: false });
  const files = new Map([
    ['/', ['text/html', '<!doctype html><body>Running<script src="/probe.js"></script>']],
    ['/probe.js', ['text/javascript', bundle.outputFiles[0].contents]],
    ['/worker.js', ['text/javascript', await readFile(dist + 'duckdb-browser-base.worker.js')]],
    ['/duckdb.wasm', ['application/wasm', await readFile(dist + 'duckdb-base.wasm')]],
  ]);
  const { promise, resolve, reject } = Promise.withResolvers();
  const server = createServer((req, res) => {
    if (req.url === '/result' && req.method === 'POST') {
      let body = '';
      req.on('data', (chunk) => (body += chunk));
      req.on('end', () => {
        res.end();
        try {
          resolve(JSON.parse(body));
        } catch (e) {
          reject(e);
        }
      });
      return;
    }
    const file = files.get(req.url);
    if (!file) {
      res.writeHead(404).end();
      return;
    }
    res.setHeader('Content-Type', file[0]);
    res.end(file[1]);
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => {
    server.close();
    server.closeAllConnections();
  });
  const url = 'http://127.0.0.1:' + server.address().port;
  if (browser === 'manual') console.log(url);
  else {
    const engine = { chromium, chrome: chromium, msedge: chromium, firefox, webkit }[browser];
    const instance = await engine.launch({
      executablePath: process.env.EXECUTABLE,
      channel: ['chrome', 'msedge'].includes(browser) ? browser : undefined,
    });
    t.after(() => instance.close());
    const page = await instance.newPage();
    page.on('console', (msg) => console.log(msg.text().slice(0, 350)));
    page.on('pageerror', reject);
    page.on('crash', () => reject(new Error('Browser crashed')));
    await page.goto(url);
  }
  const result = await promise;
  console.log(result);
  assert.ifError(result.error);
  assert.ok(result.bytes > result.budget && result.spillFile && result.hits === result.rows - 2);
});
