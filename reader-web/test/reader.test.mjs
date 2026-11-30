import assert from 'node:assert/strict';
import { readFile, readdir, stat } from 'node:fs/promises';
import { setTimeout as wait } from 'node:timers/promises';
import { after, test } from 'node:test';
import { JSDOM } from 'jsdom';
import { createMarkdownRenderer } from '../src/markdown-pipeline.js';

const { window } = new JSDOM('');
const render = createMarkdownRenderer(window);
after(() => window.close());

function fragment(html) {
  const template = window.document.createElement('template');
  template.innerHTML = html;
  return template.content;
}

test('strict allowlist removes executable markup, active URLs and external images', () => {
  const { html } = render(`
<script>alert(1)</script>
<img src=x onerror=alert(1)>
<iframe src="https://example.test">iframe</iframe>
<object data="https://example.test">object</object>
<embed src="https://example.test">

[click](javascript:alert(1))

<a href="javascript:alert(1)">JS</a>
<a href="vbscript:alert(1)">VB</a>
<a href="data:text/html;base64,WA==">HTML</a>
<a href="//example.test">relative CDN</a>
<a href="https://example.test" onclick="alert(1)" ping="https://example.test">HTTP link</a>
<img src="https://example.test/a.png" srcset="https://example.test/b.png" alt="offline">
<span style="font-family:x;background-image:url(https://example.test);color:red">styled</span>
`);
  const dom = fragment(html);
  assert.equal(dom.querySelector('script, iframe, object, embed'), null);
  assert.doesNotMatch(html, /<script|onerror=|onclick=/i);
  assert.equal(dom.querySelector('img')?.getAttribute('src'), null);
  assert.equal(dom.querySelector('img[alt="offline"]')?.getAttribute('src'), null);
  assert.equal(dom.querySelector('[srcset], [ping]'), null);
  assert.deepEqual([...dom.querySelectorAll('a[href]')].map((link) => link.getAttribute('href')), ['https://example.test']);
  assert.equal(dom.querySelector('span')?.getAttribute('style'), 'color:red');
});

test('KaTeX renders inline, compact and multiline display math without losing MathML or layout', () => {
  const { html } = render(String.raw`行内公式 $x^2$，转义货币 \$12，价格 $5 和 $10。

$$\xrightarrow{A}$$

$$
\frac{a}{b}
$$
`);
  const dom = fragment(html);
  assert.equal(dom.querySelectorAll('.katex').length, 3);
  assert.equal(dom.querySelectorAll('.katex-display math[display="block"]').length, 2);
  assert.equal(dom.querySelector('p annotation[encoding="application/x-tex"]')?.textContent, 'x^2');
  assert.ok(dom.querySelector('.katex-html[aria-hidden="true"] span[style]'));
  assert.ok(dom.querySelector('.katex svg[viewBox] path[d]'));
  assert.ok(dom.querySelector('math mfrac'));
  assert.match(dom.querySelector('p').textContent, /\$12，价格 \$5 和 \$10/);
});

test('fenced, inline and indented code preserve $ and display math delimiters', () => {
  const { html } = render([
    '行内 `$HOME`；`$z$`；`$$x$$`；先写 $ 再写 `$y$`。', '',
    '```bash', 'echo "$HOME"', '$$abc$$', '```', '',
    '    $$plain$$', '',
    '~~~text', '$x$', '~~~', '',
    '$$', '```text', '$x$ $$', '```',
  ].join('\n'));
  const dom = fragment(html);
  assert.equal(dom.querySelector('.katex, .math-error'), null);
  assert.deepEqual([...dom.querySelectorAll('p code')].map((node) => node.textContent),
    ['$HOME', '$z$', '$$x$$', '$y$']);
  assert.deepEqual([...dom.querySelectorAll('pre code')].map((node) => node.textContent),
    ['echo "$HOME"\n$$abc$$\n', '$$plain$$\n', '$x$\n', '$x$ $$\n']);
  assert.ok(dom.querySelector('.language-bash [class^=hljs-]'));
});

test('invalid formulas preserve original delimited text and nearby math still renders', () => {
  const dom = fragment(render(String.raw`$\UnknownCommand$，但 $b^2$ 正常。

$$\UnsupportedMacro{$$`).html);
  assert.deepEqual([...dom.querySelectorAll('.math-error')].map((node) => node.textContent),
    [String.raw`$\UnknownCommand$`, String.raw`$$\UnsupportedMacro{$$`]);
  assert.equal(dom.querySelectorAll('.katex').length, 1);
});

test('GFM tables, strikethrough and autolinks coexist with untouched Mermaid source', () => {
  const graph = 'flowchart LR\n  A["$HOME <tag> & 42"] --> B["中文"]\n';
  const dom = fragment(render([
    '| 列一 | 列二 |', '| :--- | ---: |', '| ~~旧~~ | https://example.test/path |',
    '', '```mermaid', graph.trimEnd(), '```',
  ].join('\n')).html);
  assert.equal(dom.querySelector('td s, td del')?.textContent, '旧');
  assert.equal(dom.querySelector('td a')?.getAttribute('href'), 'https://example.test/path');
  assert.match(dom.querySelector('th:last-child')?.getAttribute('style'), /text-align\s*:\s*right/);
  const diagram = dom.querySelector('div.mermaid-block');
  assert.equal(diagram?.getAttribute('data-mermaid-source'), graph);
  assert.equal(diagram?.childNodes.length, 0);
});

const mvccAnchor = '1-课程引入为什么-innodb-默认能解决不可重复读与幻读';

test('Chinese headings have stable punctuation-aware anchors and collision-free TOC', () => {
  const markdown = [
    '# 正文', '## 1. 课程引入：为什么 InnoDB 默认能解决不可重复读与幻读？',
    '### **MVCC** 与 `ReadView`', '#### 重复', '##### 重复-1', '###### 重复', '## ❖',
    '', '<h3 id="foreign-id"> 原生标题 </h3>',
  ].join('\n');
  const result = render(markdown);
  assert.deepEqual(result, render(markdown));
  assert.deepEqual(result.headings, [
    { id: '正文', level: 1, text: '正文' },
    { id: mvccAnchor, level: 2, text: '1. 课程引入：为什么 InnoDB 默认能解决不可重复读与幻读？' },
    { id: 'mvcc-与-readview', level: 3, text: 'MVCC 与 ReadView' },
    { id: '重复', level: 4, text: '重复' },
    { id: '重复-1', level: 5, text: '重复-1' },
    { id: '重复-2', level: 6, text: '重复' },
    { id: 'section', level: 2, text: '❖' },
    { id: '原生标题', level: 3, text: '原生标题' },
  ]);
  for (const { id, level } of result.headings) assert.equal(fragment(result.html).getElementById(id)?.localName, `h${level}`);
  assert.match(render('---\n\n# 正文\n\n---\n').html, /<hr>\n<h1/);
});

async function sample(name) {
  const root = new URL('../../../resources/', import.meta.url);
  try {
    return await readFile(new URL(name, root), 'utf8');
  } catch (error) {
    if (error.code !== 'ENOENT') throw error;
    return readFile(new URL(`archived/${name}`, root), 'utf8');
  }
}

test('real Markdown: MVCC in-article TOC resolves to the rendered Chinese anchor', async () => {
  const source = await sample('2021-08-29-IT老齐-最直白的MySQL-MVCC机制讲解.md');
  const { html, headings } = render(source);
  const dom = fragment(html);
  assert.match(html, /^<h1/);
  assert.ok(headings.some(({ id }) => id === mvccAnchor));
  assert.ok([...dom.querySelectorAll('a[href^="#"]')].some((link) =>
    decodeURIComponent(link.hash) === `#${mvccAnchor}`));
});

test('real Markdown: Mermaid-heavy software requirements article keeps all fences', async () => {
  const source = await sample('2026-10-06-软件需求分析与形式化规约-南京大学生成式软件工程.md');
  const { html, headings } = render(source);
  const expected = [...source.matchAll(/^\s*```mermaid\b/gm)].length;
  assert.ok(expected >= 10);
  assert.equal(fragment(html).querySelectorAll('div.mermaid-block[data-mermaid-source]').length, expected);
  assert.ok(headings.length > 5);
});

test('real Markdown: backpropagation article renders display formulas', async () => {
  const source = await sample('2024-04-24-奇点迫近-机器学习中最重要的算法-反向传播.md');
  const { html } = render(source);
  const dom = fragment(html);
  assert.ok(dom.querySelectorAll('.katex-display math').length >= 5);
  assert.equal(dom.querySelector('.math-error'), null);
});

test('real Markdown: payment systems article renders without a Frontmatter header', async () => {
  const source = await sample('2025-06-24-如何设计一个支付系统-架构师系列文集.md');
  assert.match(source, /^# /);
  const { html, headings } = render(source);
  assert.match(headings[0].text, /^如何设计一个支付系统/);
  assert.ok(fragment(html).querySelector('.mermaid-block[data-mermaid-source]'));
});

const dist = new URL('../dist/', import.meta.url);
const readDist = (name) => readFile(new URL(name, dist), 'utf8');

test('dist uses local resources and contains WOFF2 and bundled dependency license text', async () => {
  const files = await readdir(dist, { recursive: true });
  const filesOnDisk = new Set(files);
  const fonts = files.filter((file) => file.endsWith('.woff2'));
  assert.ok(fonts.length > 0);
  assert.ok(!files.some((file) => /\.(?:woff|ttf)$/.test(file)));
  for (const file of fonts) {
    assert.match(file, /^fonts[/\\]KaTeX_/);
    assert.ok((await stat(new URL(file, dist))).size > 0);
  }
  function localResource(ref, file) {
    if (/^(?:#|data:)/i.test(ref)) return;
    assert.doesNotMatch(ref, /^(?:[a-z][a-z0-9+.-]*:|[/\\]{2})/i, `${file}: ${ref}`);
    assert.ok(filesOnDisk.has(ref.replace(/^\.\//, '')), `${file}: missing ${ref}`);
  }
  const markup = fragment(await readDist('reader.html'));
  assert.equal(markup.querySelector('script[src]')?.getAttribute('src'), './reader.js');
  assert.equal(markup.querySelector('link[rel=stylesheet]')?.getAttribute('href'), './reader.css');
  assert.match(markup.querySelector('meta[http-equiv="Content-Security-Policy"]').content, /connect-src 'none'/);
  for (const element of markup.querySelectorAll('[src], link[href]')) {
    localResource(element.getAttribute('src') ?? element.getAttribute('href'), 'reader.html');
  }
  for (const file of files.filter((file) => /\.(?:css|js)$/.test(file))) {
    const text = await readDist(file);
    if (file.endsWith('.css')) {
      for (const [, url] of text.matchAll(/url\(\s*["']?([^"')\s]+)["']?\s*\)/gi)) localResource(url, file);
      assert.doesNotMatch(text, /@import\b/i);
    } else {
      // Dependency bundles contain namespace, documentation and license URLs;
      // reject URL literals where the script would load a resource.
      assert.doesNotMatch(text,
        /(?:\b(?:import|importScripts|fetch|Worker|SharedWorker|EventSource)\(\s*|\bfrom\s*|\b(?:src|href)\s*=\s*)["'`](?:https?:)?\/\//i);
    }
  }
  const notices = await readDist('THIRD-PARTY-NOTICES.txt');
  for (const required of ['markdown-it', 'dompurify', 'katex', 'mermaid', 'highlight.js']) {
    assert.ok(notices.includes(`\n${required}@`), `missing license for ${required}`);
  }
  assert.match(notices, /Permission is hereby granted/);
  assert.doesNotMatch(notices, /\n(?:esbuild|jsdom)@/);
});

test('bundled bridge verifies origin and parent, restores progress and handles links, copy and style', async (t) => {
  const { window: parent } = new JSDOM('', { url: 'http://127.0.0.1:9876/' });
  const { window: reader } = new JSDOM(await readDist('reader.html'), {
    url: new URL('/reader/reader.html', parent.location), runScripts: 'outside-only',
  });
  t.after(() => { reader.close(); parent.close(); });
  Object.defineProperty(reader, 'parent', { value: parent });
  const events = [];
  parent.postMessage = (message, targetOrigin) => {
    assert.equal(targetOrigin, parent.location.origin);
    events.push(structuredClone(message));
  };
  reader.matchMedia = () => ({ matches: false, addEventListener() {} });
  let scrollRequest;
  let copied;
  reader.scrollTo = (options) => { scrollRequest = options; };
  reader.HTMLElement.prototype.getBoundingClientRect = function () { return { top: this.id === '第一节' ? 120 : 0 }; };
  Object.defineProperty(reader.navigator, 'clipboard', { value: { writeText: async (text) => { copied = text; } } });
  Object.defineProperties(reader.document.documentElement, {
    scrollHeight: { get: () => 1800 }, clientHeight: { get: () => 1000 },
  });
  reader.eval(await readDist('reader.js'));
  assert.deepEqual(events, [{ type: 'ready' }]);
  const send = (data, origin = parent.location.origin, source = parent) => reader.dispatchEvent(
    new reader.MessageEvent('message', { data, origin, source }));
  const article = {
    type: 'setArticle', id: 'one', initialScrollRatio: 0.6, theme: 'dark', fontSize: 21,
    markdown: '# 第一节\n\n[目录](#第一节) · [外部](https://example.test/a)\n\n```text\n$HOME\n```',
  };
  send(article, 'https://different.test');
  send(article, parent.location.origin, reader);
  assert.equal(events.length, 1);
  send(article);
  assert.deepEqual(events[1], { type: 'headings', id: 'one', headings: [{ id: '第一节', level: 1, text: '第一节' }] });
  await wait(300);
  assert.deepEqual(events[2], { type: 'scrollProgress', id: 'one', ratio: 0.6 });
  const links = reader.document.querySelectorAll('.article a');
  const click = () => new reader.MouseEvent('click', { bubbles: true, cancelable: true });
  assert.equal(links[0].dispatchEvent(click()), false);
  assert.deepEqual(structuredClone(scrollRequest), { top: 600, behavior: 'smooth' });
  scrollRequest = null;
  send({ type: 'scrollToHeading', headingId: '第一节' });
  assert.deepEqual(structuredClone(scrollRequest), { top: 600, behavior: 'smooth' });
  assert.equal(links[1].dispatchEvent(click()), false);
  assert.deepEqual(events.at(-1), { type: 'openExternalUrl', url: 'https://example.test/a' });
  reader.document.querySelector('.code-panel button').click();
  await wait(0);
  assert.equal(copied, '$HOME\n');
  assert.equal(reader.document.querySelector('.code-panel button').textContent, '已复制');
  const { documentElement: root } = reader.document;
  assert.equal(root.dataset.theme, 'dark');
  assert.equal(root.style.getPropertyValue('--body-size'), '21px');
  send({ type: 'setStyle', theme: 'light', fontSize: 19 });
  assert.equal(root.dataset.theme, 'light');
  assert.equal(root.style.getPropertyValue('--body-size'), '19px');
  send({ type: 'setOccluded', occluded: true });
  assert.ok(root.hasAttribute('data-occluded'));
  send({ type: 'setOccluded', occluded: false });
  assert.ok(!root.hasAttribute('data-occluded'));
  root.scrollTop = 720;
  for (let i = 0; i < 5; i++) reader.dispatchEvent(new reader.Event('scroll'));
  assert.equal(events.filter(({ type }) => type === 'scrollProgress').length, 1);
  await wait(300);
  assert.deepEqual(events.filter(({ type }) => type === 'scrollProgress').at(-1),
    { type: 'scrollProgress', id: 'one', ratio: 0.9 });
  assert.equal(events.filter(({ type }) => type === 'scrollProgress').length, 2);
});
