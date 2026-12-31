import test from 'node:test';
import assert from 'node:assert/strict';
import { context } from 'esbuild';
import { launchBrowser } from './test-browser.js';

test('IQL startup sequence, interruption and missing font', async (t) => {
  const server = await context({ write: false });
  const { port } = await server.serve({ servedir: 'build/shell', host: '127.0.0.1', port: 0 });
  t.after(() => server.dispose());
  const browser = await launchBrowser();
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.setDefaultTimeout(7000);
  await page.clock.install({ time: new Date('2026-01-01T00:00:00Z') });
  await page.clock.pauseAt(new Date('2026-01-01T00:01:00Z'));
  await page.goto('http://127.0.0.1:' + port);
  const log = page.locator('#grid');
  const intro = log.locator('.intro');
  const promptOpacity = () => page.locator('#prompt').evaluate((el) => getComputedStyle(el).opacity);
  const title = log.getByText('INTERLIS Explorer | IQL', { exact: true });
  const font = (locator) => locator.evaluate((el) => getComputedStyle(el).fontFamily);
  await intro.filter({ hasText: /^4$/ }).waitFor();
  assert.match(await font(intro), /^DotMatrix/);
  for (const text of ['4', '4 8', '4 8 15', '4 8 15 16', '4 8 15 16 23', '4 8 15 16 23 42']) {
    assert.equal(await log.innerText(), text);
    assert.equal(await promptOpacity(), '0');
    await page.clock.runFor(300);
  }
  assert.equal(await log.innerText(), '4 8 15 16 23 42\nready');
  await page.clock.runFor(599);
  assert.equal(await promptOpacity(), '0');
  assert.equal(await log.innerText(), '4 8 15 16 23 42\nready');
  await page.clock.runFor(1);
  assert.equal(await intro.count(), 0);
  assert.equal(await promptOpacity(), '1');
  assert.match(await font(title), /^OpenMono/);
  const welcome = await log.innerText();

  await page.reload();
  await intro.waitFor();
  await page.keyboard.insertText('.help');
  assert.equal(await promptOpacity(), '1');
  assert.equal(await log.innerText(), welcome);
  assert.equal(await page.locator('.cm-content').innerText(), '.help');
  await page.keyboard.press('Enter');
  await page.clock.runFor(2500);
  assert.equal(await log.locator('.help').count(), 1);
  assert.equal(await title.count(), 1);

  await page.reload();
  await intro.waitFor();
  await page.click('#reset');
  assert.equal(await log.innerText(), welcome);
  await page.clock.runFor(2500);
  assert.equal(await log.innerText(), welcome);

  await page.reload();
  await intro.waitFor();
  await page.click('summary');
  await page.getByRole('button', { name: 'Bibliothek' }).click();
  assert.equal(await intro.count(), 0);
  await page.waitForSelector('#prompt:visible', { timeout: 30000 });
  await page.clock.runFor(2500);
  assert.equal(await log.locator('table').count(), 2, await log.innerText());
  assert.equal(await title.count(), 1);
  // OPFS cleanup can retry on a timer after the database closes.
  await page.clock.resume();
  await page.click('#reset');
  await page.waitForSelector('#prompt:visible');

  await page.route('**/DotMatrixMono-Regular.ttf', (route) => route.abort());
  await page.reload();
  await title.waitFor();
  assert.equal(await log.innerText(), welcome);
});

test('IQL terminal, automatic completion, history and object inspection', async (t) => {
  const server = await context({ write: false });
  const { port } = await server.serve({ servedir: 'build/shell', host: '127.0.0.1', port: 0 });
  t.after(() => server.dispose());
  const browser = await launchBrowser();
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.on('pageerror', console.error);
  page.setDefaultTimeout(7000);
  await page.goto('http://127.0.0.1:' + port);
  const log = page.locator('#grid');
  const input = page.locator('.cm-content');
  async function enter(text) {
    await input.click();
    await page.keyboard.press('ControlOrMeta+a');
    await page.keyboard.insertText(text);
    await page.keyboard.press('Enter');
    await page.waitForSelector('#prompt:not([aria-busy]):visible');
  }
  async function example(name, tableCount = 2) {
    await page.click('summary');
    await page.getByRole('button', { name, exact: true }).click();
    await page.waitForSelector('#prompt:not([aria-busy]):visible', { timeout: 30000 });
    assert.equal(await log.locator('table').count(), tableCount, await log.innerText());
  }
  assert.equal(await page.title(), 'INTERLIS Explorer | IQL');
  await log.getByText('INTERLIS Explorer | IQL', { exact: true }).waitFor();
  assert.equal(await log.locator('pre').first().innerText(), 'INTERLIS Explorer | IQL');
  const version = log.locator('pre').nth(1);
  const banner = await version.innerText();
  assert.match(banner, /^Version \S+(?: \([a-f0-9]{8}(?:-dirty)?\))?$/);
  assert.equal(await version.getAttribute('class'), 'dim');
  const commit = version.locator('a');
  if (banner.includes('(')) {
    const url = await commit.getAttribute('href');
    assert.match(url, /^https:\/\/github\.com\/edigonzales\/interlis-explorer\/commit\/(?:[a-f0-9]{40}|[a-f0-9]{64})$/);
    assert.equal(await commit.innerText(), url.split('/').at(-1).slice(0, 8));
    await browser.route(url, (route) => route.fulfill({ body: 'Commit' }));
    const opened = page.waitForEvent('popup');
    await commit.click();
    const tab = await opened;
    await tab.waitForURL(url);
    assert.equal(await tab.evaluate(() => window.opener), null);
    await tab.close();
  } else {
    assert.equal(await commit.count(), 0);
  }
  const theme = page.locator('#theme');
  assert.ok(await theme.locator('.bi-moon').isVisible());
  await theme.click();
  assert.ok(await theme.locator('.bi-sun').isVisible());
  assert.ok(await theme.locator('.bi-moon').isHidden());
  await theme.click();
  const center = async (selector) => {
    const box = await page.locator(selector).boundingBox();
    return box.y + box.height / 2;
  };
  assert.ok(Math.abs(await center('summary') - await center('summary svg')) < 1);
  await input.click();
  await page.keyboard.type('SEL');
  await page.waitForSelector('.cm-tooltip-autocomplete');
  assert.match(await page.locator('.cm-tooltip-autocomplete').innerText(), /SELECT/i);
  await page.keyboard.press('Enter');
  assert.equal((await input.innerText()).trim().toUpperCase(), 'SELECT');
  await input.locator('.keyword').waitFor();
  await input.evaluate((el) => {
    el.lostHighlight = false;
    el.observer = new MutationObserver(() => {
      if (!el.querySelector('.keyword')) el.lostHighlight = true;
    });
    el.observer.observe(el, { childList: true, subtree: true, attributes: true });
  });
  await page.keyboard.type(' * ');
  assert.equal(await input.evaluate((el) => {
    el.observer.disconnect();
    return el.lostHighlight;
  }), false);
  await page.keyboard.press('ControlOrMeta+a');
  await page.keyboard.type('.he');
  await page.waitForSelector('.cm-tooltip-autocomplete [aria-selected=true]');
  await page.keyboard.press('Enter');
  assert.equal(await input.innerText(), '.help');
  assert.equal(await log.locator('.help').count(), 0);
  await page.keyboard.press('Enter');
  await log.locator('.help').waitFor();
  assert.equal(await log.locator('.help .keyword').filter({ hasText: /^\./ }).count(), 8);
  assert.equal(await log.locator('.help .argument').first().innerText(), '[Name]');
  await page.waitForSelector('#prompt:not([aria-busy]):visible');
  assert.match(await log.innerText(), /\.datasets/);
  const help = log.locator('.help').last();
  const reference = await help.innerText();
  assert.deepEqual(await help.locator('h2').allTextContents(), ['Shell-Befehle', 'IQL-Kurzreferenz']);
  assert.equal(await help.locator('h3').count(), 8);
  assert.match(reference, /DESCRIBE <Klasse>;/);
  assert.match(reference, /WITHIN_DISTANCE/);
  await page.waitForFunction(() => document.querySelector(".help").getBoundingClientRect().top >= 54);
  const original = page.viewportSize();
  await page.setViewportSize({ width: 375, height: 700 });
  assert.ok(await help.evaluate(el => el.scrollWidth <= el.clientWidth));
  await page.setViewportSize(original);
  assert.equal(await help.locator('a').count(), 2);
  for (const [name, path] of [
    ['IQL in der Praxis', 'blob/main/docs/usage/iql.md'],
    ['IQL-Sprachreferenz (AsciiDoc-Quellen)', 'tree/main/docs/iql'],
  ]) {
    const docs = help.getByRole('link', { name });
    const url = 'https://github.com/edigonzales/interlis-explorer/' + path;
    assert.equal(await docs.getAttribute('href'), url);
    await browser.route(url, (route) => route.fulfill({ body: 'IQL' }));
    const opened = page.waitForEvent('popup');
    await docs.click();
    const tab = await opened;
    await tab.waitForURL(url);
    assert.equal(await tab.evaluate(() => window.opener), null);
    await tab.close();
  }
  const menu = [
    'Quartier am Rainweg (IQL-Doku)',
    'Baumkataster',
    'Bibliothek',
    'Gebäude und Wohnungen',
    'Veloverleih',
    'Wetterstation',
  ];
  assert.deepEqual(await page.locator('#menu button').allTextContents(), menu);
  await example(menu[0]);
  assert.deepEqual(await log.locator('tbody td').allTextContents(), [
    'Scheune', '1910', 'Linde', '1970', 'Hof', '2020',
    'Scheune', '0', 'Linde', '1', 'Hof', '2',
  ]);
  await example('Bibliothek');
  await example('Veloverleih', 3);
  await example('Wetterstation');
  assert.deepEqual(await log.locator('tbody td').allTextContents(), [
    '08:00', '12', '12:00', 'MISSING', '16:00', '19', '3', '2',
  ]);
  await example('Baumkataster');
  await enter('.help');
  assert.equal(await help.innerText(), reference);
  await page.keyboard.type('SEL');
  await page.waitForSelector('.cm-tooltip-autocomplete');
  assert.ok((await input.boundingBox()).y < original.height);
  await page.keyboard.press('Escape');
  await page.keyboard.press('ControlOrMeta+a');
  await page.keyboard.press('Backspace');
  assert.equal(await log.locator('.result + pre').first().innerText(), 'Ergebnis 1 | 25 Zeilen');
  const buttons = log.locator('table').first().locator('button');
  assert.equal(await buttons.count(), 20);
  assert.equal(await buttons.last().textContent(), '25');
  await buttons.last().click();
  await page.waitForSelector('#prompt:not([aria-busy]):visible');
  assert.match(await log.innerText(), /Basket b1/);
  await enter('.inspect 1:11');
  assert.match(await log.innerText(), /Zeile nicht angezeigt/);
  await enter('.model Baumkataster');
  assert.match(await log.innerText(), /CLASS Baum/);
  await enter('SELECT Standort FROM Baum !! ;');
  assert.equal(await log.locator('table').count(), 2);
  await enter('SELECT Standort FROM Baum WHERE Baumart == "Linde;"');
  assert.equal(await log.locator('table').count(), 2);
  await enter('SELECT Standort FROM Baum');
  assert.match(await input.innerText(), /Standort/);
  await enter('SELECT COUNT(*) AS Anzahl FROM Baum;');
  assert.equal(await log.locator('table').count(), 3, await log.innerText());
  assert.equal(await log.locator('table').last().locator('button').count(), 0);
  await enter('.inspect 1');
  assert.match(await log.innerText(), /Kein eindeutiges/);
  await page.keyboard.type('SELECT Standort FROM Ba');
  await page.waitForSelector('.cm-tooltip-autocomplete');
  assert.match(await page.locator('.cm-tooltip-autocomplete').innerText(), /Baum/);
  await page.keyboard.press('Escape');
  await page.waitForSelector('.cm-tooltip-autocomplete', { state: 'hidden' });
  assert.match(await input.innerText(), /FROM Ba$/);
  await page.keyboard.type('u');
  await page.waitForSelector('.cm-tooltip-autocomplete');
  await page.keyboard.press('Tab');
  assert.match(await input.innerText(), /FROM Baum/i);
  await example('Gebäude und Wohnungen');
  await enter('.inspect 1:1');
  assert.match(await log.innerText(), /Zimmer[\s\S]*Zimmer[\s\S]*Zimmer/);
  await enter('.reset');
  assert.equal(await version.innerText(), banner);
  assert.equal(await log.locator('table').count(), 0);
});
