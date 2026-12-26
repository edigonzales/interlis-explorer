import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';

export function buildVersion(root = new URL('../../../', import.meta.url)) {
  const properties = readFileSync(new URL('gradle.properties', root), 'utf8');
  const version = /^explorerVersion[ \t]*=[ \t]*(\S+)/m.exec(properties)?.[1];
  if (!version) throw Error('Missing explorerVersion in gradle.properties');

  const git = spawnSync('git', ['status', '--porcelain=v2', '--branch', '--untracked-files=normal'], {
    cwd: root,
    encoding: 'utf8',
  });
  if (git.status !== 0) return { version };
  const sha = /^# branch\.oid ([a-f0-9]{40}|[a-f0-9]{64})$/m.exec(git.stdout)?.[1];
  if (!sha) return { version };
  const dirty = /^[12u?] /m.test(git.stdout);
  return { version, sha, dirty };
}
