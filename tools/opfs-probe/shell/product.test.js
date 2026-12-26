import test from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';

// Run the built UI in a normal browser without installing an automation driver.
test('Product browser: live model, object and scalar', { timeout: 120000 }, async (t) => {
  const result = Promise.withResolvers();
  const endpoint = '/' + randomUUID();
  const server = createServer(async (req, res) => {
    if (req.method === 'POST' && req.url === endpoint) {
      let data = '';
      for await (const chunk of req) data += chunk;
      res.end();
      try {
        result.resolve(JSON.parse(data));
      } catch (e) {
        result.reject(e);
      }
      return;
    }
    const name = req.url === '/' ? 'index.html' : req.url.slice(1);
    if (!/^[\w.-]+\.(js|html|css|wasm|json|xtf)$/.test(name)) return res.writeHead(404).end();
    try {
      const type = {
        js: 'text/javascript',
        css: 'text/css',
        wasm: 'application/wasm',
        html: 'text/html',
        json: 'application/json',
        xtf: 'application/xml',
      }[name.split('.').pop()];
      let body = await readFile(name === 'live.xtf' ? 'shell/live.xtf' : 'build/ap7-shell/' + name);
      if (name === 'index.html')
        body = body
          .toString()
          .replace(
            '</html>',
            '<script type="module">(' + check.toString() + ')("' + endpoint + '")</script></html>',
          );
      res.writeHead(200, { 'Content-Type': type }).end(body);
    } catch {
      res.writeHead(404).end();
    }
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => {
    server.close();
    server.closeAllConnections();
  });
  console.log('http://127.0.0.1:' + server.address().port);
  const report = await result.promise;
  console.log(report);
  assert.ifError(report.error);
  assert.deepEqual(report.row, ['1', 'Siegfriedkarten_V1_1.Siegfriedkarten.Siegfriedkarte', 's1', '1']);
  assert.ok(report.scalar.includes('Siegfriedkarte_25000'));
  assert.equal(report.cleaned, true);
});

async function check(endpoint) {
  const report = { browser: navigator.userAgent };
  const el = (id) => document.getElementById(id);
  const cells = () => Array.from(document.querySelectorAll('td'), (cell) => cell.textContent);
  async function until(done) {
    const start = Date.now();
    while (!done()) {
      if (document.querySelector('.error')) throw Error(el('grid').textContent);
      if (Date.now() - start > 60000) throw Error('Timeout: ' + el('status').textContent);
      await new Promise((resolve) => setTimeout(resolve, 100));
    }
  }
  try {
    const transfer = new DataTransfer();
    transfer.items.add(new File([await (await fetch('/live.xtf')).blob()], 'live.xtf'));
    el('file').files = transfer.files;
    el('file').dispatchEvent(new Event('change'));
    await until(() => cells().length);
    report.row = cells();
    const group = document.querySelectorAll('details')[3];
    group.open = true;
    group.querySelector('button').click();
    await until(() => cells().length);
    report.scalar = cells();
    el('close').click();
    await until(() => !el('pick').disabled && el('run').disabled);
    const root = await navigator.storage.getDirectory();
    const fs = await (await root.getDirectoryHandle('duckdb')).getDirectoryHandle('fs');
    report.cleaned = true;
    for await (const key of fs.keys()) if (key.startsWith('interlis-explorer-v1-')) report.cleaned = false;
  } catch (error) {
    report.error = String(error);
  }
  await fetch(endpoint, { method: 'POST', body: JSON.stringify(report) });
}
