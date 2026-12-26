import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFile, rm, mkdtemp } from 'node:fs/promises';
import { context } from 'esbuild';
import { launchBrowser, channel } from './test-browser.js';

import { generate } from './fixture.js';

test('XTF load and cleanup in ' + channel, { timeout: 1800000 }, async (t) => {
  const count = Number(process.env.ITEMS || 262144);
  assert.ok(Number.isSafeInteger(count) && count > 0);
  const folder = await mkdtemp('build/ap7-');
  t.after(() => rm(folder, { recursive: true, force: true }));
  const path = folder + '/load.xtf';
  const bytes = await generate(path, count);
  console.log({ count, bytes });
  const server = await context({ write: false });
  const { port } = await server.serve({ servedir: 'build/shell', host: '127.0.0.1', port: 0 });
  t.after(() => server.dispose());
  const browser = await launchBrowser();
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.on('pageerror', console.error);
  page.on('console', (m) => {
    if (m.type() === 'error') console.error(m.text().slice(0, 300));
  });
  const body = await readFile('build/shell/RelationsDemo.ili', 'utf8');
  const base = 'https://geo.so.ch/models/mirror/test/';
  const url = base + 'RelationsDemo.ili';
  const model = {
    name: 'RelationsDemo',
    schema: 'ili2_4',
    selected: true,
    url,
    md5: createHash('md5').update(body).digest('hex'),
  };
  await page.route('**/catalog.json', (route) =>
    route.fulfill({ json: { formatVersion: 1, repositories: [{ base, models: [model] }] } }),
  );
  await page.route(url, (route) => route.fulfill({ body, headers: { 'Access-Control-Allow-Origin': '*' } }));
  await page.goto('http://127.0.0.1:' + port);
  console.log(await page.evaluate(() => navigator.userAgent));
  const start = Date.now();
  const timer = setInterval(async () => {
    const status = await page
      .locator('#status')
      .textContent()
      .catch(() => null);
    const storage = await page
      .evaluate(async () => {
        const root = await navigator.storage.getDirectory();
        const fs = await (await root.getDirectoryHandle('duckdb')).getDirectoryHandle('fs');
        const sizes = {};
        for await (const [key, dir] of fs.entries()) {
          if (!key.startsWith('interlis-explorer-v1-')) continue;
          for await (const [name, handle] of dir.entries()) {
            if (handle.kind === 'file') sizes[name] = (await handle.getFile()).size;
          }
        }
        return sizes;
      })
      .catch(() => null);
    console.log(Math.round((Date.now() - start) / 1000), status, storage);
  }, 10000);
  t.after(() => clearInterval(timer));
  await page.setInputFiles('#file', path);
  await page.waitForSelector('#grid .dim:last-child, #grid .error', { timeout: 1700000 });
  await page.waitForSelector('#prompt:visible', { timeout: 1700000 });
  assert.equal(await page.locator('.error').count(), 0, await page.locator('#grid').innerText());
  const ms = Date.now() - start;
  const sizes = () =>
    page.evaluate(async () => {
      const root = await navigator.storage.getDirectory();
      const fs = await (await root.getDirectoryHandle('duckdb')).getDirectoryHandle('fs');
      const result = [];
      for await (const [key, dir] of fs.entries()) {
        if (key.startsWith('interlis-explorer-v1-'))
          result.push((await (await dir.getFileHandle('data.db')).getFile()).size);
      }
      return result;
    });
  const files = await sizes();
  console.log({ ms, files });
  assert.equal(files.length, 1);
  assert.ok(files[0] > bytes / 2);
  await page.locator('.cm-content').click();
  await page.keyboard.press('ControlOrMeta+a');
  await page.keyboard.insertText(
    'SELECT COUNT(*) AS Anzahl, COUNT(i->details->owner->title) AS Treffer FROM Item i;',
  );
  const started = Date.now();
  await page.keyboard.press('Enter');
  await page.waitForSelector('#grid td, #grid .error', { timeout: 120000 });
  assert.deepEqual(
    await page.locator('td').allTextContents(),
    [String(count), String(count)],
    await page.locator('#grid').innerText(),
  );
  console.log({ queryMs: Date.now() - started });
  await page.click('#reset');
  await page.waitForSelector('#pick:enabled');
  assert.deepEqual(await sizes(), []);
});
