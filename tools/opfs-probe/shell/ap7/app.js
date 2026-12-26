import { EditorView, basicSetup } from 'codemirror';
import { keymap } from '@codemirror/view';
import { Prec } from '@codemirror/state';
import { autocompletion, closeCompletion, startCompletion } from '@codemirror/autocomplete';
import { sql } from '@codemirror/lang-sql';
import { CompilerClient } from '/compiler-client.js';
import { importXtf } from '../../session.js';

const $ = id => document.getElementById(id);
const number = n => n.toLocaleString('de-CH');
const names = ['transfer', 'basket', 'object', 'scalar', 'reference'];
const initial = 'SELECT position, type_name, tid, basket_position\nFROM object\nORDER BY position;';
const pageSize = 50;
let session, controller, running = false, result, offset = 0;

function element(tag, text, className) {
  const node = document.createElement(tag);
  node.textContent = text;
  if (className) node.className = className;
  return node;
}

const worker = new Worker('/completion.js');
let pending, serial = 0;
worker.onmessage = ({ data }) => {
  if (data.error) return completionError();
  if (pending?.id !== data.id) return;
  pending.resolve(data.items);
  pending = null;
};
function completionError() {
  pending?.resolve([]);
  pending = null;
  $('suggest').disabled = true;
  $('suggest').textContent = 'Vorschläge nicht verfügbar';
}
worker.onerror = completionError;

async function complete(context) {
  if (!context.explicit && !context.matchBefore(/[\w.]+$/)) return null;
  if ($('suggest').disabled || context.state.doc.length > 64000) return null;
  pending?.resolve([]);
  const items = await new Promise(resolve => {
    pending = { id: ++serial, resolve };
    worker.postMessage({ id: serial, text: context.state.doc.toString(), pos: context.pos });
  });
  if (context.aborted || !items.length) return null;
  return {
    from: Number(items[0][2]), to: Number(items[0][3]), filter: false,
    options: items.map(([label, detail]) => ({ label, detail })),
  };
}

const editor = new EditorView({
  parent: $('editor'), doc: initial,
  extensions: [
    Prec.highest(keymap.of([{ key: 'Mod-Enter', run() { execute(); return true; } }])),
    autocompletion({ override: [complete], activateOnTypingDelay: 130 }),
    basicSetup, sql(), EditorView.contentAttributes.of({ 'aria-label': 'SQL-Editor' }),
  ],
});
if (/Mac/.test(navigator.platform)) $('mod').textContent = '⌘';
$('suggest').onclick = () => { editor.focus(); startCompletion(editor); };

function setSql(text) {
  editor.dispatch({ changes: { from: 0, to: editor.state.doc.length, insert: text } });
  editor.focus();
}

function schema(columns = []) {
  $('tables').replaceChildren();
  for (const name of names) {
    if (!session) {
      const button = element('button', name);
      button.onclick = () => setSql('SELECT * FROM ' + name + ';');
      $('tables').append(button);
      continue;
    }
    const group = element('details', '');
    const title = element('summary', name);
    title.append(element('span', number(session.counts[name])));
    group.append(title);
    const preview = element('button', '↗ Tabelle abfragen');
    preview.onclick = () => {
      if (running) return;
      setSql('SELECT * FROM ' + name + ';');
      execute();
    };
    group.append(preview);
    for (const column of columns.filter(c => c.table_name === name)) {
      const button = element('button', '  ' + column.column_name);
      button.title = column.data_type;
      button.onclick = () => {
        editor.dispatch(editor.state.replaceSelection(column.column_name));
        editor.focus();
      };
      group.append(button);
    }
    $('tables').append(group);
  }
}

function controls() {
  $('pick').disabled = $('demo').disabled = Boolean(controller) || running;
  $('run').disabled = !session || running;
  $('close').disabled = running;
  $('source').hidden = !controller && !session;
  document.querySelector('progress').hidden = !controller;
  $('state').textContent = controller ? 'Import läuft' : session ? 'Sitzung aktiv' : 'Keine Sitzung';
  $('state').classList.toggle('live', Boolean(session));
}

function clear() {
  result = null;
  offset = 0;
  $('pages').textContent = $('summary').textContent = '';
  $('prev').disabled = $('next').disabled = true;
  $('grid').replaceChildren();
}

function empty() {
  clear();
  const hint = element('div', '', 'empty');
  hint.append(element('strong', 'Noch keine Daten geladen'),
    element('span', 'Öffne eine XTF-Datei oder lade das Beispiel für deine erste Abfrage.'));
  $('grid').append(hint);
}

function render() {
  const table = document.createElement('table');
  const labels = table.createTHead().insertRow();
  const columns = result.schema.fields.map((field, i) => {
    labels.append(element('th', field.name));
    return result.getChildAt(i);
  });
  const body = table.createTBody();
  const total = Math.min(result.numRows, 1000);
  const end = Math.min(total, offset + pageSize);
  for (let i = offset; i < end; i++) {
    const row = body.insertRow();
    for (const column of columns) {
      const value = column.get(i);
      const cell = element('td', value ?? 'NULL', value == null ? 'null' : '');
      if (value?.length > 48) cell.title = value;
      row.append(cell);
    }
  }
  $('grid').replaceChildren(table);
  $('grid').scrollTo(0, 0);
  $('pages').textContent = total ? (offset + 1) + '–' + end + ' von ' + number(total) : 'Keine Treffer';
  $('prev').disabled = offset === 0;
  $('next').disabled = end === total;
}
$('prev').onclick = () => { offset -= pageSize; render(); };
$('next').onclick = () => { offset += pageSize; render(); };

async function execute() {
  if (!session || running) return;
  closeCompletion(editor);
  const text = editor.state.doc.toString().trim();
  clear();
  running = true;
  controls();
  $('summary').textContent = 'Abfrage läuft …';
  const start = performance.now();
  try {
    // query() parses one SELECT. Cast in DuckDB so Arrow never rounds DECIMAL or BIGINT.
    const literal = "'" + text.replaceAll("'", "''") + "'";
    result = await session.query('SELECT COLUMNS(*)::VARCHAR FROM query(' + literal + ') LIMIT 1001');
    const elapsed = Math.round(performance.now() - start);
    $('summary').textContent = (result.numRows > 1000 ? 'Auf 1’000 Zeilen begrenzt' :
      number(result.numRows) + (result.numRows === 1 ? ' Zeile' : ' Zeilen')) + ' · ' + elapsed + ' ms';
    render();
  } catch (error) {
    $('summary').textContent = 'Abfrage fehlgeschlagen';
    $('grid').replaceChildren(element('pre', error.message, 'error'));
  } finally {
    running = false;
    controls();
  }
}
$('run').onclick = execute;

async function release() {
  const old = session;
  session = null;
  worker.postMessage({ functions: '' });
  empty();
  schema();
  await old?.close();
}

async function resource(url, signal) {
  const response = await fetch(url, { signal, cache: 'no-cache' });
  if (!response.ok) throw new Error(url + ' · HTTP ' + response.status);
  return response;
}

async function load(file) {
  if (controller || running) return;
  const progress = document.querySelector('progress');
  progress.removeAttribute('value');
  $('close').textContent = 'Abbrechen';
  controller = new AbortController();
  const { signal } = controller;
  controls();
  $('filename').textContent = file?.name ?? 'relations-demo.xtf';
  let writing;
  const status = text => {
    clearTimeout(writing);
    $('status').textContent = signal.aborted ? 'Import wird abgebrochen …' : text;
  };
  signal.addEventListener('abort', () => status(''), { once: true });
  status('Modelle werden geladen …');
  let client;
  try {
    await release();
    const options = {
      signal,
      phase(step) {
        if (step === 'writing') {
          writing = setTimeout(() => {
            const percent = Math.floor(progress.position * 100);
            status((percent < 0 ? '' : percent + ' % gelesen · ') + 'DuckDB schreibt Daten …');
          }, 2000);
          return;
        }
        progress.removeAttribute('value');
        status({
          storage: 'Datenbank wird geöffnet …',
          references: 'Referenzen werden aufgelöst …',
          checkpoint: 'Datenbank wird abgeschlossen …',
        }[step]);
      },
      progress(counts, { bytesRead, total }) {
        progress.max = total;
        progress.value = bytesRead;
        status(Math.floor(bytesRead * 100 / total) + ' % gelesen · ' + number(counts.object) + ' Objekte');
      },
    };
    if (!file) {
      const model = await (await resource('/RelationsDemo.ili', signal)).text();
      options.localSources = new Map([['memory:/RelationsDemo.ili', model]]);
      file = await (await resource('/relations-demo.xtf', signal)).blob();
    } else {
      options.refreshCatalog = async () => (await resource('/catalog.json', signal)).json();
      options.catalog = await options.refreshCatalog();
      client = options.client = new CompilerClient();
    }
    const db = await importXtf(file, options);
    try {
      const columns = await db.query('SELECT table_name, column_name, data_type FROM information_schema.columns ORDER BY ordinal_position');
      const functions = await db.query("SELECT DISTINCT function_name FROM duckdb_functions() WHERE function_type IN ('scalar','aggregate') ORDER BY 1");
      signal.throwIfAborted();
      worker.postMessage({ functions: functions.getChildAt(0).toArray().join('\n') });
      session = db;
      schema(columns.toArray());
      status(number(db.counts.object) + ' Objekte · ' + number(db.counts.basket) + (db.counts.basket === 1 ? ' Basket' : ' Baskets'));
    } catch (error) {
      await db.close();
      session = null;
      throw error;
    }
  } catch (error) {
    if (!signal.aborted) $('grid').replaceChildren(element('pre', 'Import fehlgeschlagen\n' + error.message, 'error'));
  } finally {
    clearTimeout(writing);
    await client?.dispose();
    controller = null;
    $('close').textContent = 'Sitzung schliessen';
    controls();
  }
  if (session && editor.state.doc.toString() === initial) await execute();
  else if (session) $('grid').replaceChildren(element('div', 'Import abgeschlossen. Abfrage ausführen, um Ergebnisse zu sehen.', 'empty'));
}
$('pick').onclick = () => $('file').click();
$('file').onchange = event => {
  const file = event.target.files[0];
  event.target.value = '';
  if (file) load(file);
};
$('demo').onclick = () => load();
$('close').onclick = async () => {
  if (controller) return controller.abort();
  running = true;
  controls();
  try {
    await release();
  } catch (error) {
    $('grid').replaceChildren(element('pre', error.message, 'error'));
  } finally {
    running = false;
    controls();
  }
};
window.addEventListener('pagehide', event => {
  if (!event.persisted) {
    controller?.abort();
    session?.close();
    worker.terminate();
  }
});
empty();
schema();
controls();
