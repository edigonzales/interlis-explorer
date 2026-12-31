import { renderHelp, shellCommands } from './help.js';
import { EditorView, keymap, Decoration } from '@codemirror/view';
import { Prec, StateEffect, StateField } from '@codemirror/state';
import {
  autocompletion,
  acceptCompletion,
  closeCompletion,
  completionStatus,
  moveCompletionSelection,
} from '@codemirror/autocomplete';
import { CompilerClient } from '/compiler-client.js';
import { importXtf, languageService } from '../session.js';
import { examples } from './datasets.js';

const $ = (id) => document.getElementById(id);
const log = $('grid');
const history = [],
  results = new Map();
let session,
  task,
  language,
  index = 0,
  serial = 0;
const service = () => session ?? (language ??= languageService());
const highlight = StateEffect.define();
const marks = StateField.define({
  create: () => Decoration.none,
  update(value, tr) {
    for (const effect of tr.effects) if (effect.is(highlight)) return effect.value;
    // Keep unchanged tokens coloured while the worker scans the new document.
    if (!tr.docChanged) return value;
    if (!tr.newDoc.length || tr.newDoc.length > 64000) return Decoration.none;
    return value.map(tr.changes);
  },
  provide: (field) => EditorView.decorations.from(field),
});
let timer;
const colorInput = EditorView.updateListener.of((update) => {
  if (!update.docChanged) return;
  finishIntro();
  clearTimeout(timer);
  const doc = update.state.doc;
  if (!doc.length || doc.length > 64000) return;
  timer = setTimeout(async () => {
    const tokens = await service()
      .complete(doc.toString(), -2)
      .catch(() => []);
    if (editor.state.doc !== doc || !tokens.length) return;
    const spans = tokens
      .slice(1)
      .map(([kind, start, end]) => Decoration.mark({ class: kind.toLowerCase() }).range(+start, +end));
    editor.dispatch({ effects: highlight.of(Decoration.set(spans)) });
  }, 60);
});
// Keep .help first when the user types just a dot.
const commands = ['.help', ...shellCommands.map(([usage]) => usage.split(' ')[0]).filter((name) => name !== '.help')];

function node(tag, text = '', cls = '') {
  const el = document.createElement(tag);
  el.textContent = text;
  el.className = cls;
  return el;
}
function line(text, cls) {
  log.append(node('pre', text, cls));
}
function welcome() {
  line('INTERLIS Explorer | IQL');
  const { version, sha, dirty } = EXPLORER_VERSION;
  const banner = node('pre', 'Version ' + version, 'dim');
  if (sha) {
    const link = node('a', sha.slice(0, 8), 'commit');
    link.href = 'https://github.com/edigonzales/interlis-explorer/commit/' + sha;
    link.target = '_blank';
    link.rel = 'noopener noreferrer';
    link.title = 'Commit auf GitHub in neuem Tab öffnen';
    banner.append(' (', link, dirty ? '-dirty)' : ')');
  }
  log.append(banner);
  const hint = node('pre', 'XTF importieren oder ein Beispiel wählen.  ', 'dim');
  hint.append(node('span', '.help', 'keyword'), ' für Hilfe.');
  log.append(hint);
}
function startIntro() {
  const intro = log.querySelector('.intro');
  const numbers = [4, 8, 15, 16, 23, 42];
  let count = 0;
  // A slow font request must not hold up the welcome text.
  let timeout = setTimeout(finish, 1000);
  function finish() {
    if (!intro.isConnected) return;
    clearTimeout(timeout);
    intro.remove();
    welcome();
  }
  function advance() {
    // Reset and import replace the log, even while the font is loading.
    if (!intro.isConnected) return;
    if (count < numbers.length) {
      intro.append((count ? ' ' : '') + numbers[count++]);
      timeout = setTimeout(advance, 300);
    } else {
      intro.append('\nready');
      timeout = setTimeout(finish, 600);
    }
  }
  document.fonts.load('1em DotMatrix').then((faces) => {
    clearTimeout(timeout);
    if (faces.length) advance();
    else finish();
  }, finish);
  return finish;
}
function echo(text) {
  const pre = node('pre');
  pre.append(node('b', 'iql'), ' ❯ ');
  const op = text.split(/\s/, 1)[0];
  if (commands.includes(op)) pre.append(node('span', op, 'keyword'), text.slice(op.length));
  else pre.append(text);
  if (!text.startsWith('.'))
    service()
      .complete(text, -2)
      .then((tokens) => {
        if (!pre.isConnected) return;
        pre.replaceChildren(node('b', 'iql'), ' ❯ ');
        let offset = 0;
        for (const [kind, start, end] of tokens.slice(1)) {
          pre.append(text.slice(offset, +start), node('span', text.slice(+start, +end), kind.toLowerCase()));
          offset = +end;
        }
        pre.append(text.slice(offset));
      })
      .catch(() => {});
  log.append(pre);
  history.push(text);
  index = history.length;
}

async function complete(context) {
  const text = context.state.doc.toString();
  if (task || !text || text.length > 64000) return null;
  if (commands.includes(text)) return null;
  if (/^\.\w*$/.test(text)) return { from: 0, options: commands.map((label) => ({ label })) };
  if (text.startsWith('.')) return null;
  const current = service();
  const items = await current.complete(text, context.pos).catch(() => []);
  if (!items.length || current !== (session ?? language) || context.aborted) return null;
  return {
    from: +items[0][2],
    to: +items[0][3],
    filter: false,
    options: items.map(([label, detail, start, end]) => ({
      label,
      detail,
      apply(view) {
        replace(view, +start, +end, label);
      },
    })),
  };
}
function replace(view, from, to, insert) {
  view.dispatch({ changes: { from, to, insert }, selection: { anchor: from + insert.length } });
}
function recall(step) {
  return (view) => {
    if (completionStatus(view) === 'active') return moveCompletionSelection(step > 0)(view);
    if (
      view.state.doc.lines > 1 &&
      view.state.selection.main.head !== (step < 0 ? 0 : view.state.doc.length)
    ) {
      const pos = view.moveVertically(view.state.selection.main, step > 0);
      view.dispatch({ selection: pos });
      return true;
    }
    index = Math.max(0, Math.min(history.length, index + step));
    replace(view, 0, view.state.doc.length, history[index] ?? '');
    return true;
  };
}
function enter(view) {
  const text = view.state.doc.toString().trim();
  if (!commands.includes(text) && !text.endsWith(';') && acceptCompletion(view)) return true;
  closeCompletion(view);
  if (!text) return true;
  const doc = view.state.doc;
  function submit(done) {
    if (doc !== view.state.doc || task) return;
    if (!done) return view.dispatch(view.state.replaceSelection('\n'));
    replace(view, 0, view.state.doc.length, '');
    command(text);
  }
  if (text.startsWith('.')) submit(true);
  else {
    $('prompt').setAttribute('aria-busy', 'true');
    service()
      .complete(text, -2)
      .then((tokens) => submit(tokens[0][0] === 'true'))
      .catch((error) => {
        if (error.name !== 'AbortError') line(error.message, 'error');
      })
      .finally(() => $('prompt').removeAttribute('aria-busy'));
  }
  return true;
}
const editor = new EditorView({
  parent: $('editor'),
  extensions: [
    marks,
    colorInput,
    EditorView.lineWrapping,
    EditorView.contentAttributes.of({ 'aria-label': 'IQL' }),
    autocompletion({
      override: [complete],
      activateOnTyping: true,
      activateOnTypingDelay: 90,
      interactionDelay: 0,
      defaultKeymap: false,
    }),
    Prec.highest(
      keymap.of([
        { key: 'Enter', run: enter },
        { key: 'Tab', run: acceptCompletion },
        { key: 'Escape', run: closeCompletion },
        { key: 'ArrowUp', run: recall(-1) },
        { key: 'ArrowDown', run: recall(1) },
      ]),
    ),
  ],
});
function focus() {
  editor.focus();
  $('prompt').scrollIntoView({ block: 'nearest' });
}
function display(cell) {
  if (cell.state !== 'VALUE') return cell.value == null ? cell.state : cell.state + ' (' + cell.value + ')';
  if (cell.value instanceof Uint8Array && cell.value.byteLength >= 5) {
    const bytes = cell.value;
    const kind =
      new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength).getUint32(1, bytes[0] === 1) % 1000;
    return (
      (['', 'POINT', 'LINESTRING', 'POLYGON', 'MULTIPOINT', 'MULTILINESTRING', 'MULTIPOLYGON'][kind] ||
        'GEOMETRY') + ' (…)'
    );
  }
  return String(cell.value);
}
function render({ labels, count, rows }) {
  const id = ++serial;
  const refs = new Map();
  results.set(id, refs);
  const box = node('div', '', 'result'),
    table = node('table');
  const head = table.createTHead().insertRow();
  head.append(node('th', '#'));
  for (const { name, type } of labels) {
    const th = node('th', name);
    th.append(node('small', type));
    head.append(th);
  }
  const body = table.createTBody();
  for (const row of rows) {
    if (count > 20 && row.number === count - 9) {
      const gap = body.insertRow().insertCell();
      gap.colSpan = labels.length + 1;
      gap.className = 'dim';
      gap.textContent = '⋮  ' + (count - 20).toLocaleString('de-CH') + ' weitere Zeilen';
    }
    const tr = body.insertRow(),
      th = node('th');
    tr.append(th);
    refs.set(row.number, row.source);
    if (row.source) {
      const button = node('button', row.number);
      button.title = '.inspect ' + id + ':' + row.number;
      button.onclick = () => command(button.title);
      th.append(button);
    } else th.textContent = row.number;
    for (const cell of row.values) {
      const td = tr.insertCell();
      td.title = td.textContent = display(cell);
    }
  }
  box.append(table);
  log.append(box);
  line('Ergebnis ' + id + ' | ' + count.toLocaleString('de-CH') + (count === 1 ? ' Zeile' : ' Zeilen'), 'dim');
}

function model(name) {
  const models = new Map();
  for (const source of session.sources.values()) {
    for (const match of source.replace(/!![^\n]*|\/\*[\s\S]*?\*\//g, '').matchAll(/\bMODEL\s+(\w+)/gi))
      models.set(match[1], source);
  }
  if (!name) return line([...models.keys()].join('\n'));
  if (!models.has(name)) throw Error('Unbekanntes Modell. .model zeigt alle Namen.');
  line(models.get(name));
}

async function inspect(arg, signal) {
  const match = /^(?:(\d+):)?(\d+)$/.exec(arg);
  if (!match) throw Error('Beispiel: .inspect 1 oder .inspect 2:1');
  const id = +(match[1] ?? serial),
    number = +match[2];
  const ref = results.get(id)?.get(number);
  if (!ref) {
    const visible = results.get(id)?.has(number);
    throw Error(
      visible ? 'Kein eindeutiges Quellobjekt.' : 'Zeile nicht angezeigt. Bitte die Abfrage eingrenzen.',
    );
  }
  const tree = await session.inspect(ref);
  signal.throwIfAborted();
  line(tree);
}

async function busy(work) {
  if (task) return;
  $('examples').open = false;
  const controller = (task = new AbortController());
  $('prompt').hidden = $('pick').disabled = $('reset').disabled = true;
  $('cancel').hidden = false;
  try {
    await work(controller.signal);
  } catch (error) {
    if (!controller.signal.aborted) line(error.message, 'error');
    else {
      await reset();
      line('Sitzung abgebrochen.', 'dim');
    }
  } finally {
    task = null;
    $('status').textContent = '';
    $('cancel').hidden = true;
    $('prompt').hidden = $('pick').disabled = $('reset').disabled = false;
    focus();
  }
}
async function reset() {
  language?.close();
  language = null;
  const old = session;
  session = null;
  results.clear();
  history.length = serial = index = 0;
  log.replaceChildren();
  replace(editor, 0, editor.state.doc.length, '');
  welcome();
  await old?.close();
}
function command(text) {
  if (task) return;
  echo(text);
  const [op, arg] = text.split(/\s+/);
  if (op === '.help') {
    $('examples').open = false;
    const help = renderHelp();
    log.append(help);
    editor.focus();
    // Let the editor finish scrolling to the cleared prompt first.
    requestAnimationFrame(() => {
      if (help.isConnected && !editor.state.doc.length) help.scrollIntoView({ block: 'start' });
    });
    return;
  }
  if (op === '.open') return $('file').click();
  if (op === '.datasets') {
    $('examples').open = true;
    $('menu').firstElementChild.focus();
    return;
  }
  return busy(async (signal) => {
    switch (op) {
      case '.reset':
        return reset();
      case '.history':
        return line(history.slice(0, -1).join('\n'));
      case '.clear':
        log.replaceChildren();
        results.clear();
        serial = 0;
        return;
    }
    if (!session) throw Error('Zuerst eine XTF-Datei oder ein Beispiel laden.');
    if (op === '.model') return model(arg);
    if (op === '.inspect') return inspect(arg, signal);
    if (op.startsWith('.')) throw Error('Unbekannter Befehl. Siehe .help');
    $('status').textContent = 'Abfrage läuft …';
    const result = await session.execute(text);
    signal.throwIfAborted();
    render(result);
  });
}
async function resource(path, signal) {
  const response = await fetch(path, { signal });
  if (!response.ok) throw Error(path + ' · ' + response.status);
  return response;
}
function load(file, example) {
  $('examples').open = false;
  return busy(async (signal) => {
    await reset();
    let client;
    try {
      const options = {
        signal,
        phase(step) {
          const message = {
            storage: 'Datenbank wird geöffnet …',
            references: 'Referenzen werden aufgelöst …',
            checkpoint: 'Import wird abgeschlossen …',
          }[step];
          if (message) $('status').textContent = message;
        },
        progress(counts, { bytesRead, total }) {
          $('status').textContent =
            Math.floor((bytesRead * 100) / total) + ' % · ' + counts.object + ' Objekte';
        },
      };
      $('status').textContent = 'Modelle werden geladen …';
      if (example) {
        const name = example[0],
          path = '/examples/' + name;
        options.localSources = new Map([
          ['memory:/' + name + '.ili', await (await resource(path + '.ili', signal)).text()],
        ]);
        file = await (await resource(path + '.xtf', signal)).blob();
      } else {
        options.refreshCatalog = async () => (await resource('/catalog.json', signal)).json();
        options.catalog = await options.refreshCatalog();
        client = options.client = new CompilerClient();
      }
      session = await importXtf(file, options);
      signal.throwIfAborted();
      line(
        (example ? example[1] + ' · Beispieldaten' : file.name) + ' · ' + session.counts.object + ' Objekte',
        'dim',
      );
      for (const [question, query] of example?.[2] ?? []) {
        line('!! ' + question, 'dim');
        echo(query + ';');
        const result = await session.execute(query);
        signal.throwIfAborted();
        render(result);
      }
    } finally {
      await client?.dispose();
    }
  });
}

for (const item of examples) {
  const button = node('button', item[1]);
  button.onclick = () => load(null, item);
  $('menu').append(button);
}
$('file').onchange = (event) => {
  const file = event.target.files[0];
  event.target.value = '';
  if (file) load(file);
};
$('pick').onclick = () => $('file').click();
$('reset').onclick = () => command('.reset');
$('cancel').onclick = () => {
  task?.abort();
  session?.close();
};
$('theme').onclick = () => {
  document.documentElement.classList.toggle('dark');
};
document.addEventListener('click', (e) => {
  if (!$('examples').contains(e.target)) $('examples').open = false;
});
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') $('examples').open = false;
});
window.addEventListener('pagehide', () => {
  task?.abort();
  language?.close();
  session?.close();
});
const finishIntro = startIntro();
focus();
