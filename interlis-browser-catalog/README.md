# Modellauflösung im Browser

[Build und Tests](../docs/development/build.md#browserkatalog-erzeugen-und-prüfen) ·
[Format und Sitzungsbesitz](../docs/contracts/explorer.md#browserkatalog-v1)

Der Webhost stellt das erzeugte catalog.json bereit und bindet resolver.js
mit seiner npm-Abhängigkeit über einen Bundler oder eine Import Map ein.
Das Beispiel erwartet einen aktiven CompilerClient und ein AbortSignal.

```js
import { resolveModels } from './resolver.js';

async function loadCatalog(signal) {
  const response = await fetch('./catalog.json', { signal, cache: 'no-cache' });
  if (!response.ok) throw new Error('Catalog HTTP ' + response.status);
  return response.json();
}

const roots = [{ modelName: 'StandardSymbology', modelVersion: '2016-01-21' }];
const { handle, request } = await resolveModels(
  client, await loadCatalog(signal), 'ili2_4', roots,
  { signal, refreshCatalog: loadCatalog },
);
try {
  const result = await client.compile(handle, request);
  console.log(result.outcome, result.diagnostics);
} finally {
  await client.closeSession(handle);
}
```
