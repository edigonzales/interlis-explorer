// Keep exactly the visible rows. Ordinals refer to the original cursor.
export async function sample(batches, program, signal, onRow) {
  const first = [],
    tail = [];
  let count = 0;
  await batches.open();
  const fields = batches.schema.fields;
  const columns = program.columns.length || fields.length;
  const labels = fields.slice(0, columns).map((field, i) => ({
    name: field.name,
    type: program.columns[i]?.kind ?? String(field.type),
  }));
  for await (const batch of batches) {
    signal.throwIfAborted();
    const vectors = fields.map((_, i) => batch.getChildAt(i));
    // Rows between the global head and this batch's tail can never be visible.
    const head = Math.min(batch.numRows, Math.max(0, 10 - count));
    const skip = onRow ? 0 : Math.max(0, batch.numRows - head - 10);
    for (let i = 0; i < batch.numRows; i++) {
      if (i === head) {
        i += skip;
        count += skip;
      }
      const read = (index) => vectors[index - 1]?.get(i);
      const origin = (source) => {
        if (!source) return null;
        const [position, path, fixed] = source;
        const id = read(position);
        const value = +path ? read(path) : fixed;
        return id == null || value == null ? null : { id: String(id), path: value };
      };
      const row = {
        number: ++count,
        source: origin(program.row),
        values: labels.map((_, j) => {
          const meta = program.columns[j];
          let value = read(j + 1);
          const type = fields[j].type;
          const scale = type.scale;
          if (typeof value === 'number' && meta?.kind === 'DATE') {
            value = new Date(value).toISOString().slice(0, 10);
          } else if (typeof value === 'number' && meta?.kind === 'DATETIME') {
            const raw = vectors[j].data[0].values[i];
            const places = type.unit * 3;
            const ticks = BigInt(raw),
              unit = 10n ** BigInt(places);
            const fraction = ((ticks % unit) + unit) % unit;
            // QueryCursor.getString uses JDBC Timestamp spelling, including .0 for whole seconds.
            const stamp = new Date(Number((ticks - fraction) / unit) * 1000).toISOString();
            value =
              stamp.slice(0, 19).replace('T', ' ') +
              '.' +
              (String(fraction).padStart(places, '0').replace(/0+$/, '') || '0');
          } else if (meta?.kind === 'TIME' && ['number', 'bigint'].includes(typeof value)) {
            const places = type.unit * 3;
            const ticks = BigInt(value),
              unit = 10n ** BigInt(places);
            const fraction = ticks % unit;
            // JDBC TIME follows LocalTime: omit zero seconds and use groups of three fractional digits.
            const clock = new Date(Number(ticks / unit) * 1000).toISOString().slice(11, 19);
            const digits = String(fraction).padStart(places, '0').replace(/0+$/, '');
            value = digits
              ? clock + '.' + digits.padEnd(Math.ceil(digits.length / 3) * 3, '0')
              : clock.replace(/:00$/, '');
          }
          if (value != null && scale > 0) {
            const digits = String(value)
              .replace(/^-/, '')
              .padStart(scale + 1, '0');
            value =
              (String(value).startsWith('-') ? '-' : '') +
              digits.slice(0, -scale) +
              ('.' + digits.slice(-scale)).replace(/0+$/, '').replace(/\.$/, '');
          }
          const error = read(meta?.error);
          const geometry =
            meta?.crs && (value != null || error != null) ? { crs: read(meta.crs), error } : undefined;
          if (value instanceof Uint8Array) value = value.slice();
          const state =
            read(meta?.state) ?? (error != null ? 'PROJECTION_ERROR' : value == null ? 'NULL' : 'VALUE');
          return {
            value,
            ...(geometry && { geometry }),
            state,
            // Match QueryCursor.occurrence(column) even when SQL provides a candidate path.
            source: state === 'MISSING' || state === 'UNKNOWN' ? null : origin(meta?.source),
          };
        }),
      };
      onRow?.(row);
      if (count <= 10) first.push(row);
      else tail[(count - 11) % 10] = row;
    }
  }
  return { labels, count, rows: first.concat(tail.sort((a, b) => a.number - b.number)) };
}

export function programOf(records) {
  if (records[0]?.[0] !== 'version') throw Error('Missing IQL protocol version');
  const program = { columns: [], statements: [], decimals: [] };
  for (const [key, ...args] of records) {
    const [a, b] = args;
    switch (key) {
      case 'version':
        if (a !== '1') throw Error('Unsupported IQL protocol');
        break;
      case 'check':
      case 'query':
        program.statements.push({ key, sql: a, params: [], start: b, end: args[2] });
        break;
      case 'geometry':
        Object.assign(program.columns.at(-1), { crs: +a, error: +b });
        break;
      case 'parameter':
        program.statements.at(-1).params.push(a === 'boolean' ? b === 'true' : b);
        break;
      case 'decimal':
        program.decimals.push(args);
        break;
      case 'column':
        program.columns.push({ kind: a, state: +b });
        break;
      case 'row':
        program.row = args;
        break;
      case 'cell':
        program.columns.at(-1).source = args;
        break;
      default:
        throw new Error('Unknown IQL descriptor');
    }
  }
  return program;
}
