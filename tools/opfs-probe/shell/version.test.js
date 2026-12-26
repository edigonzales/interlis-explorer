import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { pathToFileURL } from 'node:url';
import { buildVersion } from './version.js';

test('Explorer version without Git, with clean HEAD and with local changes', (t) => {
  const cwd = mkdtempSync(join(tmpdir(), 'explorer-version-'));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const root = pathToFileURL(cwd + '/');
  const git = (...args) => execFileSync('git', args, { cwd, encoding: 'utf8' }).trim();
  writeFileSync(join(cwd, 'gradle.properties'), 'explorerVersion=1.2.3\n');
  assert.deepEqual(buildVersion(root), { version: '1.2.3' });
  git('init', '-q');
  assert.deepEqual(buildVersion(root), { version: '1.2.3' });
  git('add', 'gradle.properties');
  git('-c', 'user.name=Test', '-c', 'user.email=test@example.invalid', 'commit', '--no-gpg-sign', '-qm', 'Fixture');
  const sha = git('rev-parse', 'HEAD');
  assert.deepEqual(buildVersion(root), { version: '1.2.3', sha, dirty: false });
  writeFileSync(join(cwd, 'new.txt'), 'new');
  assert.deepEqual(buildVersion(root), { version: '1.2.3', sha, dirty: true });
  git('add', 'new.txt');
  assert.deepEqual(buildVersion(root), { version: '1.2.3', sha, dirty: true });
});
