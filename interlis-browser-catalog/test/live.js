import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { chromium } from 'playwright';

test(
  'Solothurn: resolve and compile StandardSymbology and shared map models in WasmGC',
  { timeout: 90000 },
  async (t) => {
    const web = process.env.INTERLIS_WEB || '../../interlis-web/interlis-wasm-teavm/build/web';
    const catalog = JSON.parse(await readFile('build/catalog.json', 'utf8'));
    const browser = await chromium.launch();
    t.after(() => browser.close());
    const page = await browser.newPage();
    page.on('console', (msg) => console.log(msg.text().slice(0, 200)));
    await page.route('http://localhost/**', async (route) => {
      const path = new URL(route.request().url()).pathname;
      if (path === '/')
        return route.fulfill({
          contentType: 'text/html',
          body: '<script type="importmap">{"imports":{"@noble/hashes/":"/hashes/"}}</script>',
        });
      const file = path.startsWith('/hashes/')
        ? 'node_modules/@noble' + path
        : path === '/resolver.js'
          ? 'resolver.js'
          : web + path;
      await route.fulfill({
        path: file,
        contentType: path.endsWith('.wasm') ? 'application/wasm' : 'text/javascript',
      });
    });
    await page.goto('http://localhost/');
    async function compile(schema, roots) {
      const result = await page.evaluate(
        async ({ catalog, schema, roots }) => {
          const { CompilerClient } = await import('/compiler-client.js');
          const { resolveModels } = await import('/resolver.js');
          const client = new CompilerClient();
          try {
            const downloads = [];
            const { handle, request } = await resolveModels(client, catalog, schema, roots, {
              fetchFile(url, options) {
                downloads.push(url);
                return fetch(url, options);
              },
            });
            const files = Object.keys(client.state(handle).sourceRevisions);
            const compiled = await client.compile(handle, request);
            await client.closeSession(handle);
            return {
              files,
              downloads,
              outcome: compiled.outcome,
              diagnostics: compiled.diagnostics?.map((d) => [d.code, d.range?.source, d.range?.startOffset]),
            };
          } finally {
            await client.dispose();
          }
        },
        { catalog, schema, roots },
      );
      console.log(JSON.stringify(result));
      assert.equal(result.outcome, 'succeeded');
      assert.deepEqual(result.downloads.toSorted(), result.files.toSorted());
      return result;
    }
    for (const schema of ['ili2_3', 'ili2_4']) {
      const result = await compile(schema, [{ modelName: 'StandardSymbology', modelVersion: '2016-01-21' }]);
      const folder = schema === 'ili2_3' ? '/refhb23/' : '/refhb24/';
      assert.ok(result.files.some((url) => url.includes(folder + 'StandardSymbology')));
      assert.ok(result.files.some((url) => url.includes(folder + 'AbstractSymbology')));
    }
    const shared = await compile('ili2_3', [
      { modelName: 'Siegfriedkarten_V1_1' },
      { modelName: 'Dufourkarten_V1_1' },
    ]);
    assert.equal(shared.downloads.filter((url) => url.endsWith('/Historische_Karten_V1_1.ili')).length, 1);
  },
);
