import test from 'node:test';
import assert from 'node:assert/strict';
import { context } from 'esbuild';
import { launchBrowser } from './test-browser.js';

test('Solothurn mirror, XTF 2.3 and model sources', { timeout: 120000 }, async (t) => {
  const server = await context({ write: false });
  const { port } = await server.serve({ servedir: 'build/shell', host: '127.0.0.1', port: 0 });
  t.after(() => server.dispose());
  const browser = await launchBrowser();
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.goto('http://127.0.0.1:' + port);
  await page.setInputFiles('#file', 'shell/live.xtf');
  await page.waitForSelector('#prompt:visible', { timeout: 90000 });
  const log = page.locator('#grid');
  assert.equal(await page.locator('.error').count(), 0, await log.innerText());
  async function enter(text) {
    await page.locator('.cm-content').click();
    await page.keyboard.insertText(text);
    await page.keyboard.press('Enter');
    await page.waitForSelector('#prompt:not([aria-busy]):visible');
  }
  await enter('SELECT Massstab FROM Siegfriedkarte;');
  await page.waitForSelector('td,.error');
  assert.match(await log.innerText(), /Siegfriedkarte_25000/);
  await enter('.model');
  const models = (await log.locator('pre').last().innerText()).split('\n');
  assert.ok(models.length > 1, models.join(','));
  for (const name of models) {
    await enter('.model ' + name);
    assert.ok((await log.locator('pre').last().innerText()).includes('MODEL ' + name), name);
  }
  await enter('.reset');
});
