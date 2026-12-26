import { md5 } from '@noble/hashes/legacy.js';
import { bytesToHex } from '@noble/hashes/utils.js';

export class ModelError extends Error {
  constructor(code, detail) {
    super(code + ': ' + detail);
    this.code = code;
  }
}

/** Resolve within one explicit language, retaining the SDK's index and version decisions. */
export function selectModel(catalog, schema, { modelName, modelVersion }) {
  if (catalog.formatVersion !== 1 || !['ili2_3', 'ili2_4'].includes(schema)) {
    throw new ModelError('UNSUPPORTED_CATALOG_OR_LANGUAGE', schema);
  }
  let known = false;
  for (const repo of catalog.repositories) {
    for (const entry of repo.models) {
      if (entry.schema !== schema || entry.name !== modelName || entry.browseOnly) continue;
      known = true;
      if (modelVersion == null) {
        if (!entry.selected) continue;
      } else {
        if (entry.version !== modelVersion) continue;
        if (entry.ambiguous) throw new ModelError('AMBIGUOUS', modelName);
      }
      const url = new URL(entry.url);
      if (
        url.origin !== 'https://geo.so.ch' ||
        !url.pathname.startsWith('/models/mirror/') ||
        !url.href.startsWith(repo.base) ||
        url.username ||
        url.password ||
        url.search ||
        url.hash
      ) {
        throw new ModelError('INVALID_LOCATION', entry.url);
      }
      return entry;
    }
  }
  throw new ModelError(known && modelVersion != null ? 'VERSION_MISMATCH' : 'NOT_FOUND', modelName);
}

async function source(entry, signal, fetchFile) {
  const options = {
    signal,
    cache: 'no-cache',
    redirect: 'error',
    credentials: 'omit',
    referrerPolicy: 'no-referrer',
  };
  const response = await fetchFile(entry.url, options);
  if (!response.ok) throw new ModelError('HTTP_' + response.status, entry.url);
  if (!response.body) throw new ModelError('EMPTY_RESPONSE', entry.url);
  const chunks = [];
  let length = 0;
  const reader = response.body.getReader();
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      length += value.length;
      if (length > 16 * 1024 * 1024) {
        await reader.cancel();
        throw new ModelError('SOURCE_TOO_LARGE', entry.url);
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const bytes = new Uint8Array(length);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.length;
  }
  // The repository MD5 detects stale mirror bytes. HTTPS supplies transport security.
  if (bytesToHex(md5(bytes)) !== entry.md5.toLowerCase()) {
    throw new ModelError('CONTENT_MISMATCH', entry.url);
  }
  return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
}

/**
 * Open an isolated compiler session for one catalog revision and language.
 * The caller owns the returned handle and must close it after compilation.
 * sources contains the verified text by URL for a worker-local transfer plan.
 * Missing imports are requested only from the compiler's analysis result.
 */
export async function resolveModels(
  client,
  catalog,
  schema,
  roots,
  { signal, fetchFile = fetch, refreshCatalog } = {},
) {
  const selectors = roots.map(({ modelName, modelVersion }) => ({
    kind: 'byName',
    modelName,
    ...(modelVersion == null ? {} : { modelVersion }),
  }));
  try {
    return await resolveRevision(client, catalog, schema, selectors, signal, fetchFile);
  } catch (error) {
    if (error.code !== 'CONTENT_MISMATCH' || !refreshCatalog) throw error;
    signal?.throwIfAborted();
    const next = await refreshCatalog(signal);
    return resolveRevision(client, next, schema, selectors, signal, fetchFile);
  }
}

async function resolveRevision(client, catalog, schema, selectors, signal, fetchFile) {
  signal?.throwIfAborted();
  if (!selectors.length) throw new ModelError('NO_ROOTS', schema);
  if (!['ili2_3', 'ili2_4'].includes(schema)) throw new ModelError('UNSUPPORTED_LANGUAGE', schema);
  const handle = await client.openSession({
    configuration: { allowedLanguages: [schema === 'ili2_3' ? '2.3' : '2.4'] },
  });
  const loaded = new Map();
  const sources = new Map();
  try {
    let requests = selectors;
    while (true) {
      signal?.throwIfAborted();
      const expectedWorkspaceRevision = client.state(handle).workspaceRevision;
      const updates = [];
      for (const request of requests) {
        const entry = selectModel(catalog, schema, request);
        if (loaded.has(entry.url)) {
          if (loaded.get(entry.url) !== entry.md5) throw new ModelError('CONFLICTING_DIGEST', entry.url);
          continue;
        }
        const text = await source(entry, signal, fetchFile);
        signal?.throwIfAborted();
        loaded.set(entry.url, entry.md5);
        sources.set(entry.url, text);
        updates.push({
          sourceId: entry.url,
          expectation: { kind: 'absent' },
          change: { kind: 'replace', text },
        });
      }
      if (!updates.length) throw new ModelError('UNRESOLVED', requests[0].modelName);
      await client.updateSources(handle, { expectedWorkspaceRevision, updates });
      signal?.throwIfAborted();
      const request = { roots: selectors, expectedWorkspaceRevision: client.state(handle).workspaceRevision };
      const analysis = await client.analyze(handle, request);
      await client.releaseSnapshot(handle, analysis.snapshotId);
      signal?.throwIfAborted();
      requests = analysis.missingModels;
      if (!requests.length) return { handle, request, sources };
    }
  } catch (error) {
    await client.closeSession(handle);
    throw error;
  }
}
