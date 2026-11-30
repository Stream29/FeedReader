import { build } from 'esbuild';
import { cp, mkdir, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const project = path.dirname(fileURLToPath(import.meta.url));
const dist = path.join(project, 'dist');
const readText = (file) => readFile(file, 'utf8');

// The modern system WebViews all support WOFF2. Keep KaTeX's layout CSS, with
// only the WOFF2 source in each @font-face.
const woff2Only = {
  name: 'katex-woff2-only',
  setup(build) {
    build.onLoad({ filter: /[\\/]katex[\\/]dist[\\/]katex\.css$/ }, async ({ path: file }) => ({
      contents: (await readText(file)).replace(/,\s*url\([^)]*\.(?:woff|ttf)\)\s*format\(["'][^"']+["']\)/g, ''),
      loader: 'css',
      resolveDir: path.dirname(file),
    }));
  },
};

function npmPackage(input) {
  const marker = 'node_modules/';
  const end = input.lastIndexOf(marker);
  if (end === -1) return;
  const parts = input.slice(end + marker.length).split('/');
  return input.slice(0, end + marker.length) +
    parts.slice(0, parts[0].startsWith('@') ? 2 : 1).join('/');
}

async function writeNotices(meta) {
  const packageDirs = new Set();
  for (const { inputs } of Object.values(meta.outputs)) {
    for (const [input, { bytesInOutput }] of Object.entries(inputs)) {
      const dir = npmPackage(input);
      if (bytesInOutput > 0 && dir) packageDirs.add(dir);
    }
  }
  const entries = new Map();
  for (const dir of [...packageDirs].sort()) {
    const folder = path.join(project, dir);
    const { name, version, license } = JSON.parse(await readText(path.join(folder, 'package.json')));
    const key = `${name}@${version}`;
    if (entries.has(key)) continue;
    const files = (await readdir(folder)).filter((file) => /^(?:licen[cs]es?|copying|notice|third[_-]party[_-]notices?)(?:[._-].*)?$/i.test(file)).sort();
    if (!files.some((name) => /^(?:licen[cs]e|copying)/i.test(name))) {
      throw new Error(`Missing license text for bundled ${key}; retain the license from the pinned upstream release.`);
    }
    const texts = await Promise.all(files.map(async (file) => `${file}:\n${(await readText(path.join(folder, file))).trim()}`));
    entries.set(key, `${key} — ${license}\n\n${texts.join('\n\n')}`);
  }
  if (entries.size === 0) throw new Error('No bundled runtime packages were found for notices.');
  const sections = [...entries].sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0);
  await writeFile(path.join(dist, 'THIRD-PARTY-NOTICES.txt'), [
    'FeedReader DOM reader — notices for bundled runtime packages and assets',
    ...sections.map(([, text]) => text),
  ].join('\n\n' + '='.repeat(72) + '\n\n') + '\n');
}

await rm(dist, { recursive: true, force: true });
await mkdir(dist, { recursive: true });
const { metafile } = await build({
  absWorkingDir: project,
  entryPoints: ['src/reader.js'],
  outdir: dist,
  assetNames: 'fonts/[name]',
  bundle: true,
  minify: true,
  platform: 'browser',
  format: 'iife',
  target: ['chrome107', 'safari16.4'],
  loader: { '.woff2': 'file' },
  plugins: [woff2Only],
  metafile: true,
  logLevel: 'info',
});
for (const [output, { imports }] of Object.entries(metafile.outputs)) {
  if (imports.some((entry) => entry.external)) {
    throw new Error(`Unbundled resource in ${output}: ${imports.filter((entry) => entry.external).map((entry) => entry.path).join(', ')}`);
  }
}
await cp(path.join(project, 'src/reader.html'), path.join(dist, 'reader.html'));
await writeNotices(metafile);
