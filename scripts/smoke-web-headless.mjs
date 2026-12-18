import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync } from 'node:fs';
import { createConnection } from 'node:net';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { prepareSmokeFixture } from './smoke-fixture.mjs';

const children = [];
const stop = new AbortController();
const signals = ['SIGINT', 'SIGTERM', 'SIGHUP'];
for (const signal of signals) process.on(signal, () => stop.abort(new Error(`Interrupted by ${signal}`)));
const work = mkdtempSync('/tmp/feed-web-');
let cdp;

function start(command, args, cwd, env) {
  // A separate process group lets cleanup target only children of this smoke run.
  const child = spawn(command, args, { cwd, env, detached: true, stdio: ['ignore', 'pipe', 'pipe'] });
  const run = { child, stdout: '', stderr: '', exit: null };
  children.push(run);
  for (const stream of ['stdout', 'stderr']) {
    child[stream].setEncoding('utf8').on('data', (text) => { run[stream] = (run[stream] + text).slice(-16_384); });
  }
  child.once('error', (error) => { run.exit = { error }; });
  child.once('exit', (code, signal) => { run.exit = { code, signal }; });
  return run;
}

function groupSignal(run, signal) {
  if (!run.child.pid) return false;
  try { process.kill(-run.child.pid, signal); return true; } catch (error) {
    if (error.code === 'ESRCH') return false;
    throw error;
  }
}

async function until(label, predicate, { ms = 20_000, signal = stop.signal } = {}) {
  const deadline = Date.now() + ms;
  do {
    signal?.throwIfAborted();
    const value = await predicate();
    if (value) return value;
    await delay(100, undefined, { signal: signal ?? undefined });
  } while (Date.now() < deadline);
  throw new Error(`Timed out: ${label}`);
}

function running(run) {
  if (run.exit) throw new Error(`Child exited early: ${JSON.stringify(run.exit)}`);
}

async function connectCdp(url, onEvent) {
  const ws = new WebSocket(url);
  const pending = new Map();
  let id = 0;
  ws.addEventListener('message', ({ data }) => {
    const message = JSON.parse(data);
    if (message.id === undefined) onEvent(message.method, message.params);
    else pending.get(message.id)?.(message);
  });
  try {
    await until('CDP WebSocket connection', () => {
      if (ws.readyState === WebSocket.CLOSED) throw new Error('CDP WebSocket closed during startup');
      return ws.readyState === WebSocket.OPEN;
    }, { ms: 5_000 });
  } catch (error) {
    ws.close();
    throw error;
  }
  return {
    close: () => ws.close(),
    send(method, params = {}, ms = 5_000) {
      if (ws.readyState !== WebSocket.OPEN) return Promise.reject(new Error(`CDP disconnected: ${method}`));
      const callId = ++id;
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          pending.delete(callId);
          reject(new Error(`CDP command timed out: ${method}`));
        }, ms);
        pending.set(callId, (message) => {
          clearTimeout(timer);
          pending.delete(callId);
          if (message.error) reject(new Error(`${method}: ${message.error.message}`));
          else resolve(message.result);
        });
        ws.send(JSON.stringify({ id: callId, method, params }));
      });
    },
  };
}

function connectionRefused(port) {
  return new Promise((resolve, reject) => {
    const socket = createConnection({ host: '127.0.0.1', port });
    socket.once('connect', () => { socket.destroy(); resolve(false); });
    socket.once('error', (error) => error.code === 'ECONNREFUSED' ? resolve(true) : reject(error));
    socket.setTimeout(500, () => { socket.destroy(); resolve(false); });
  });
}

async function smoke() {
  assert(process.argv.length <= 3, 'Usage: node scripts/smoke-web-headless.mjs [feed.kexe]');
  assert.equal(typeof WebSocket, 'function', 'Node.js 22.4+ with built-in WebSocket is required');
  const { bin, fixture, data, home, articles } = prepareSmokeFixture(work, process.argv[2]);
  // Do not inherit display, desktop opener, browser profile or XDG state from the host session.
  const runtime = join(work, 'runtime');
  const tmp = join(work, 'tmp');
  mkdirSync(runtime, { mode: 0o700 });
  mkdirSync(tmp, { mode: 0o700 });
  const env = { PATH: process.env.PATH, HOME: home, XDG_DATA_HOME: data, XDG_RUNTIME_DIR: runtime,
    TMPDIR: tmp, LANG: 'C.UTF-8', DISPLAY: '', GSETTINGS_BACKEND: 'memory' };
  console.log('PASS Single executable copied with four real article fixtures (3 unread, 1 archived)');
  const feed = start('./feed', ['web', '--no-open', '--feed-dir', fixture], bin, env);
  const launch = new URL(await until('feed launch URL on stdout', () => {
    running(feed);
    return feed.stdout.match(/http:\/\/127\.0\.0\.1:\d+\/myfeed-reader-launch\?ticket=[0-9a-f]{64}\b/)?.[0];
  }));
  const unauthenticated = await fetch(launch.origin, { signal: AbortSignal.timeout(5_000) });
  assert.equal(unauthenticated.status, 401);
  await unauthenticated.body?.cancel();

  const profile = join(work, 'chrome');
  // Attach to about:blank first so no production startup events can be missed.
  const chrome = start('google-chrome', [
    '--headless=new', '--remote-debugging-address=127.0.0.1', '--remote-debugging-port=0',
    `--user-data-dir=${profile}`, '--no-first-run',
    '--no-default-browser-check', '--disable-background-networking', '--disable-breakpad',
    '--disable-crash-reporter', '--no-proxy-server', '--window-size=1440,900',
    '--force-renderer-accessibility', 'about:blank',
  ], bin, env);
  const portFile = join(profile, 'DevToolsActivePort');
  const port = await until('Chrome DevToolsActivePort', () => {
    running(chrome);
    return existsSync(portFile) && /^\d+$/.exec(readFileSync(portFile, 'utf8').split('\n')[0])?.[0];
  });
  const target = await until('Chrome page target', async () => {
    running(chrome);
    const response = await fetch(`http://127.0.0.1:${port}/json/list`, { signal: AbortSignal.timeout(2_000) });
    return (await response.json()).find(({ type, url }) => type === 'page' && url === 'about:blank');
  });

  const exceptions = [];
  const cspIssues = [];
  const errors = [];
  const responses = new Map();
  const sockets = new Map();
  let launchStatus;
  cdp = await connectCdp(target.webSocketDebuggerUrl, (method, params) => {
    switch (method) {
      case 'Runtime.exceptionThrown':
        exceptions.push(params.exceptionDetails.exception?.description ?? params.exceptionDetails.text);
        break;
      case 'Audits.issueAdded':
        if (params.issue.code === 'ContentSecurityPolicyIssue') cspIssues.push(params.issue.details);
        break;
      case 'Log.entryAdded': {
        const { source, level, text } = params.entry;
        if (source === 'security' && /content security policy|\bCSP\b/i.test(text)) cspIssues.push(text);
        else if (level === 'error' && source !== 'network') errors.push(text);
        break;
      }
      case 'Runtime.consoleAPICalled':
        if (params.type === 'error') errors.push(params.args.map((arg) => arg.value ?? arg.description).join(' '));
        break;
      case 'Network.requestWillBeSent':
        if (params.redirectResponse?.url === launch.href) launchStatus = params.redirectResponse.status;
        break;
      case 'Network.responseReceived':
        responses.set(params.response.url, params);
        break;
      case 'Network.webSocketCreated':
        sockets.set(params.requestId, { url: params.url, sent: 0, received: 0 });
        break;
      case 'Network.webSocketHandshakeResponseReceived':
        if (sockets.has(params.requestId)) sockets.get(params.requestId).status = params.response.status;
        break;
      case 'Network.webSocketFrameSent':
      case 'Network.webSocketFrameReceived':
        if (sockets.has(params.requestId)) sockets.get(params.requestId)[
          method.endsWith('Sent') ? 'sent' : 'received'
        ]++;
        break;
    }
  });
  for (const domain of ['Runtime', 'Page', 'Network', 'Log', 'Audits', 'Accessibility']) {
    await cdp.send(`${domain}.enable`);
  }
  const ev = async (expression) => {
    const result = await cdp.send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true });
    assert(!result.exceptionDetails, result.exceptionDetails?.exception?.description);
    return result.result.value;
  };
  const ax = async () => (await cdp.send('Accessibility.getFullAXTree')).nodes;
  const labels = async () => (await ax()).map(({ name }) => name?.value).filter(Boolean);
  const checkPage = () => {
    assert.deepEqual(exceptions, [], 'Uncaught browser exceptions');
    assert.deepEqual(cspIssues, [], 'Browser CSP violations');
  };
  const pageUntil = (label, predicate) => until(label, async () => {
    checkPage();
    running(feed);
    running(chrome);
    return predicate();
  });
  const frameGeometry = () => ev(`(() => {
    const frame = document.querySelector('iframe[src="/reader/reader.html"]');
    if (!frame) return null;
    const { left, top, right, bottom, width, height } = frame.getBoundingClientRect();
    return { left, top, right, bottom, width, height, viewportWidth: innerWidth, viewportHeight: innerHeight,
      pointerEvents: frame.style.pointerEvents, visibility: frame.style.visibility };
  })()`);
  const reader = async () => ev(`(() => {
    const frame = document.querySelector('iframe[src="/reader/reader.html"]');
    const doc = frame?.contentDocument;
    if (!frame || !doc || doc.readyState !== 'complete' || frame.getAttribute('aria-hidden') !== 'false') return null;
    return {
      heading: doc.querySelector('.article h1')?.textContent,
      theme: frame.contentWindow.getComputedStyle(doc.documentElement).backgroundColor,
      math: doc.querySelectorAll('.article .katex-display .katex').length,
      failures: doc.querySelectorAll('.article .diagram-error').length,
      diagrams: [...doc.querySelectorAll('.article .mermaid-block img')].map(
        img => ({ url: img.currentSrc, loaded: img.complete && img.naturalWidth > 0 && img.naturalHeight > 0 })
      ),
    };
  })()`);
  let lastReader;
  const article = (entry, predicate = () => true) => pageUntil(`visible reader: ${entry.heading}`, async () => {
    lastReader = await reader();
    return lastReader?.heading === entry.heading && predicate(lastReader) && lastReader;
  });
  const near = (a, b) => Math.abs(a - b) <= 2;
  const layout = (label, predicate) => pageUntil(label, async () => {
    const rect = await frameGeometry();
    return rect && predicate(rect) && rect;
  });
  const pressEscape = async () => {
    const escape = { key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27 };
    await cdp.send('Input.dispatchKeyEvent', { type: 'rawKeyDown', ...escape });
    await cdp.send('Input.dispatchKeyEvent', { type: 'keyUp', ...escape });
  };
  const afterPaint = () => ev('new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve(true))))');
  const dragSplitter = async (from, side, distance) => {
    const direction = side === 'left' ? 1 : -1;
    const x = from[side] - direction * 2;
    const y = Math.round((from.top + from.bottom) / 2);
    await cdp.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x, y });
    await cdp.send('Input.dispatchMouseEvent', { type: 'mousePressed', x, y, button: 'left', buttons: 1, clickCount: 1 });
    await layout(`${side} splitter blocks iframe pointer on press without hiding it`, (rect) =>
      rect.pointerEvents === 'none' && rect.visibility === 'visible');
    // The first move crosses the old iframe boundary. The drag must still reach Compose.
    for (const step of [0.5, 1]) {
      await cdp.send('Input.dispatchMouseEvent', {
        type: 'mouseMoved', x: x + direction * distance * step, y, buttons: 1,
      });
    }
    await cdp.send('Input.dispatchMouseEvent', {
      type: 'mouseReleased', x: x + direction * distance, y, button: 'left', buttons: 0, clickCount: 1,
    });
    return layout(`${side} pane resized by ${distance}px and iframe pointer restored`, (rect) =>
      rect.pointerEvents === 'auto' && near(rect.width, from.width - distance) &&
      near(rect[side], from[side] + direction * distance));
  };
  const click = async (x, y) => {
    await cdp.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x, y, buttons: 0 });
    await cdp.send('Input.dispatchMouseEvent', { type: 'mousePressed', x, y, button: 'left', buttons: 1, clickCount: 1 });
    await cdp.send('Input.dispatchMouseEvent', { type: 'mouseReleased', x, y, button: 'left', buttons: 0, clickCount: 1 });
  };
  const clickControl = async (role, label) => {
    // Compose paints before its 100 ms debounced accessibility mirror moves.
    // Sample after that mirror catches up, then click the real canvas coordinates.
    await afterPaint();
    await delay(150, undefined, { signal: stop.signal });
    const control = await pageUntil(`${role}: ${label}`, async () =>
      (await ax()).find((node) => node.role?.value === role && node.name?.value === label));
    const { model } = await cdp.send('DOM.getBoxModel', { backendNodeId: control.backendDOMNodeId });
    const [x0, y0, , , x1, y1] = model.border;
    await click((x0 + x1) / 2, (y0 + y1) / 2);
  };
  const clickButton = (label) => clickControl('button', label);
  try {
    await cdp.send('Emulation.setEmulatedMedia', { features: [{ name: 'prefers-color-scheme', value: 'light' }] });
    const navigation = await cdp.send('Page.navigate', { url: launch.href });
    assert(!navigation.errorText, navigation.errorText);
    await article(articles.legacy);
    const [cookie] = (await cdp.send('Network.getCookies', { urls: [launch.origin] })).cookies
      .filter(({ name }) => name === 'feed_session');
    assert.equal(launchStatus, 303);
    assert(cookie?.httpOnly && cookie.sameSite === 'Strict' && cookie.path === '/');
    const replay = await fetch(launch, { redirect: 'manual', signal: AbortSignal.timeout(5_000) });
    assert.equal(replay.status, 403);
    await replay.body?.cancel();
    console.log('PASS Loopback HTTP auth: 401 without session, 303 + HttpOnly/SameSite=Strict cookie, 403 on ticket replay');

    const icons = await ev(`Promise.all([...document.head.querySelectorAll('link[rel="icon"]')].map(async (link) => {
      const response = await fetch(link.href);
      const contentType = response.headers.get('content-type');
      const image = await createImageBitmap(await response.blob());
      const dimensions = image.width + 'x' + image.height;
      image.close();
      return [new URL(link.href).pathname, link.sizes.value, link.type, response.status, contentType, dimensions];
    }))`);
    assert.deepEqual(icons, [
      ['/icon-64.png', '64x64', 'image/png', 200, 'image/png', '64x64'],
      ['/icon-192.png', '192x192', 'image/png', 200, 'image/png', '192x192'],
    ]);
    console.log('PASS Both embedded PNG favicons are declared, served as image/png and decode at their advertised sizes');

    const policy = (path) => {
      const response = responses.get(new URL(path, launch).href)?.response;
      assert.equal(response?.status, 200, `Expected embedded document at ${path}`);
      const csp = Object.entries(response.headers).find(([name]) => name.toLowerCase() === 'content-security-policy')?.[1];
      assert(csp, `No CSP header on ${path}`);
      return csp.split(';').map((directive) => directive.trim());
    };
    const shellCsp = policy('/');
    const readerCsp = policy('/reader/reader.html');
    assert(shellCsp.includes(`connect-src 'self' ws://${launch.host}`));
    assert(shellCsp.includes(`script-src 'self' 'wasm-unsafe-eval'`));
    assert(readerCsp.includes(`script-src 'self'`) && readerCsp.includes(`connect-src 'none'`));
    assert([...responses.values()].some(({ response }) =>
      new URL(response.url).origin === launch.origin && response.status === 200 && response.mimeType === 'application/wasm'));
    assert([...sockets.values()].some(({ url, status, sent, received }) =>
      url === `ws://${launch.host}/rpc` && status === 101 && sent > 0 && received > 0));
    await pageUntil('3 unread and 1 archived in Compose', async () => {
      const names = await labels();
      return names.includes('未读 3') && names.includes('已归档 1');
    });
    console.log('PASS Compose Wasm mounted; same-origin kRPC WebSocket 101 with frames and 3 unread / 1 archived');
    console.log('PASS Reader iframe ready; real no-frontmatter H1 rendered');

    const fullscreen = (active) => pageUntil(`Fullscreen state and button label: ${active}`, async () =>
      (await ev(active ? 'document.fullscreenElement === document.documentElement' : 'document.fullscreenElement === null')) &&
      (await ax()).some((node) => node.role?.value === 'button' && node.name?.value === (active ? '退出全屏' : '全屏')));
    await fullscreen(false);
    await clickButton('全屏');
    await fullscreen(true);
    await clickButton('退出全屏');
    await fullscreen(false);
    await clickButton('全屏');
    await fullscreen(true);
    await ev('void document.exitFullscreen()');
    await fullscreen(false);
    await ev(`void (document.documentElement.requestFullscreen = () => Promise.reject(new Error('fullscreen unavailable')))`);
    await clickButton('全屏');
    await fullscreen(false);
    await ev('delete document.documentElement.requestFullscreen');
    console.log('PASS 全屏 / 退出全屏 buttons, external exit and rejected Fullscreen API stay synchronized');

    const initial = await layout('both IDE panels open', ({ left, right, viewportWidth, pointerEvents }) =>
      left >= 300 && viewportWidth - right >= 220 && pointerEvents === 'auto');
    assert(near(initial.top, 36) && near(initial.viewportHeight - initial.bottom, 24),
      `Expected borderless reader between 36px header and 24px status bar: ${JSON.stringify(initial)}`);
    const sameLayout = (a, b) => near(a.left, b.left) && near(a.right, b.right) && near(a.width, b.width);
    const zenLayout = (rect) => rect.width > initial.width + 350 &&
      near(rect.left, 36) && near(rect.width, rect.viewportWidth - 72);
    await clickButton('专注');
    const zen = await layout('Zen expands the reader to both 36px rails', zenLayout);
    await clickButton('专注');
    const restored = await layout('second Zen click restores both pane widths', (rect) => sameLayout(rect, initial));
    console.log(`PASS 专注 button: ${initial.width}px → ${zen.width}px → ${restored.width}px; reader spans header to status bar`);

    const leftOnly = (rect) => near(rect.left, initial.left) && near(rect.right, zen.right);
    const rightOnly = (rect) => near(rect.left, 36) && near(rect.right, initial.right);
    await clickButton('文章');
    await layout('active Articles stripe closes only the left pane', rightOnly);
    await clickButton('目录');
    await layout('both panels independently collapsed', zenLayout);
    await clickButton('文章');
    await layout('Articles stripe reopens only the left pane', leftOnly);
    await clickControl('textbox', '搜索标题或正文');
    await pageUntil('clicked search field has focus', async () =>
      (await ax()).some(({ role, properties }) => role?.value === 'textbox' &&
        properties?.some(({ name, value }) => name === 'focused' && value?.value === true)));
    await cdp.send('Input.insertText', { text: 'Looms' });
    await pageUntil('search filters the fixture list', async () => (await labels()).includes('未读 1 篇'));
    await clickButton('清空搜索');
    await article(articles.legacy);
    await clickButton('目录');
    await layout('Structure stripe reopens the right pane', (rect) => sameLayout(rect, initial));
    await clickButton('排序：最新优先');
    await layout('Sort overlay covers the reader', (rect) => rect.visibility === 'hidden');
    await pressEscape();
    await layout('Escape dismisses Sort and restores the reader', (rect) => rect.pointerEvents === 'auto');
    await clickButton('筛选');
    await pageUntil('Filters tool window opened', async () => (await labels()).includes('订阅筛选'));
    await clickButton('文章');
    await clickButton('收起左栏');
    await layout('left header minimize hides only Articles', rightOnly);
    await clickButton('文章');
    await layout('Articles stripe restores the default widths', (rect) => sameLayout(rect, initial));
    await clickButton('收起右栏');
    await layout('right header minimize hides only Structure', leftOnly);
    await clickButton('信息');
    await pageUntil('Details tool window shows reading metadata', async () => (await labels()).includes('文件名'));
    await clickButton('信息');
    await layout('clicking active Details stripe hides only the right pane', leftOnly);
    await clickButton('目录');
    await layout('switching tools preserves the panel widths', (rect) => sameLayout(rect, initial));
    console.log('PASS stripes and both minimize buttons collapse/restore independently; search click and Sort Escape work');

    const fromLeft = await dragSplitter(initial, 'left', 48);
    const resized = await dragSplitter(fromLeft, 'right', 44);
    await pageUntil('both drag widths persisted through kRPC', () => {
      const { preferences } = JSON.parse(readFileSync(join(data, 'FeedReader', 'state.json'), 'utf8'));
      return preferences?.leftPaneWidthDp === 368 && preferences?.rightPaneWidthDp === 284;
    });
    console.log('PASS both splitters cross the iframe, keep it visible, restore pointer input and persist the new widths');

    await article(articles.legacy, ({ theme }) => theme === 'rgb(255, 255, 255)');
    await clickButton('系统');
    await clickButton('浅色');
    await article(articles.legacy, ({ theme }) => theme === 'rgb(30, 31, 34)');
    await clickButton('深色');
    await article(articles.legacy, ({ theme }) => theme === 'rgb(255, 255, 255)');
    console.log('PASS IDEA Light / Dark reader canvas verified');

    await clickButton('下一篇');
    const math = await article(articles.math, (state) => state.math === 12);
    console.log(`PASS KaTeX rendered ${math.math} display formulas in the reader iframe`);

    // Start on the middle article so either navigation direction would change it.
    // Synthetic events go to the intended document without invoking browser-native F11.
    const beforeKeys = statSync(articles.math.path, { bigint: true });
    for (const inReader of [false, true]) {
      const surface = inReader ? 'reader iframe' : 'page';
      for (const key of ['z', 'a', '[', ']', 'j', 'k', '/', 'r', 't', 'F11']) {
        const passed = await ev(`(() => {
          const target = ${inReader ? 'document.querySelector("iframe").contentWindow' : 'window'};
          return target.document.body.dispatchEvent(new target.KeyboardEvent('keydown', {
            key: ${JSON.stringify(key)}, bubbles: true, cancelable: true, composed: true,
          }));
        })()`);
        assert(passed, `${surface} intercepted ${key}`);
        await afterPaint();
        assert(sameLayout(await frameGeometry(), resized), `${surface} ${key} changed the panes`);
        assert.equal((await reader())?.heading, articles.math.heading, `${surface} ${key} changed the article`);
        assert.equal(await ev('document.fullscreenElement === null'), true, `${surface} ${key} entered fullscreen`);
      }
    }
    assert(!existsSync(join(fixture, 'archived', articles.math.name)), 'An old key archived the article');
    assert.equal(statSync(articles.math.path, { bigint: true }).ino, beforeKeys.ino);
    console.log('PASS former shortcut keys are not intercepted in page or iframe; panes, article, fullscreen and archive unchanged');

    await clickButton('上一篇');
    await article(articles.legacy);
    await clickButton('下一篇');
    await article(articles.math);
    await clickButton('下一篇');
    const diagram = await article(articles.mermaid, (state) => {
      assert.equal(state.failures, 0, 'Valid Mermaid source fell back to an error panel');
      return state.diagrams.length === articles.mermaid.diagrams && state.diagrams.every(({ loaded }) => loaded);
    });
    for (const { url } of diagram.diagrams) {
      // The reader intentionally displays the generated <svg> as a blob-backed
      // image, without giving Mermaid SVG/styles access to the article DOM.
      const response = responses.get(url);
      assert.equal(response?.response.mimeType, 'image/svg+xml');
      const { body, base64Encoded } = await cdp.send('Network.getResponseBody', { requestId: response.requestId });
      const svg = base64Encoded ? Buffer.from(body, 'base64').toString() : body;
      assert.match(svg, /^<svg\b/);
      assert.match(svg, /fr-diagram-/);
    }
    console.log(`PASS Mermaid rendered ${diagram.diagrams.length} real <svg> image(s) with no fallback`);

    const zoomButton = await ev(`(() => {
      const frame = document.querySelector('iframe[src="/reader/reader.html"]');
      const button = frame.contentDocument.querySelector('.diagram-panel button');
      button.scrollIntoView({ block: 'center', behavior: 'instant' });
      const outer = frame.getBoundingClientRect();
      const inner = button.getBoundingClientRect();
      return { x: outer.left + inner.left + inner.width / 2, y: outer.top + inner.top + inner.height / 2 };
    })()`);
    const zoomOpen = () => ev(`document.querySelector('iframe').contentDocument.querySelector('dialog').open`);
    await click(zoomButton.x, zoomButton.y);
    await pageUntil('Mermaid zoom opens', zoomOpen);
    await pressEscape();
    await pageUntil('Escape dismisses Mermaid zoom', async () => !await zoomOpen());
    console.log('PASS Mermaid zoom opens by click and closes with native Escape');

    const original = statSync(articles.mermaid.path, { bigint: true });
    const bytes = readFileSync(articles.mermaid.path);
    const archived = join(fixture, 'archived', articles.mermaid.name);
    const checkMove = async (from, to) => {
      await pageUntil(`disk move to ${to}`, () => !existsSync(from) && existsSync(to));
      const moved = statSync(to, { bigint: true });
      assert.equal(moved.dev, original.dev);
      assert.equal(moved.ino, original.ino, 'Expected a rename, not a copy/delete');
      assert.deepEqual(readFileSync(to), bytes, 'Archive toggle changed the Markdown');
    };
    await clickButton('归档');
    await checkMove(articles.mermaid.path, archived);
    await clickButton('已归档 2');
    await article(articles.archived);
    await clickButton('下一篇');
    await article(articles.mermaid);
    await clickButton('取消归档');
    await checkMove(archived, articles.mermaid.path);
    await pageUntil('archived list shows 1 item after restore', async () => (await labels()).includes('已归档 1 篇'));
    console.log('PASS 归档 / 已归档 / 取消归档 clicks → kRPC → same-inode disk archive and restore');

    await cdp.send('Emulation.setDeviceMetricsOverride', {
      width: 760, height: initial.viewportHeight, deviceScaleFactor: 1, mobile: false,
    });
    await layout('narrow windows keep a useful reader area', (rect) => rect.viewportWidth === 760 && rect.width >= 350);
    await cdp.send('Emulation.clearDeviceMetricsOverride');
    await layout('expanding the window recovers saved pane sizes', (rect) =>
      rect.viewportWidth === initial.viewportWidth && sameLayout(rect, resized));
    console.log('PASS narrow window protects the reader without losing pane sizes');

    checkPage();
    console.log('PASS 0 uncaught page exceptions and 0 CSP violations');

    assert(feed.child.kill('SIGINT'), 'Failed to send SIGINT to feed');
    assert.deepEqual(await until('feed exits after SIGINT', () => feed.exit, { ms: 6_000 }), { code: 0, signal: null });
    await until('feed loopback port released', () => connectionRefused(Number(launch.port)), { ms: 3_000 });
    checkPage();
    console.log('PASS feed web SIGINT → exit 0 and TCP port released');
  } catch (error) {
    if (lastReader) console.error('Last reader state:', JSON.stringify(lastReader));
    if (errors.length) console.error('Browser console errors:', JSON.stringify(errors.slice(-15)));
    try { console.error('Compose labels:', JSON.stringify((await labels()).slice(0, 75))); } catch { /* Browser exited */ }
    throw error;
  }
}

try {
  await smoke();
} catch (error) {
  console.error(error);
  for (const { child, stdout, stderr } of children) {
    const log = `${stdout}${stderr}`.replace(/ticket=[0-9a-f]{64}/g, 'ticket=[redacted]').trim();
    if (log) console.error(`${child.spawnfile} log:\n${log}`);
  }
  process.exitCode = 1;
} finally {
  // Signal handlers above are the JS equivalent of a shell trap; always reap the
  // spawned leaders and check their private groups before removing the work dir.
  try {
    if (cdp) {
      try { await cdp.send('Browser.close', {}, 1_000); } catch { /* Fall back to group cleanup. */ }
      cdp.close();
    }
    for (const run of [...children].reverse()) {
      try {
        if (run.child.spawnfile === 'google-chrome' && !run.exit && cdp) {
          await until('Chrome graceful shutdown', () => run.exit, { ms: 3_000, signal: null }).catch(() => {});
        }
        if (groupSignal(run, 'SIGTERM')) {
          await until('private child group exited', () => !groupSignal(run, 0), { ms: 3_000, signal: null })
            .catch(() => groupSignal(run, 'SIGKILL'));
          await until('private child group cleaned', () => !groupSignal(run, 0), { ms: 3_000, signal: null });
        }
      } catch (error) {
        console.error(error);
        process.exitCode = 1;
      }
    }
  } catch (error) {
    console.error(error);
    process.exitCode = 1;
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
  if (!process.exitCode && !stop.signal.aborted) console.log('PASS Headless Chrome exited and all temporary files were removed');
  if (stop.signal.aborted) process.exitCode = 1;
}
