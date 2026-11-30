import createDOMPurify from 'dompurify';
import hljs from 'highlight.js';
import katex from 'katex';
import MarkdownIt from 'markdown-it';

const htmlTags = `a abbr b blockquote br caption code dd del details div dl dt em
  h1 h2 h3 h4 h5 h6 hr i img kbd li mark ol p pre s samp small span strong sub summary sup
  table tbody td th thead tr ul`;
const mathTags = `math semantics annotation maction menclose merror mfrac mi mmultiscripts mn mo mover mpadded
  mphantom mprescripts mroot mrow ms mspace msqrt mstyle msub msubsup msup mtable mtd mtext mtr munder
  munderover none svg path line`;
const mathAttributes = `accent accentunder columnalign columnlines columnspacing depth display
  displaystyle encoding fence height largeop linethickness lspace mathbackground mathcolor mathsize
  mathvariant maxsize minsize movablelimits notation rowalign rowlines rowspacing rspace scriptlevel
  separator stretchy symmetric voffset width xmlns d viewbox preserveaspectratio x1 x2 y1 y2
  fill stroke stroke-width`;
const sanitizeOptions = {
  ALLOWED_TAGS: `${htmlTags} ${mathTags}`.split(/\s+/),
  ALLOWED_ATTR: `alt class colspan href open rowspan src start style title aria-hidden data-mermaid-source ${mathAttributes}`.split(/\s+/),
  ALLOW_ARIA_ATTR: false,
  ALLOW_DATA_ATTR: false,
  FORBID_TAGS: ['iframe', 'object', 'embed', 'script', 'style', 'template'],
  ADD_FORBID_CONTENTS: ['iframe', 'object', 'embed', 'script', 'style', 'template'],
  RETURN_DOM_FRAGMENT: true,
};
const numericStyle = /^(?:border-(?:(?:top|right|bottom)-)?width|bottom|height|left|margin(?:-top|-right|-bottom|-left)?|min-width|padding-left|top|vertical-align|width)\s*:\s*(?:-?(?:\d+(?:\.\d+)?|\.\d+)(?:em|ex|px|%)?)(?:\s+-?(?:\d+(?:\.\d+)?|\.\d+)(?:em|ex|px|%)?){0,3}$/i;
const colorStyle = /^(?:background-color|border-color|color)\s*:\s*(?:#[\da-f]{3,8}|[a-z]+)$/i;
const borderStyle = /^border(?:-right)?-style\s*:\s*(?:solid|dashed|dotted)$/i;
const localPaint = /^(?:#[\da-f]{3,8}|[a-z]+)$/i;

function safeStyles(value, tag) {
  return value.split(';').map((declaration) => declaration.trim()).filter((declaration) => {
    if (tag === 'td' || tag === 'th') return /^text-align\s*:\s*(?:left|right|center)$/i.test(declaration);
    return tag === 'span' && (
      numericStyle.test(declaration) || colorStyle.test(declaration) || borderStyle.test(declaration) ||
      /^position\s*:\s*relative$/i.test(declaration)
    );
  }).join(';');
}

function isAllowedHref(value) {
  if (value.startsWith('#')) return true;
  try {
    return /^https?:\/\//i.test(value) && ['http:', 'https:'].includes(new URL(value).protocol);
  } catch {
    return false;
  }
}

function inlineMath(state, silent) {
  const { pos: start, src, posMax } = state;
  if (src[start] !== '$' || src[start - 1] === '$' || /[\s$]/u.test(src[start + 1] ?? ' ')) return false;

  for (let end = start + 1; end < Math.min(posMax, start + 4096); end++) {
    const char = src[end];
    if (char === '\n' || char === '`') return false;
    if (char === '\\') {
      end++;
      continue;
    }
    if (char !== '$') continue;
    if (/[\s$]/u.test(src[end - 1]) || /[$0-9]/u.test(src[end + 1] ?? '')) return false;
    if (!silent) {
      const token = state.push('math_inline', 'span', 0);
      token.content = src.slice(start + 1, end);
      token.markup = src.slice(start, end + 1);
    }
    state.pos = end + 1;
    return true;
  }
  return false;
}

function blockMath(state, start, end, silent) {
  const lineText = (line) => state.src.slice(state.bMarks[line] + state.tShift[line], state.eMarks[line]);
  if (state.sCount[start] - state.blkIndent >= 4) return false;
  const first = lineText(start);
  if (!first.startsWith('$$') || first[2] === '$') return false;
  const closing = /(?<![\\$])\$\$[ \t]*$/u;
  let last = start;
  let tail = first.slice(2);
  let match = closing.exec(tail);
  if (!match && tail.includes('$$')) return false;
  while (!match) {
    if (++last >= end || state.isEmpty(last) || state.sCount[last] < state.blkIndent) return false;
    tail = lineText(last);
    if (/^(?:`{3,}|~{3,})/.test(tail)) return false;
    match = closing.exec(tail);
  }
  if (silent) return true;

  const source = state.getLines(start, last + 1, state.sCount[start], false).trim();
  const token = state.push('math_block', 'div', 0);
  token.block = true;
  token.map = [start, last + 1];
  token.content = source.slice(2, -2);
  token.markup = source;
  state.line = last + 1;
  return true;
}

function mathRenderer(escapeHtml, displayMode) {
  return (tokens, index) => {
    const { content, markup } = tokens[index];
    try {
      return katex.renderToString(content, {
        displayMode, strict: 'ignore', trust: false, throwOnError: true,
        maxExpand: 1000, maxSize: 50,
      }) + (displayMode ? '\n' : '');
    } catch {
      const tag = displayMode ? 'div' : 'span';
      return `<${tag} class="math-error" title="公式无法渲染">${escapeHtml(markup)}</${tag}>`;
    }
  };
}

function createMarkdown() {
  const md = new MarkdownIt({
    html: true,
    linkify: true,
    highlight(source, language) {
      // Unknown or very long snippets are still rendered verbatim and remain copyable.
      if (!language || source.length > 50_000 || !hljs.getLanguage(language)) return '';
      try {
        return hljs.highlight(source, { language, ignoreIllegals: true }).value;
      } catch {
        return '';
      }
    },
  });
  const { escapeHtml } = md.utils;
  md.inline.ruler.after('backticks', 'math_inline', inlineMath);
  md.block.ruler.after('fence', 'math_block', blockMath, { alt: ['paragraph', 'reference', 'blockquote', 'list'] });
  md.renderer.rules.math_inline = mathRenderer(escapeHtml, false);
  md.renderer.rules.math_block = mathRenderer(escapeHtml, true);

  const fence = md.renderer.rules.fence;
  md.renderer.rules.fence = (tokens, index, options, env, self) => {
    const token = tokens[index];
    if (token.info.trim().split(/\s+/u)[0].toLowerCase() === 'mermaid') {
      const sourceIndex = env.mermaidSources.push(token.content) - 1;
      return `<div class="mermaid-block" data-mermaid-source="${sourceIndex}"></div>\n`;
    }
    return fence(tokens, index, options, env, self);
  };
  return md;
}

function headingText(node) {
  if (node.nodeType === 3) return node.textContent;
  if (node.nodeType !== 1) return '';
  if (node.matches('img')) return node.getAttribute('alt') ?? '';
  if (node.matches('br')) return ' ';
  if (node.matches('.katex')) return node.querySelector('annotation')?.textContent ?? node.textContent;
  return [...node.childNodes].map(headingText).join('');
}

function addHeadings(fragment) {
  const used = new Set();
  const nextSuffix = new Map();
  return [...fragment.querySelectorAll('h1,h2,h3,h4,h5,h6')].map((heading) => {
    const text = headingText(heading).trim().replace(/\s+/gu, ' ');
    const slug = text.toLowerCase().normalize('NFC').replace(/[^\p{L}\p{N}\p{M}_\s-]/gu, '').trim()
      .replace(/\s+/gu, '-') || 'section';
    let id = slug;
    let suffix = nextSuffix.get(slug) ?? 1;
    while (used.has(id)) id = `${slug}-${suffix++}`;
    nextSuffix.set(slug, suffix);
    used.add(id);
    heading.id = id;
    return { id, level: Number(heading.localName[1]), text };
  });
}

/** Create a deterministic Markdown → { html, headings } function for an injected DOM. */
export function createMarkdownRenderer(window) {
  const md = createMarkdown();
  const purify = createDOMPurify(window);
  purify.addHook('uponSanitizeAttribute', (node, data) => {
    const { attrName: name, attrValue: value } = data;
    const tag = node.localName;
    if (name === 'href') data.keepAttr = tag === 'a' && isAllowedHref(value);
    if (name === 'src') {
      data.keepAttr = tag === 'img' && /^data:image\/(?:png|jpe?g|gif|webp|avif);base64,[a-z\d+/]+=*$/i.test(value);
    }
    if (name === 'style') {
      data.attrValue = safeStyles(value, tag);
      data.keepAttr = data.attrValue.length > 0;
    }
    if (name === 'fill' || name === 'stroke') data.keepAttr = localPaint.test(value);
    if (name === 'data-mermaid-source') data.keepAttr = tag === 'div' && /^\d+$/.test(value);
  });
  return (markdown) => {
    const frontmatter = /^\uFEFF?---[ \t]*\r?\n((?:[^\n]*\n)*?)---[ \t]*(?:\r?\n|$)/.exec(markdown);
    const body = frontmatter && /^[\w-]+[ \t]*:/m.test(frontmatter[1])
      ? markdown.slice(frontmatter[0].length) : markdown;
    const mermaidSources = [];
    const fragment = purify.sanitize(md.render(body, { mermaidSources }), sanitizeOptions);
    // Mermaid arrows and HTML-like labels can look like markup to DOMPurify.
    // Sanitize the placeholder index, then set the original as inert DOM data.
    for (const block of fragment.querySelectorAll('div[data-mermaid-source]')) {
      const source = mermaidSources[Number(block.dataset.mermaidSource)];
      if (source === undefined) block.removeAttribute('data-mermaid-source');
      else block.setAttribute('data-mermaid-source', source);
    }
    const headings = addHeadings(fragment);
    const container = window.document.createElement('div');
    container.append(fragment);
    return { html: container.innerHTML, headings };
  };
}
