// StoreCodec fields retain transfer order. Never regroup repeated occurrences.
export function objectTree({ type, tid, basket, fields, path }) {
  const lines = [type + ' · ' + tid + ' · Basket ' + basket + (path ? ' · ' + path : '')];
  function slots(values, depth) {
    for (const [name, value] of Object.entries(values)) visit(name.split('.').at(-1), value, depth);
  }
  function visit(name, encoded, depth) {
    const [tag, value, children] = encoded;
    const key = '  '.repeat(depth) + '└ ' + name + '  ';
    switch (tag) {
      case 'coordinate':
        lines.push(key + '(' + value.map((number) => number[0]).join(', ') + ')');
        break;
      case 'multicoordinate':
        lines.push(key + 'MULTIPOINT');
        value.forEach((item, i) => visit(String(i + 1), ['coordinate', item], depth + 1));
        break;
      case 'structure':
        lines.push(key + value);
        slots(children, depth + 1);
        break;
      case 'repeated':
        lines.push(key + value + ' [' + children.length + ']');
        children.forEach((item, i) => visit(String(i + 1), item, depth + 1));
        break;
      case 'reference':
        lines.push(key + '→ ' + value);
        break;
      case 'enumeration':
        lines.push(key + value.join('.'));
        break;
      default:
        lines.push(key + (typeof value === 'object' ? JSON.stringify(encoded) : String(value)));
    }
  }
  slots(JSON.parse(fields), 1);
  return lines.join('\n');
}
