import mermaid from 'mermaid';
import { createMarkdownRenderer } from './markdown-pipeline.js';
import './reader.css';

const renderMarkdown = createMarkdownRenderer(window);
const root = document.documentElement;
const scroller = document.scrollingElement ?? root;
const article = document.querySelector('.article');
const workbench = document.querySelector('.diagram-workbench');
const dialog = document.querySelector('.diagram-dialog');
const zoomViewport = dialog.querySelector('.diagram-dialog-viewport');
const zoomStage = dialog.querySelector('.diagram-dialog-stage');
const zoomImage = dialog.querySelector('img');
const zoomControls = dialog.querySelector('.diagram-zoom-controls');
const systemDark = window.matchMedia('(prefers-color-scheme: dark)');
const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)');
const origin = window.location.origin;

const themes = new Set(['light', 'dark', 'system']);
const progressInterval = 250;
const secureMermaidKeys = Object.keys(mermaid.mermaidAPI.getSiteConfig());
let themePreference = 'system';
let theme;
let current;
let progressTimer;
let diagramJob = Promise.resolve();
let diagramRevision = 0;
let zoomSource;
let zoomFitWidth;
let zoomScale = 1;

function post(message) {
  if (origin !== 'null' && window.parent !== window) window.parent.postMessage(message, origin);
}

function scrollRange() {
  return Math.max(0, scroller.scrollHeight - root.clientHeight);
}

function queueProgress() {
  if (progressTimer !== undefined || !current || current.restoreRatio !== null) return;
  progressTimer = window.setTimeout(() => {
    progressTimer = undefined;
    if (!current || current.restoreRatio !== null) return;
    const range = scrollRange();
    const ratio = range > 0 ? clamp(scroller.scrollTop / range, 0, 1) : 0;
    if (ratio === current.lastReportedRatio) return;
    current.lastReportedRatio = ratio;
    post({ type: 'scrollProgress', id: current.id, ratio });
  }, progressInterval);
}

function clamp(value, min, max) {
  return Math.min(max, Math.max(min, value));
}

function restoreScroll(state) {
  if (current !== state || state.restoreRatio === null) return;
  scroller.scrollTop = state.restoreRatio * scrollRange();
}

function commitScroll() {
  if (current) current.restoreRatio = null;
  queueProgress();
}

function applyStyle({ theme: preferred, fontSize }) {
  if (themes.has(preferred)) themePreference = preferred;
  if (typeof fontSize === 'number' && Number.isFinite(fontSize)) {
    root.style.setProperty('--body-size', `${clamp(fontSize, 12, 36)}px`);
  }
  const next = themePreference === 'system' ? (systemDark.matches ? 'dark' : 'light') : themePreference;
  if (theme === next) return false;
  root.dataset.theme = theme = next;
  return true;
}

function button(label) {
  const node = document.createElement('button');
  node.type = 'button';
  node.textContent = label;
  return node;
}

function addCodeControls(pre) {
  const code = pre.firstElementChild;
  if (!code?.matches('code')) return;
  const wrapper = document.createElement('div');
  wrapper.className = 'code-panel';
  const bar = document.createElement('div');
  bar.className = 'code-panel-bar';
  const label = document.createElement('span');
  const language = [...code.classList].find((name) => name.startsWith('language-'));
  label.textContent = language?.slice('language-'.length) || '代码';
  const copy = button('复制');
  copy.setAttribute('aria-label', '复制代码');
  const feedback = document.createElement('span');
  feedback.className = 'visually-hidden';
  feedback.setAttribute('role', 'status');
  bar.append(label, copy, feedback);
  let reset;
  copy.addEventListener('click', async () => {
    try {
      await copyText(code.textContent);
      copy.textContent = feedback.textContent = '已复制';
    } catch {
      copy.textContent = '复制失败';
      feedback.textContent = '复制失败，请手动选中';
    }
    window.clearTimeout(reset);
    reset = window.setTimeout(() => { copy.textContent = '复制'; }, 1800);
  });
  pre.replaceWith(wrapper);
  wrapper.append(bar, pre);
}

async function copyText(text) {
  if (navigator.clipboard) {
    try {
      await navigator.clipboard.writeText(text);
      return;
    } catch {
      // A same-origin iframe may still be denied clipboard permissions by its host.
    }
  }
  const previousFocus = document.activeElement;
  const field = document.createElement('textarea');
  field.className = 'visually-hidden';
  field.readOnly = true;
  field.value = text;
  document.body.append(field);
  try {
    field.select();
    if (!document.execCommand('copy')) throw new Error('Clipboard unavailable');
  } finally {
    field.remove();
    previousFocus?.focus({ preventScroll: true });
  }
}

function replaceDiagram(diagram, content, url) {
  if (diagram.url) URL.revokeObjectURL(diagram.url);
  diagram.url = url;
  diagram.block.replaceChildren(content);
}

function showDiagram(diagram, svg, serial) {
  // SVG image mode does not execute SVG scripts or load SVG subresources, and keeps
  // Mermaid's styles and internal IDs isolated from the article and zoom dialog.
  const parsed = new DOMParser().parseFromString(svg, 'text/html').body.firstElementChild;
  if (parsed?.namespaceURI !== 'http://www.w3.org/2000/svg' || parsed.localName !== 'svg') {
    throw new Error('Expected a Mermaid SVG');
  }
  const markup = new XMLSerializer().serializeToString(parsed);
  const url = URL.createObjectURL(new Blob([markup], { type: 'image/svg+xml;charset=utf-8' }));
  const viewport = document.createElement('div');
  viewport.className = 'diagram-viewport';
  const image = document.createElement('img');
  image.alt = `Mermaid 图表 ${serial}`;
  const box = parsed.getAttribute('viewBox')?.trim().split(/[\s,]+/u).map(Number);
  if (box?.length === 4 && box.slice(2).every((size) => Number.isFinite(size) && size > 0)) {
    image.width = Math.ceil(box[2]);
    image.height = Math.ceil(box[3]);
  }
  image.src = url;
  image.addEventListener('error', () => {
    if (diagram.url === url && diagram.block.isConnected) showDiagramError(diagram);
  }, { once: true });
  viewport.append(image);
  const zoom = button('放大');
  zoom.setAttribute('aria-label', `放大查看 ${image.alt}`);
  zoom.addEventListener('click', () => openZoom(image));
  const panel = document.createElement('div');
  panel.className = 'diagram-panel';
  panel.append(viewport, zoom);
  replaceDiagram(diagram, panel, url);
}

function showDiagramError(diagram) {
  const panel = document.createElement('div');
  const notice = document.createElement('p');
  notice.className = 'diagram-error';
  notice.textContent = '此图表无法渲染，以下为原始 Mermaid 源码。';
  const pre = document.createElement('pre');
  const code = document.createElement('code');
  code.className = 'language-mermaid';
  code.textContent = diagram.source;
  pre.append(code);
  panel.append(notice, pre);
  addCodeControls(pre);
  replaceDiagram(diagram, panel);
}

function frame() {
  return new Promise((resolve) => window.requestAnimationFrame(resolve));
}

function initializeMermaid() {
  mermaid.initialize({
    startOnLoad: false,
    securityLevel: 'strict',
    theme: theme === 'dark' ? 'dark' : 'default',
    fontFamily: getComputedStyle(root).fontFamily,
    htmlLabels: false,
    suppressErrorRendering: true,
    secure: secureMermaidKeys,
  });
}

function scheduleDiagrams(state) {
  const revision = ++diagramRevision;
  const active = () => current === state && revision === diagramRevision;
  diagramJob = diagramJob.then(async () => {
    if (!active()) return;
    if (state.diagrams.length) {
      initializeMermaid();
      for (const [index, diagram] of state.diagrams.entries()) {
        if (!active()) return;
        // Yield a frame between blocks so the article can paint and accept input.
        await frame();
        if (!active()) return;
        try {
          const { svg } = await mermaid.render(`fr-diagram-${revision}-${index}`, diagram.source, workbench);
          if (active()) showDiagram(diagram, svg, index + 1);
        } catch {
          if (active()) showDiagramError(diagram);
        } finally {
          workbench.replaceChildren();
        }
      }
    }
    if (state.restoreRatio !== null) await document.fonts?.ready;
  }).catch(() => {
    if (active()) state.diagrams.filter((diagram) => !diagram.url).forEach(showDiagramError);
  }).finally(() => {
    if (!active()) return;
    restoreScroll(state);
    commitScroll();
  });
}

function fitZoom() {
  const { paddingInlineStart, paddingInlineEnd, paddingBlockStart, paddingBlockEnd } = getComputedStyle(zoomStage);
  const availableWidth = Math.max(1, zoomViewport.clientWidth - parseFloat(paddingInlineStart) - parseFloat(paddingInlineEnd));
  const availableHeight = Math.max(1, zoomViewport.clientHeight - parseFloat(paddingBlockStart) - parseFloat(paddingBlockEnd));
  const width = Number(zoomSource.getAttribute('width')) || zoomSource.naturalWidth || availableWidth;
  const height = Number(zoomSource.getAttribute('height')) || zoomSource.naturalHeight || availableHeight;
  // 100% fits the entire diagram without stretching small diagrams.
  zoomFitWidth = Math.max(1, Math.floor(Math.min(width, availableWidth, availableHeight * width / height)));
}

function updateZoom(preserveCenter = false) {
  const { scrollLeft, scrollTop, clientWidth, clientHeight, scrollWidth, scrollHeight } = zoomViewport;
  zoomImage.style.width = `${Math.round(zoomFitWidth * zoomScale)}px`;
  if (preserveCenter && scrollWidth && scrollHeight) {
    // Keep the same part of a large diagram in view while the scrollable stage grows.
    zoomViewport.scrollTo(
      (scrollLeft + clientWidth / 2) / scrollWidth * zoomViewport.scrollWidth - zoomViewport.clientWidth / 2,
      (scrollTop + clientHeight / 2) / scrollHeight * zoomViewport.scrollHeight - zoomViewport.clientHeight / 2,
    );
  }
  zoomControls.querySelector('[data-zoom="reset"]').textContent = `${Math.round(zoomScale * 100)}%`;
  zoomControls.querySelector('[data-zoom="out"]').disabled = zoomScale <= 0.5;
  zoomControls.querySelector('[data-zoom="in"]').disabled = zoomScale >= 4;
}

function openZoom(image) {
  zoomSource = image;
  zoomImage.src = image.src;
  zoomImage.alt = image.alt;
  zoomScale = 1;
  dialog.showModal();
  fitZoom();
  updateZoom();
  zoomViewport.scrollTo(0, 0);
}

zoomControls.addEventListener('click', (event) => {
  const action = event.target.closest('button')?.dataset.zoom;
  if (!action) return;
  zoomScale = action === 'reset' ? 1 : clamp(zoomScale + (action === 'in' ? 0.25 : -0.25), 0.5, 4);
  updateZoom(true);
});
dialog.querySelector('.diagram-dialog-close').addEventListener('click', () => dialog.close());
dialog.addEventListener('close', () => {
  if (dialog.open) return;
  zoomImage.removeAttribute('src');
  zoomImage.style.removeProperty('width');
  zoomSource = undefined;
});

function setArticle(message) {
  const { id, markdown, initialScrollRatio } = message;
  if ((typeof id !== 'string' && typeof id !== 'number') || typeof markdown !== 'string') return;
  if (dialog.open) dialog.close();
  current?.diagrams.forEach(({ url }) => { if (url) URL.revokeObjectURL(url); });
  window.clearTimeout(progressTimer);
  progressTimer = undefined;
  applyStyle(message);

  const { html, headings } = renderMarkdown(markdown);
  article.innerHTML = html;
  article.querySelectorAll('pre').forEach(addCodeControls);
  article.querySelectorAll('table').forEach((table) => {
    const wrapper = document.createElement('div');
    wrapper.className = 'table-scroll';
    wrapper.tabIndex = 0;
    wrapper.setAttribute('role', 'region');
    wrapper.setAttribute('aria-label', '表格');
    table.replaceWith(wrapper);
    wrapper.append(table);
  });
  const diagrams = [...article.querySelectorAll('div.mermaid-block[data-mermaid-source]')].map((block) => {
    const source = block.dataset.mermaidSource;
    block.removeAttribute('data-mermaid-source');
    const notice = document.createElement('p');
    notice.className = 'diagram-status';
    notice.textContent = '正在渲染 Mermaid 图表…';
    block.replaceChildren(notice);
    return { block, source };
  });
  current = {
    id,
    restoreRatio: Number.isFinite(initialScrollRatio) ? clamp(initialScrollRatio, 0, 1) : 0,
    diagrams,
    headings: new Map([...article.querySelectorAll('h1,h2,h3,h4,h5,h6')].map((node) => [node.id, node])),
  };
  restoreScroll(current);
  post({ type: 'headings', id, headings });
  scheduleDiagrams(current);
}

function scrollToHeading(id) {
  const heading = current?.headings.get(id);
  if (!heading) return;
  commitScroll();
  const margin = Number.parseFloat(getComputedStyle(heading).scrollMarginTop) || 0;
  const top = scroller.scrollTop + heading.getBoundingClientRect().top - margin;
  window.scrollTo({ top: clamp(top, 0, scrollRange()), behavior: reduceMotion.matches ? 'instant' : 'smooth' });
}

function handleLink(event) {
  const link = event.target.closest('a[href]');
  if (!link || (event.type === 'auxclick' && event.button !== 1)) return;
  event.preventDefault();
  const href = link.getAttribute('href');
  if (href.startsWith('#')) {
    let id = href.slice(1);
    try { id = decodeURIComponent(id); } catch { /* Use the literal fragment. */ }
    scrollToHeading(id);
    return;
  }
  try {
    const url = new URL(href);
    if (url.protocol === 'https:' || url.protocol === 'http:') post({ type: 'openExternalUrl', url: url.href });
  } catch { /* No navigation for other link forms. */ }
}
article.addEventListener('click', handleLink);
article.addEventListener('auxclick', handleLink);

window.addEventListener('message', (event) => {
  if (origin === 'null' || event.origin !== origin || event.source !== window.parent) return;
  const message = event.data;
  if (!message || typeof message !== 'object') return;
  switch (message.type) {
    case 'setArticle':
      setArticle(message);
      break;
    case 'scrollToHeading':
      scrollToHeading(message.headingId);
      break;
    case 'setStyle':
    case 'setTheme':
    case 'setFontSize':
      if (applyStyle(message) && current) {
        if (dialog.open) dialog.close();
        scheduleDiagrams(current);
      }
      break;
    case 'setOccluded':
      if (typeof message.occluded === 'boolean') {
        if (message.occluded && dialog.open) dialog.close();
        article.inert = message.occluded;
        root.toggleAttribute('data-occluded', message.occluded);
      }
      break;
  }
});

window.addEventListener('scroll', queueProgress, { passive: true });
window.addEventListener('resize', () => {
  queueProgress();
  if (!dialog.open) return;
  fitZoom();
  updateZoom(true);
});
window.addEventListener('wheel', commitScroll, { passive: true });
window.addEventListener('touchmove', commitScroll, { passive: true });
window.addEventListener('pointerdown', commitScroll, { passive: true });
// Commit native keyboard scrolling before the initial scroll restore can override it.
window.addEventListener('keydown', (event) => {
  if (['ArrowDown', 'ArrowUp', 'PageDown', 'PageUp', 'Home', 'End', ' '].includes(event.key)) commitScroll();
});
systemDark.addEventListener('change', () => {
  if (applyStyle({}) && current) {
    if (dialog.open) dialog.close();
    scheduleDiagrams(current);
  }
});
applyStyle({});
initializeMermaid();
post({ type: 'ready' });
