import { randomBytes } from 'node:crypto';
import { open, readFile } from 'node:fs/promises';

// Real local file, no giant JS string, repeated whitespace or compressible padding.
export async function generate(path, count) {
  const file = await open(path, 'wx');
  try {
    const xml = await readFile('build/shell/relations-demo.xtf', 'utf8');
    await file.writeFile(xml.slice(0, xml.indexOf('<Item')));
    for (let start = 0; start < count; start += 256) {
      let block = '';
      for (let i = start; i < Math.min(count, start + 256); i++) {
        const title = randomBytes(3072).toString('base64');
        block +=
          '<Item i:tid="i' +
          i +
          '"><title>' +
          title +
          '</title><details><Detail><owner i:ref="p1"/></Detail></details></Item>\n';
      }
      await file.writeFile(block);
    }
    await file.writeFile(xml.slice(xml.indexOf('</Data>')));
    return (await file.stat()).size;
  } finally {
    await file.close();
  }
}
