import assert from 'node:assert/strict';
import { chmodSync, copyFileSync, mkdirSync, readFileSync } from 'node:fs';
import { basename, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const resources = fileURLToPath(new URL('../../resources/', import.meta.url));
const release = fileURLToPath(new URL(
  '../app/desktop/build/bin/linuxX64/releaseExecutable/feed.kexe', import.meta.url,
));

export function prepareSmokeFixture(root, binary = release) {
  const bin = join(root, 'bin');
  const fixture = join(root, 'fixture');
  const data = join(root, 'data');
  const home = join(root, 'home');
  for (const dir of [bin, fixture, join(fixture, 'archived'), data, home]) mkdirSync(dir, { mode: 0o700 });
  copyFileSync(resolve(binary), join(bin, 'feed'));
  chmodSync(join(bin, 'feed'), 0o700);

  const articles = {};
  for (const [kind, relativePath] of Object.entries({
    mermaid: '2022-03-02-IT老齐-10分钟大白话OAuth2.0执行流程.md',
    math: '2025-12-17-TOP高效学习法-期望值的几何学.md',
    legacy: '2026-10-12-Structured-Concurrency-Looms.md',
    archived: 'archived/2026-10-24-Everyday-JSON-in-Java.md',
  })) {
    const path = join(fixture, relativePath);
    copyFileSync(join(resources, relativePath), path);
    const markdown = readFileSync(path, 'utf8');
    const heading = /^# (.+)$/m.exec(markdown)?.[1];
    assert(heading, `Missing H1 in ${relativePath}`);
    articles[kind] = { path, name: basename(relativePath), heading };
    if (kind === 'legacy') assert(!markdown.startsWith('---'), 'Legacy article now has frontmatter');
    if (kind === 'math') assert.match(markdown, /^\$\$/m);
    if (kind === 'mermaid') {
      articles[kind].diagrams = [...markdown.matchAll(/^```mermaid\s*$/gm)].length;
      assert(articles[kind].diagrams > 0, 'Mermaid article no longer has Mermaid fences');
    }
  }
  return { bin, fixture, data, home, articles };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  prepareSmokeFixture(process.argv[2], process.argv[3]);
}
