import * as duckdb from '@duckdb/duckdb-wasm';
import { tableFromArrays } from 'apache-arrow';

const rows = 400000;
const budget = 64 * 1024 * 1024;
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function check(ok, message) {
  if (!ok) throw new Error(message);
}

async function run() {
  const origin = await navigator.storage.getDirectory();
  // Physical mount point of opfs:// in the pinned DuckDB-Wasm build.
  const mount = await origin.getDirectoryHandle('duckdb', { create: true });
  const root = await mount.getDirectoryHandle('fs', { create: true });
  const name = 'ap1-' + crypto.randomUUID();
  const dir = await root.getDirectoryHandle(name, { create: true });
  const tmp = await dir.getDirectoryHandle('tmp', { create: true });
  const base = 'opfs://' + name + '/';
  const worker = new Worker('/worker.js');
  const db = new duckdb.AsyncDuckDB(new duckdb.VoidLogger(), worker);
  const stats = { browser: navigator.userAgent, rows, budget };
  const start = performance.now();
  let connection;
  try {
    await db.instantiate(location.origin + '/duckdb.wasm');
    await db.open({
      path: base + 'data.db',
      accessMode: duckdb.DuckDBAccessMode.READ_WRITE,
      spill: true,
      temporaryDirectory: base + 'tmp',
    });
    connection = await db.connect();
    const query = (sql) => connection.query(sql);
    const one = async (sql) => (await query(sql)).get(0);
    stats.version = (await one('SELECT version() AS v')).v;
    await query("SET memory_limit='64MiB'");
    stats.limit = (await one("SELECT current_setting('memory_limit') AS m")).m;
    stats.temp = (await one("SELECT current_setting('temp_directory') AS t")).t;
    check(stats.limit === '64.0 MiB' && stats.temp === base + 'tmp', 'Unexpected DuckDB settings');
    console.log(JSON.stringify(stats));
    await query('CREATE TABLE transfer(singleton BOOLEAN PRIMARY KEY, metadata JSON NOT NULL)');
    await query(`INSERT INTO transfer VALUES (true, '{}')`);
    await connection.insertArrowTable(
      tableFromArrays({ position: BigInt64Array.of(1n, 2n), bid: ['a', 'b'] }),
      { name: 'baskets', create: true },
    );
    await query(`CREATE TABLE basket AS SELECT *, '{}'::JSON AS metadata FROM baskets`);
    await query(`CREATE TABLE object(position BIGINT PRIMARY KEY, basket_position BIGINT,
            type_name VARCHAR, tid VARCHAR, oid VARCHAR, identity JSON, consistency VARCHAR, fields JSON)`);
    await query(`CREATE TABLE scalar(source_position BIGINT, value_path VARCHAR, text_value VARCHAR,
            integer_value BIGINT, number_text VARCHAR, boolean_value BOOLEAN, date_value DATE,
            decimal_value DECIMAL(38,18), number_plain VARCHAR, time_value TIME, datetime_value TIMESTAMP)`);
    await query(`CREATE TABLE reference(source_position BIGINT, position INTEGER, slot VARCHAR, value JSON,
            target_key VARCHAR, stable BOOLEAN, target_basket VARCHAR, external BOOLEAN, target_position BIGINT,
            value_path VARCHAR, PRIMARY KEY(source_position,position))`);
    for (let lo = 0; lo < rows; lo += 20000) {
      const range = 'range(' + lo + ',' + (lo + 20000) + ') t(i)';
      await query(`INSERT INTO object SELECT i,1+i%2,'Item','t'||i,NULL,'{}','COMPLETE',
                json_object('text', sha256(i::VARCHAR)||sha256((i+1)::VARCHAR)) FROM ${range}`);
      await query(`INSERT INTO scalar(source_position,value_path,text_value,integer_value)
                SELECT i,'/code',sha256(i::VARCHAR),i FROM ${range}`);
      await query(`INSERT INTO reference SELECT i,1,'parent','{}','t'||(i+2),false,NULL,false,NULL,'/parent'
                FROM ${range}`);
    }
    await query('CHECKPOINT');
    const file = await dir.getFileHandle('data.db');
    stats.bytes = (await file.getFile()).size;
    check(stats.bytes > budget, 'Database too small: ' + stats.bytes);
    console.log('Checkpoint ' + stats.bytes);
    // Use the production join with bounded source ranges, retaining all candidate targets.
    for (let lo = 0; lo < rows; lo += 20000) {
      await query(
        resolveSql.replace(
          'WHERE (r.external',
          'WHERE r.source_position >= ' +
            lo +
            ' AND r.source_position < ' +
            (lo + 20000) +
            ' AND (r.external',
        ),
      );
    }
    const result = await one(`SELECT count(*) AS n, count(target_position) AS hits,
            count(*) FILTER (WHERE target_position IS DISTINCT FROM
                CASE WHEN source_position+2 < ${rows} THEN source_position+2 END) AS wrong FROM reference`);
    stats.hits = Number(result.hits);
    check(
      Number(result.n) === rows && stats.hits === rows - 2 && Number(result.wrong) === 0,
      'Wrong reference targets',
    );
    const groups = await query(`SELECT bid,count(*) AS n,sum(s.integer_value) AS total
            FROM basket b JOIN object o ON b.position=o.basket_position
            JOIN scalar s ON o.position=s.source_position GROUP BY bid ORDER BY bid`);
    check(
      groups.numRows === 2 &&
        [0, 1].every(
          (i) =>
            groups.get(i).bid === 'ab'[i] &&
            Number(groups.get(i).n) === rows / 2 &&
            Number(groups.get(i).total) === (rows / 2) * (rows / 2 - 1 + i),
        ),
      'Wrong groups',
    );
    console.log('Verified joins');
    let done = false;
    const watch = (async () => {
      while (!done) {
        for await (const [key, handle] of tmp.entries()) {
          if (handle.kind !== 'file' || key.endsWith('_owner')) continue;
          try {
            const size = (await handle.getFile()).size;
            if (size > (stats.spillBytes || 0)) {
              stats.spillBytes = size;
              stats.spillFile = key;
            }
          } catch (e) {
            if (e.name !== 'NotFoundError') throw e;
          }
        }
        await delay(10);
      }
    })();
    try {
      const sorted = await one(`SELECT sum(i) AS total FROM
                (SELECT i FROM range(1600000) t(i) ORDER BY sha256(i::VARCHAR) OFFSET 1)`);
      const first = await one(`SELECT i FROM range(1600000) t(i) ORDER BY sha256(i::VARCHAR) LIMIT 1`);
      check(Number(sorted.total) + Number(first.i) === 1599999 * 800000, 'Wrong external sort');
    } finally {
      done = true;
      await watch;
    }
    check(stats.spillFile && stats.spillBytes > 0, 'No OPFS spill observed');
    stats.ms = Math.round(performance.now() - start);
    return stats;
  } finally {
    try {
      await connection?.close();
    } finally {
      await db.terminate();
      for (let i = 0; ; i++) {
        try {
          await root.removeEntry(name, { recursive: true });
          break;
        } catch (error) {
          if (i === 20) throw error;
          await delay(50);
        }
      }
    }
  }
}

run().then(
  (data) => report(data),
  (error) => report({ error: String(error), stack: error.stack }),
);
function report(data) {
  document.body.textContent = JSON.stringify(data);
  fetch('/result', { method: 'POST', body: JSON.stringify(data) });
}
// StoreProjection.RESOLVE_REFERENCES, with only the source range restricted above.
const resolveSql = `
UPDATE reference SET target_position = resolved.target_position
FROM (
    SELECT r.source_position, r.position, min(t.position) AS target_position
    FROM reference r
    JOIN object s ON s.position = r.source_position
    JOIN (
        SELECT position, basket_position, true AS stable, oid AS object_key FROM object WHERE oid IS NOT NULL
        UNION ALL
        SELECT position, basket_position, false AS stable, tid AS object_key FROM object WHERE tid IS NOT NULL
    ) t ON r.stable = t.stable AND r.target_key = t.object_key
    JOIN basket b ON b.position = t.basket_position
    WHERE (r.external OR t.basket_position = s.basket_position)
      AND (r.target_basket IS NULL OR r.target_basket = b.bid)
    GROUP BY r.source_position, r.position
    HAVING count(*) = 1
) resolved
WHERE reference.source_position = resolved.source_position AND reference.position = resolved.position
`;
