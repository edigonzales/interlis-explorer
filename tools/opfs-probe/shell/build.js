import { buildVersion } from './version.js';
import { build, context } from 'esbuild';
import { cp, copyFile, mkdir } from 'node:fs/promises';

const ui = process.argv.includes('--ap7') ? 'shell/ap7/' : 'shell/';
const out = process.argv.includes('--ap7') ? 'build/ap7-shell' : 'build/shell';
const web = '../../../interlis-web/interlis-wasm-teavm/build/';
const duck = 'node_modules/@duckdb/duckdb-wasm/dist/';
const fixtures = '../../testdata/reference/iox/ili24/';
await mkdir(out, { recursive: true });
await cp('shell/fonts', out + '/fonts', { recursive: true });
if (ui === 'shell/') {
  for (const file of ['DotMatrixMono-Regular.ttf', 'DotMatrixMono-OFL.txt'])
    await copyFile('../../docs/iql/pdf/fonts/' + file, out + '/fonts/' + file);
}
await cp('shell/examples', out + '/examples', { recursive: true });
await copyFile('../../interlis-dbeaver/icons/interlis-database-large.svg', out + '/logo.svg');
await cp(web + 'web', out, { recursive: true });
for (const [source, target] of [
  [duck + 'duckdb-browser-base.worker.js', 'duckdb-worker.js'],
  [duck + 'duckdb-base.wasm', 'duckdb.wasm'],
  [web + 'xtf/xtf.wasm', 'xtf.wasm'],
  [web + 'generated/teavm/wasm-gc/interlis-compiler.wasm-runtime.js', 'runtime.js'],
  ['../../interlis-browser-catalog/build/catalog.json', 'catalog.json'],
  ['../../testdata/reference/iox/quartier/Quartier.ili', 'examples/Quartier.ili'],
  ['../../testdata/reference/iox/quartier/quartier.xtf', 'examples/Quartier.xtf'],
  [fixtures + 'RelationsDemo.ili', 'RelationsDemo.ili'],
  [fixtures + 'relations-demo.xtf', 'relations-demo.xtf'],
  [ui + 'index.html', 'index.html'],
  ['shell/completion.js', 'completion.js'],
  [ui + 'style.css', 'style.css'],
])
  await copyFile(source, out + '/' + target);
await build({ entryPoints: ['import-worker.js'], bundle: true, outfile: out + '/import-worker.js' });
await build({
  entryPoints: [ui + 'app.js'],
  bundle: true,
  format: 'esm',
  define: { EXPLORER_VERSION: JSON.stringify(buildVersion()) },
  external: ['/compiler-client.js'],
  outfile: out + '/app.js',
});
if (process.argv.includes('--serve')) {
  const ctx = await context({ write: false });
  const { port } = await ctx.serve({
    servedir: out,
    host: '127.0.0.1',
    port: Number(process.env.PORT || 4173),
  });
  console.log('http://127.0.0.1:' + port);
}
