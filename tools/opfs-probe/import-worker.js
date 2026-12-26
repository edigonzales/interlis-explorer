import { objectTree } from './shell/tree.js';
import { Table, Utf8, vectorFromArray, tableToIPC } from 'apache-arrow';
import { fileSource, xtfParser } from '../../../interlis-web/interlis-wasm-teavm/src/xtf/xml.js';

self.xtfParser = xtfParser;
importScripts('/runtime.js');
const ready = self.TeaVM.wasmGC.load('/xtf.wasm');

// The JVM defines column order. Explicit UTF-8 also represents all-null columns
// without type inference. DuckDB casts at the physical table boundary.
const sink = {
  reset() {
    this.tables = new Map();
    this.rows = this.bytes = 0;
  },
  push([name, ...cells]) {
    if (!this.tables.has(name))
      this.tables.set(
        name,
        cells.map(() => []),
      );
    const columns = this.tables.get(name);
    cells.forEach((value, i) => {
      columns[i].push(value ?? null);
      this.bytes += 4 + 3 * (value?.length ?? 0);
    });
    this.rows++;
  },
  get full() {
    return this.rows >= 4096 || this.bytes >= 2 * 1024 * 1024;
  },
};

let bytesRead = 0;
self.onmessage = async ({ data }) => {
  try {
    const { exports: api } = await ready;
    if (data.object) return postMessage({ tree: objectTree(data.object) });
    if (data.iql !== undefined) {
      const records = [];
      const error = api.iql(data.iql, data.caret, records, data.parameters ?? []);
      return postMessage({ records, error });
    }
    if (data.file) {
      const roots = [];
      const source = fileSource(data.file);
      const encoding = api.inspectFile(
        {
          read(offset, length) {
            const bytes = source.read(offset, length);
            if (bytes) bytesRead = Math.max(bytesRead, offset + bytes.length);
            return bytes;
          },
        },
        roots,
      );
      if (!['XTF23', 'XTF24'].includes(encoding)) throw new Error(encoding);
      return postMessage({ encoding, roots });
    }
    if (data.sources) {
      for (const [id, text] of data.sources) api.addModel(id, text);
      const schema = [];
      const status = api.prepareImport(sink, schema);
      if (status !== 'READY') throw new Error(status);
      return postMessage({ schema: schema[0], resolveRoles: api.resolveRoles() });
    }
    sink.reset();
    const status = api.pump(sink);
    if (status !== 'EOF' && status !== 'MORE') throw new Error(status);
    const blocks = [];
    for (const [name, columns] of sink.tables) {
      const vectors = columns.map((values, i) => ['c' + i, vectorFromArray(values, new Utf8())]);
      const ipc = tableToIPC(new Table(Object.fromEntries(vectors)), 'stream');
      blocks.push({ name, ipc, count: columns[0].length });
    }
    sink.reset();
    if (status === 'EOF') api.finishImport();
    postMessage(
      { blocks, bytesRead, done: status === 'EOF' },
      blocks.map(({ ipc }) => ipc.buffer),
    );
  } catch (error) {
    postMessage({ error: String(error) });
  }
};
