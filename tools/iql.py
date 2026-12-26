"""Assemble the tested IQL reference from local sources for Biblios."""
import base64
import json
import re
import shutil
import subprocess
import sys
import textwrap
from datetime import datetime
from html import unescape
from itertools import zip_longest
from urllib.parse import unquote, urlsplit
from pathlib import Path
from xml.etree import ElementTree as ET
from zoneinfo import ZoneInfo

import railroad as rr

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'docs/iql'
WORK = ROOT / 'build/iql'
BOOK = WORK / 'book'
EXAMPLES = ROOT / 'interlis-explorer/build/iql-examples'
QUARTER = ROOT / 'testdata/reference/iox/quartier'
TOKEN = re.compile(r'"(?:\\.|[^"\\])*"|\?\w+\?|\w+|[^\s]')


class Rule:
    """One EBNF production. References stay symbolic, including recursive ones."""
    def __init__(self, line):
        self.tokens = TOKEN.findall(line)
        self.name = self.tokens.pop(0)
        self.references = set()
        self.require('=')
        self.diagram = rr.Diagram(self.choice())
        self.require(';')
        if self.tokens:
            raise ValueError(line)
        self.source = textwrap.fill(line, 64, subsequent_indent='    ', break_on_hyphens=False)

    def require(self, token):
        if not self.tokens or self.tokens.pop(0) != token:
            raise ValueError(f'{self.name}: expected {token}')

    def choice(self):
        items = [self.sequence()]
        while self.tokens[0] == '|':
            self.require('|')
            items.append(self.sequence())
        return rr.Choice(0, *items) if len(items) > 1 else items[0]

    def sequence(self):
        lines, row = [], []
        while self.tokens[0] not in ('|', ')', ']', '}', ';'):
            token = self.tokens.pop(0)
            if token in ('(', '[', '{'):
                node = self.choice()
                self.require({'(': ')', '[': ']', '{': '}'}[token])
                if token == '[':
                    node = rr.Optional(node)
                if token == '{':
                    node = rr.ZeroOrMore(node)
            elif token.startswith('"'):
                node = rr.Terminal(json.loads(token))
            elif token.startswith('?'):
                node = rr.Comment(token.strip('?'))
            elif token.isidentifier():
                self.references.add(token)
                node = rr.NonTerminal(token)
            else:
                raise ValueError(token)
            if row and sum(n.width + 20 for n in row + [node]) > 490:
                lines.append(rr.Sequence(*row))
                row = []
            row.append(node)
        if not row:
            raise ValueError(self.name)
        lines.append(rr.Sequence(*row))
        return rr.Stack(*lines) if len(lines) > 1 else lines[0]

    def render(self):
        # Inline styles also work in the PDF renderer without the browser's CSS.
        parts = []
        self.diagram.writeStandalone(parts.append)
        svg = ET.fromstring(''.join(parts))
        ET.register_namespace('', 'http://www.w3.org/2000/svg')
        for group in svg.iter():
            for child in list(group):
                tag = child.tag.split('}')[-1]
                if tag == 'style':
                    group.remove(child)
                elif tag == 'path':
                    child.attrib.update(stroke='#31536a', fill='none', **{'stroke-width': '2'})
                elif tag == 'rect':
                    color = '#d9f3ec' if group.get('class') == 'terminal' else '#edf3fa'
                    child.attrib.update(fill=color, stroke='#31536a')
                elif tag == 'text':
                    child.attrib.update(fill='#16374c', **{'text-anchor': 'middle',
                                         'font-family': 'DotMatrix Mono, monospace', 'font-size': '13'})
        ET.ElementTree(svg).write(BOOK / f'{self.name}.svg', encoding='utf-8')
        width = min(100, round(float(svg.get('width')) / 6))
        return (f'image::{self.name}.svg[{self.name},pdfwidth={width}%]\n\n'
                f'....\n{self.source}\n....')


def grammar():
    rules = {}
    for line in (SOURCE / 'iql.ebnf').read_text().splitlines():
        rule = Rule(line)
        if rule.name in rules:
            raise ValueError(f'Duplicate rule: {rule.name}')
        rules[rule.name] = rule
    reached, pending = set(), ['statement']
    while pending:
        name = pending.pop()
        reached.add(name)
        pending.extend(rules[name].references - reached)
    if reached != rules.keys():
        raise ValueError(f'Unused rules: {rules.keys() - reached}')
    return {name: rule.render() for name, rule in rules.items()}


def quarter_diagram():
    """Lay out the two independent parts of Quartier on a portrait page."""
    catalog = json.loads((EXAMPLES / 'quartier.json').read_text())
    svg = ET.Element('svg', xmlns='http://www.w3.org/2000/svg', width='640', height='478',
                     viewBox='0 0 640 478')
    ink = '#202932'

    def label(x, y, value, anchor='start', bold=False):
        ET.SubElement(svg, 'text', x=str(x), y=str(y), fill=ink, **{
            'text-anchor': anchor, 'font-family': "'Source Sans 3', Arial, sans-serif",
            'font-weight': 'bold' if bold else 'normal', 'font-size': '14'}).text = value

    def line(path, fill='none', **style):
        ET.SubElement(svg, 'path', d=path, stroke=ink, fill=fill, **style)

    def attributes(name):
        return [a for a in catalog['DESCRIBE ' + name]
                if a['kind'] == 'ATTRIBUTE' and a['inherited'] == 'false']

    def box(name, x, y):
        fields = attributes(name)
        height = 40 + 20 * len(fields)
        ET.SubElement(svg, 'rect', x=str(x), y=str(y), width='216', height=str(height),
                      fill='white', stroke=ink)
        line(f'M{x} {y+30}h216')
        label(x+108, y+20, name, 'middle', True)
        for i, a in enumerate(fields):
            kind = a['type'].split('*')[0]
            if kind.startswith('LIST OF '):
                kind = 'LIST OF ' + kind.split()[2]
            else:
                kind = kind.split()[0].split('.')[-1]
            label(x+10, y+49+i*20, a['name'] + ' : ' + kind)

    def association(name, left, right, y):
        ends = {a['target'].split('.')[-1]: a for a in catalog['DESCRIBE ' + name]
                if a['kind'] == 'ROLE'}
        line(f'M218 {y}H422')
        for target, x, anchor in [(left, 224, 'start'), (right, 416, 'end')]:
            label(x, y-7, ends[target]['name'], anchor)
            label(x, y+17, ends[target]['cardinality'], anchor)
        if not attributes(name):
            label(320, y-29, name, 'middle', True)

    classes = {c['name']: c['base_class'] for c in catalog['SHOW CLASSES']}
    if (classes.get('Wohnhaus') != 'Quartier.Bestand.Gebaeude'
            or {c['name'] for c in catalog['SHOW STRUCTURES']} != {'Adresse'}
            or {c['name'] for c in catalog['SHOW ASSOCIATIONS']} != {'Eigentum', 'Zugang'}
            or set(classes) != {'Grundstueck', 'Person', 'Wohnhaus', 'Gebaeude', 'Eingang'}
            or attributes('Eingang')[0]['target'] != 'Quartier.Adresse'):
        raise ValueError('Quartier structure changed. Review the UML layout.')
    box('Gebaeude', 2, 2)
    box('Wohnhaus', 2, 213)
    line('M110 213V178 M102 178L110 162L118 178Z', 'white')
    box('Eingang', 422, 52)
    box('Adresse', 422, 193)
    line('M530 112L536 122L530 132L524 122Z M530 132V193', ink)
    label(539, 174, attributes('Eingang')[0]['cardinality'])
    association('Zugang', 'Gebaeude', 'Eingang', 82)
    box('Grundstueck', 2, 310)
    box('Person', 422, 310)
    association('Eigentum', 'Grundstueck', 'Person', 350)
    line('M320 350V416', **{'stroke-dasharray': '5 4'})
    box('Eigentum', 212, 416)
    ET.ElementTree(svg).write(BOOK / 'quartier.svg', encoding='utf-8')


def reference_date(root):
    """Use only worktree changes to handbook inputs, or their last commit."""
    paths = ['docs/iql', 'testdata/reference/iox/quartier',
             'interlis-explorer/src/test/java/guru/interlis/explorer/IqlHandbookTest.java']
    status = subprocess.check_output(
        ['git', 'status', '--porcelain=v1', '-z', '--no-renames', '--untracked-files=all',
         '--', *paths], cwd=root)
    modified = [root / entry[3:].decode() for entry in status.split(b'\0') if entry]
    stamp = max((p.stat().st_mtime for p in modified if p.is_file()), default=None)
    if stamp is None:
        stamp = int(subprocess.check_output(
            ['git', 'log', '-1', '--format=%ct', '--', *paths], cwd=root))
    day = datetime.fromtimestamp(stamp, ZoneInfo('Europe/Zurich'))
    months = ('Januar', 'Februar', 'März', 'April', 'Mai', 'Juni', 'Juli',
              'August', 'September', 'Oktober', 'November', 'Dezember')
    return f'{day.day}. {months[day.month - 1]} {day.year}'


def assemble(project_version, date):
    if BOOK.exists():
        shutil.rmtree(BOOK)
    BOOK.mkdir(parents=True)
    diagrams = grammar()
    examples = {p.stem: p.read_text() for p in EXAMPLES.glob('*.adoc')}
    quarter_diagram()
    used = set()
    master = (SOURCE / 'index.adoc').read_text()
    names = re.findall(r'(?m)^include::(\w+)\.adoc\[\]$', master)
    chapters = ['index', *names]
    targets = set(chapters) | {f'bsp-{k}' for k in examples}
    if sorted(chapters) != sorted(p.stem for p in SOURCE.glob('*.adoc')):
        raise ValueError('The master must include each chapter exactly once')

    def insert(match):
        kind, key = match.groups()
        if kind == 'rule':
            return diagrams[key]
        if key not in examples:
            raise ValueError(f'Missing verified example: {key}. Check skipped tests and DuckDB Spatial.')
        if key in used:
            raise ValueError(f'Duplicate example anchor: bsp-{key}')
        used.add(key)
        # Keep the short query and its expected result together in the PDF.
        return f'[[bsp-{key}]]\n[%unbreakable]\n--\n{examples[key]}--\n'

    inline = []
    for name in chapters:
        page = (SOURCE / (name + '.adoc')).read_text()
        if re.search(r'(?im)^\s*(SELECT|USING|SHOW|PROFILE|DESCRIBE)\s', page):
            raise ValueError(f'{name}: use a tested example')
        page = re.sub(r'(?m)^@(rule|example) (\w+)$', insert, page)
        if re.search(r'(?m)^@(rule|example)', page):
            raise ValueError(f'{name}: malformed directive')
        # Compare literal spans, excluding generated listings and example queries.
        prose = re.sub(r'(?ms)^(----|\.\.\.\.)\n.*?\n\1$', '', page)
        for token in re.findall(r'`([^`\n]+)`', prose):
            if len(token) > 2 and token.startswith('+') and token.endswith('+'):
                token = token[1:-1]
            inline.append((name, token))
        if name == 'index':
            page = page.replace('@project-version@', project_version).replace('@reference-date@', date)
        if name == 'quartier':
            page = page.replace('@model', (QUARTER / 'Quartier.ili').read_text().rstrip())
        for target in re.findall(r'xref:([\w-]+)\[', page):
            if target not in targets:
                raise ValueError(f'{name}: missing anchor {target}')
        if name == 'grammatik':
            for key, diagram in diagrams.items():
                page += f'\n\n=== {key}\n\n{diagram}\n'
        (BOOK / (name + '.adoc')).write_text(page)
    if used != examples.keys() or not used:
        raise ValueError(f'Unreferenced examples: {examples.keys() - used}')
    print(f'{len(chapters)} chapters, {len(diagrams)} rules, {len(used)} verified examples')
    return inline


def check_inline(inline, html):
    # Biblios uses language classes for source listings and plain code tags for spans.
    actual = re.findall(r'<code>(.*?)</code>', html, re.S)
    for source, rendered in zip_longest(inline, actual):
        if source is None:
            raise ValueError(f'Unexpected inline code: {rendered!r}')
        chapter, expected = source
        if rendered is None or unescape(rendered) != expected:
            raise ValueError(f'{chapter}.adoc: expected {expected!r}, got {rendered!r}. '
                             'Protect special characters with `+...+`.')


def build(jar, project_version):
    jar = Path(jar).resolve(strict=True)
    date = reference_date(ROOT)
    print(f'IQL {project_version}, reference date {date}')
    inline = assemble(project_version, date)
    branch = subprocess.check_output(['git', 'branch', '--show-current'], text=True).strip()
    config = (SOURCE / 'biblios.yml').read_text().replace('@repo@', ROOT.as_uri())
    (WORK / 'biblios.yml').write_text(config.replace('@branch@', branch))
    if not branch:
        raise ValueError('Biblios local working-tree mode requires a checked-out branch')
    result = subprocess.run(['java', '-jar', jar, 'build', '--config', 'biblios.yml', '--format',
                    'html,pdf', '--use-local-working-tree'], cwd=WORK, text=True,
                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    print(result.stdout)
    result.check_returncode()
    if re.search(r'SEVERE:|WARNING: (image|could not embed|invalid reference)', result.stdout):
        raise ValueError('Biblios reported incomplete output')
    site = WORK / 'site'
    pdfs = list(site.rglob('*.pdf'))
    if len(pdfs) != 1 or not pdfs[0].stat().st_size:
        raise ValueError('Expected one non-empty handbook PDF')
    if not (site / 'index.html').is_file():
        raise ValueError('Missing site entry point')

    version = pdfs[0].parent
    handbook = (version / 'index.html').read_text()
    expected = {f'bsp-{file.stem}' for file in EXAMPLES.glob('*.adoc')}
    missing = expected - set(re.findall(r'id="(bsp-[^"]+)"', handbook))
    if missing:
        raise ValueError(f'Missing examples in the HTML handbook: {sorted(missing)}')
    check_inline(inline, handbook)
    shutil.copy(SOURCE / 'iql.ebnf', version)
    for asset in ('Quartier.ili', 'quartier.xtf'):
        shutil.copy(QUARTER / asset, version)
    # Browsers block CSS masks loaded from neighbouring file:// URLs.
    css = site / 'site-assets/prism-overrides.css'
    styles = css.read_text()
    for icon in ('icons/bootstrap-copy.svg', 'icons/bootstrap-check.svg'):
        if icon in styles:
            data = base64.b64encode((css.parent / icon).read_bytes()).decode('ascii')
            styles = styles.replace(icon, 'data:image/svg+xml;base64,' + data)
    css.write_text(styles)
    for html in site.rglob('*.html'):
        content = html.read_text()
        # Biblios also offers a version selector for a single branch.
        # Keep operators such as -> and => visually distinct in JetBrains Mono.
        content = content.replace('</head>', '    <style>'
                                  '.version-switcher:not(:has(option[value] ~ option[value])) { display: none; } '
                                  '.iql-revision p { font-family: "Source Sans 3", sans-serif; '
                                  'font-size: 1rem; line-height: 1.4; } '
                                  'article code, article pre { '
                                  'font-variant-ligatures: none; } '
                                  'article p code { display: inline-block; max-width: 100%; '
                                  'overflow-wrap: anywhere; }</style>\n</head>', 1)
        for link in re.findall(r'(?:href|src)="([^"]+)"', content):
            url = urlsplit(link)
            if not url.path or url.scheme or url.netloc:
                continue
            target = html.parent / unquote(url.path)
            if target.is_dir():
                target /= 'index.html'
                # Biblios uses directory URLs. Also support opening the site from disk.
                local = link.replace(url.path, url.path.rstrip('/') + '/index.html', 1)
                content = content.replace(f'href="{link}"', f'href="{local}"')
            if not target.is_file():
                raise ValueError(f'{html}: broken link {link}')
        html.write_text(content)


if __name__ == '__main__':
    build(sys.argv[1], sys.argv[2])
