import test from 'node:test';
import assert from 'node:assert/strict';
import { context } from 'esbuild';
import { chromium, firefox, webkit } from 'playwright';

const channel = process.env.BROWSER || 'chromium';
test('Live mirror to SQL shell in ' + channel, { timeout: 120000 }, async (t) => {
  const server = await context({ write: false });
  const { port } = await server.serve({ servedir: 'build/ap7-shell', host: '127.0.0.1', port: 0 });
  t.after(() => server.dispose());
  const engine = { chromium, firefox, webkit, chrome: chromium, msedge: chromium }[channel];
  const browser = await engine.launchPersistentContext('', {
    executablePath: process.env.EXECUTABLE,
    channel: ['chrome', 'msedge'].includes(channel) ? channel : undefined,
  });
  t.after(() => browser.close());
  const page = await browser.newPage();
  const models = [];
  page.on('response', (r) => {
    if (r.url().startsWith('https://geo.so.ch/models/mirror/')) models.push(r.url());
  });
  page.on('pageerror', console.error);
  await page.goto('http://127.0.0.1:' + port);
  console.log(await page.evaluate(() => navigator.userAgent));
  await page.setInputFiles('#file', 'shell/live.xtf');
  await page.waitForSelector('#grid td, #grid .error', { timeout: 90000 });
  console.log(models, await page.locator('#grid').innerText());
  assert.ok(models.length > 1);
  assert.equal(new Set(models).size, models.length);
  assert.deepEqual(await page.locator('td').allTextContents(), [
    '1',
    'Siegfriedkarten_V1_1.Siegfriedkarten.Siegfriedkarte',
    's1',
    '1',
  ]);
  await page.locator('summary').filter({ hasText: 'scalar' }).click();
  await page.getByRole('button', { name: /Tabelle abfragen/ }).click();
  await page.getByRole('cell', { name: 'Siegfriedkarte_25000', exact: true }).waitFor();
  await page.click('#close');
  await page.waitForSelector('#pick:enabled');
});
