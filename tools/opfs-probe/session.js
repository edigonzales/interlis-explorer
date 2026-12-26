import { programOf, sample } from './shell/results.js';
import * as duckdb from '@duckdb/duckdb-wasm';
import { resolveModels } from '../../interlis-browser-catalog/resolver.js';

async function directory() {
  const root = await navigator.storage.getDirectory();
  const mount = await root.getDirectoryHandle('duckdb', { create: true });
  return mount.getDirectoryHandle('fs', { create: true });
}

async function remove(root, name) {
  for (let i = 0; ; i++) {
    try {
      return await root.removeEntry(name, { recursive: true });
    } catch (error) {
      if (error.name === 'NotFoundError') return;
      if (i === 20) throw error;
      await new Promise((resolve) => setTimeout(resolve, 50));
    }
  }
}

// A lock survives as long as its tab owns the session. A subsequent import
// may reclaim only private, unlocked directories left after a tab disappeared.
const prefix = 'interlis-explorer-v1-';

async function reserve(root, name) {
  for await (const key of root.keys()) {
    if (!key.startsWith(prefix) || !/^[a-f0-9-]{36}$/.test(key.slice(prefix.length))) continue;
    await navigator.locks.request(key, { ifAvailable: true }, async (lock) => {
      if (lock) await remove(root, key);
    });
  }
  const acquired = Promise.withResolvers();
  const released = Promise.withResolvers();
  const done = navigator.locks.request(name, () => {
    acquired.resolve();
    return released.promise;
  });
  done.catch(acquired.reject);
  await acquired.promise;
  return async () => {
    released.resolve();
    await done;
  };
}

function request(worker, message, signal) {
  signal.throwIfAborted();
  return new Promise((resolve, reject) => {
    const abort = () => reject(signal.reason);
    signal.addEventListener('abort', abort, { once: true });
    worker.onmessage = ({ data }) => {
      signal.removeEventListener('abort', abort);
      if (data.error) {
        const error = new Error(data.error);
        const corrections = [];
        for (const [kind, a, b, replacement] of data.records ?? []) {
          if (kind === 'correction') corrections.push({ title: a, edits: [] });
          if (kind === 'edit' && corrections.length)
            corrections.at(-1).edits.push({ start: Number(a), end: Number(b), replacement });
        }
        if (corrections.length) error.corrections = corrections;
        reject(error);
      } else resolve(data);
    };
    worker.onerror = (event) => {
      signal.removeEventListener('abort', abort);
      reject(new Error(event.message));
    };
    worker.postMessage(message);
  });
}

/** Stateless language services while no transfer plan is open. */
export function languageService() {
  const worker = new Worker('/import-worker.js');
  const life = new AbortController();
  let pending = Promise.resolve();
  return {
    complete(iql, caret) {
      const result = pending.then(() => request(worker, { iql, caret }, life.signal));
      pending = result.catch(() => {});
      return result.then((response) => response.records);
    },
    close() {
      life.abort();
      worker.terminate();
    },
  };
}

async function prepare(worker, file, options) {
  const { client, catalog, signal } = options;
  const { roots, encoding } = await request(worker, { file }, signal);
  if (options.localSources)
    return {
      ...(await request(worker, { sources: options.localSources }, signal)),
      sources: options.localSources,
    };
  const schema = encoding === 'XTF23' ? 'ili2_3' : 'ili2_4';
  const declarations = roots.map(([modelName, modelVersion]) => ({ modelName, modelVersion }));
  const { handle, sources } = await resolveModels(client, catalog, schema, declarations, options);
  try {
    return { ...(await request(worker, { sources }, signal)), sources };
  } finally {
    await client.closeSession(handle);
  }
}

/** Owns an unpublished OPFS database until the entire FULL import succeeds.
 * The caller owns the compiler client and must close the returned session.
 */
export async function importXtf(
  file,
  { signal = new AbortController().signal, progress = () => {}, ...options },
) {
  signal.throwIfAborted();
  const decoder = new Worker('/import-worker.js');
  const name = prefix + crypto.randomUUID();
  const base = 'opfs://' + name + '/';
  let root, db, connection, closing, release;
  const life = new AbortController();
  let pending = Promise.resolve(),
    active;
  const ask = (message) => {
    const result = pending.then(() => request(decoder, message, life.signal));
    pending = result.catch(() => {});
    return result;
  };
  const describe = async (iql, caret) => (await ask({ iql, caret })).records;
  const close = () =>
    (closing ??= (async () => {
      try {
        life.abort();
        decoder.terminate();
        const cursor = active;
        if (cursor) {
          await Promise.allSettled([connection.cancelSent(), cursor]);
        }
        await connection?.close();
      } finally {
        try {
          await db?.terminate();
        } finally {
          if (release) {
            try {
              await remove(root, name);
            } finally {
              await release();
            }
          }
        }
      }
    })());
  try {
    const { schema, sources, resolveRoles } = await prepare(decoder, file, { ...options, signal });
    signal.throwIfAborted();
    options.phase?.('storage');
    root = await directory();
    release = await reserve(root, name);
    signal.throwIfAborted();
    const dir = await root.getDirectoryHandle(name, { create: true });
    await dir.getDirectoryHandle('tmp', { create: true });
    db = new duckdb.AsyncDuckDB(new duckdb.VoidLogger(), new Worker('/duckdb-worker.js'));
    await db.instantiate(location.origin + '/duckdb.wasm');
    await db.open({
      path: base + 'data.db',
      accessMode: duckdb.DuckDBAccessMode.READ_WRITE,
      spill: true,
      temporaryDirectory: base + 'tmp',
    });
    connection = await db.connect();
    const query = async (sql) => {
      if (closing) throw new Error('Session closed');
      const table = await connection.query(sql);
      if (closing) throw new Error('Session closed');
      return table;
    };
    await query("SET memory_limit='128MiB'");
    // Repeated checkpoints rewrite partially filled row groups during bulk load.
    // Bound the OPFS write-ahead log separately from the in-memory budget.
    await query("SET checkpoint_threshold='256MiB'");
    const resolve = schema.pop();
    for (const ddl of schema) await query(ddl);
    const counts = { transfer: 0, basket: 0, object: 0, scalar: 0, reference: 0 };
    for (;;) {
      const { blocks, bytesRead, done } = await request(decoder, {}, signal);
      options.phase?.('writing');
      for (const { name, ipc, count } of blocks) {
        signal.throwIfAborted();
        if (name === 'geometry') {
          await connection.insertArrowFromIPCStream(ipc, { name: 'geometry_batch', create: true });
          await query('INSERT INTO geometry SELECT c0,c1,c2,from_hex(c3)::GEOMETRY,c4 FROM geometry_batch');
          await query('DROP TABLE geometry_batch');
        } else await connection.insertArrowFromIPCStream(ipc, { name, create: false });
        if (Object.hasOwn(counts, name)) counts[name] += count;
      }
      progress({ ...counts }, { bytesRead, total: file.size });
      signal.throwIfAborted();
      if (done) break;
    }
    // Restrict source positions only. Later baskets can contain valid targets.
    options.phase?.('references');
    if (counts.reference) {
      for (let lo = 1; lo <= counts.object; lo += 20000) {
        signal.throwIfAborted();
        await query(
          resolve.replace(
            'WHERE (r.external',
            'WHERE r.source_position BETWEEN ' + lo + ' AND ' + (lo + 19999) + ' AND (r.external',
          ),
        );
      }
    }
    signal.throwIfAborted();
    await query(resolveRoles);
    options.phase?.('checkpoint');
    await query('CHECKPOINT');
    await query('RESET checkpoint_threshold');
    signal.throwIfAborted();
    async function run(text, bindings, onRow) {
      const parameters = Object.entries(bindings).map(([name, binding]) => {
        if (typeof binding === 'string') return [name, 'text', binding];
        if (typeof binding === 'boolean') return [name, 'boolean', String(binding)];
        if (typeof binding === 'bigint' || Number.isSafeInteger(binding))
          return [name, 'decimal', String(binding)];
        if (typeof binding?.type !== 'string' || typeof binding.value !== 'string')
          throw Error('Use a typed string for exact parameter ' + name);
        return [name, binding.type, binding.value];
      });
      const program = programOf((await ask({ iql: text, caret: -1, parameters })).records);
      for (const { key, sql, params, start, end } of program.statements) {
        life.signal.throwIfAborted();
        if (key === 'check') await query('LOAD spatial');
        const statement = await connection.prepare(sql);
        try {
          if (key === 'check') {
            const problem = (await statement.query(...params)).getChildAt(0)?.get(0);
            if (problem != null) throw new Error('SPATIAL [' + start + ', ' + end + ') ' + problem);
          } else {
            const batches = await statement.send(...params);
            return await sample(batches, program, life.signal, onRow);
          }
        } catch (error) {
          const reason = error.message.split('\n')[0];
          if (
            program.decimals.length &&
            /IQL decimal precision|DECIMAL\(38,18\)|Overflow in HUGEINT/.test(reason)
          ) {
            const location =
              program.decimals.find(([start]) => reason.includes('at ' + start)) ?? program.decimals[0];
            throw new Error('PRECISION [' + location.join(', ') + ') ' + reason, { cause: error });
          }
          throw error;
        } finally {
          await statement.close();
        }
      }
    }
    function exclusive(operation) {
      if (active || closing) throw new Error('Session unavailable');
      active = operation().finally(() => {
        active = null;
      });
      return active;
    }
    function execute(text, bindings = {}, onRow) {
      return exclusive(() => run(text, bindings, onRow));
    }
    async function readObject({ id, path }) {
      if (!/^[1-9][0-9]*$/.test(id)) throw Error('Invalid object position');
      const row = (
        await query(`SELECT o.type_name, o.tid, b.bid, o.fields FROM object o
        JOIN basket b ON b.position=o.basket_position WHERE o.position=${id}`)
      ).get(0);
      if (!row) throw Error('Unknown object');
      return (
        await ask({
          object: { type: row.type_name, tid: row.tid, basket: row.bid, fields: row.fields, path },
        })
      ).tree;
    }
    const inspect = (ref) => exclusive(() => readObject(ref));
    return { counts, query, close, sources, complete: describe, execute, inspect };
  } catch (error) {
    await close();
    throw error;
  }
}
