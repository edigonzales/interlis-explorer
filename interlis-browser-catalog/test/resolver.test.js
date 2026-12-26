import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { selectModel, resolveModels } from '../resolver.js';

const base = 'https://geo.so.ch/models/mirror/kgk/';
const schema = 'ili2_4';
const root = { modelName: 'Survey', modelVersion: 'A' };
const model = {
  name: 'Survey',
  schema,
  version: 'A',
  url: base + 'Survey.ili',
  selected: true,
  md5: createHash('md5').update('source').digest('hex'),
};
const catalog = (...models) => ({ formatVersion: 1, repositories: [{ base, models }] });

test('uses SDK default and exact decisions in repository order', () => {
  const old = { ...model, version: 'Z', selected: false };
  const index = catalog({ ...model, browseOnly: true }, { ...model, schema: 'ili2_3' }, old, model);
  index.repositories.push({ base, models: [{ ...model, url: base + 'Later.ili' }] });
  assert.equal(selectModel(index, schema, { modelName: 'Survey' }), model);
  assert.equal(selectModel(index, schema, { ...root, modelVersion: 'Z' }), old);
  assert.throws(() => selectModel(index, schema, { ...root, modelVersion: 'B' }), {
    code: 'VERSION_MISMATCH',
  });
  assert.throws(() => selectModel(catalog({ ...model, ambiguous: true }), schema, root), {
    code: 'AMBIGUOUS',
  });
  assert.throws(() => selectModel(catalog({ ...model, url: 'https://example.org/file' }), schema, root), {
    code: 'INVALID_LOCATION',
  });
});

// Only the session lifecycle is simulated. The live test exercises the generated compiler.
function session(missingModels = []) {
  return {
    closed: [],
    batches: [],
    released: [],
    opens: 0,
    openSession() {
      return ++this.opens;
    },
    closeSession(handle) {
      this.closed.push(handle);
    },
    state() {
      return { workspaceRevision: String(this.batches.length) };
    },
    updateSources(handle, request) {
      assert.equal(request.expectedWorkspaceRevision, this.state().workspaceRevision);
      this.batches.push(request.updates);
    },
    analyze() {
      return { snapshotId: 's', missingModels };
    },
    releaseSnapshot(handle, id) {
      this.released.push(id);
    },
  };
}

test('two roots in one file share a verified download and one revision', async () => {
  const client = session();
  let calls = 0;
  const result = await resolveModels(
    client,
    catalog(model, { ...model, name: 'Other' }),
    schema,
    [root, { modelName: 'Other' }],
    {
      fetchFile: () => {
        calls++;
        return new Response('source');
      },
    },
  );
  assert.equal(calls, 1);
  assert.equal(result.request.expectedWorkspaceRevision, '1');
  assert.equal(client.batches[0].length, 1);
  assert.equal(client.batches[0][0].change.text, 'source');
  assert.deepEqual(client.released, ['s']);
  assert.deepEqual(client.closed, []);
});

test('missing import and unreachable file are distinct failures', async () => {
  const client = session([{ modelName: 'Missing' }]);
  await assert.rejects(
    resolveModels(client, catalog(model), schema, [root], { fetchFile: () => new Response('source') }),
    { code: 'NOT_FOUND' },
  );
  await assert.rejects(
    resolveModels(client, catalog(model), schema, [root], {
      fetchFile: () => new Response(null, { status: 404 }),
    }),
    { code: 'HTTP_404' },
  );
  assert.deepEqual(client.closed, [1, 2]);
});

test('content change discards the session and retries only once', async () => {
  const client = session();
  let refreshes = 0;
  await assert.rejects(
    resolveModels(client, catalog(model), schema, [root], {
      fetchFile: () => new Response('different'),
      refreshCatalog: () => {
        refreshes++;
        return catalog(model);
      },
    }),
    { code: 'CONTENT_MISMATCH' },
  );
  assert.equal(refreshes, 1);
  assert.deepEqual(client.closed, [1, 2]);
  assert.deepEqual(client.batches, []);
});

test('late response after cancellation never reaches the workspace', async () => {
  const client = session();
  const controller = new AbortController();
  await assert.rejects(
    resolveModels(client, catalog(model), schema, [root], {
      signal: controller.signal,
      fetchFile: () => {
        controller.abort();
        return new Response('source');
      },
    }),
    { name: 'AbortError' },
  );
  assert.deepEqual(client.closed, [1]);
  assert.deepEqual(client.batches, []);
});

test('new catalog revision starts with a fresh session after a stale import', async () => {
  const client = session();
  const replacement = { ...model, url: base + 'Replacement.ili' };
  const result = await resolveModels(client, catalog(model), schema, [root], {
    fetchFile: (url) => new Response(url === model.url ? 'old' : 'source'),
    refreshCatalog: () => catalog(replacement),
  });
  assert.deepEqual(client.closed, [1]);
  assert.equal(result.handle, 2);
  assert.equal(client.batches[0][0].sourceId, replacement.url);
});

test('a repeated missing import cannot trigger an unbounded download loop', async () => {
  const client = session([root]);
  await assert.rejects(
    resolveModels(client, catalog(model), schema, [root], {
      fetchFile: () => new Response('source'),
    }),
    { code: 'UNRESOLVED' },
  );
  assert.deepEqual(client.closed, [1]);
  assert.equal(client.batches.length, 1);
});
