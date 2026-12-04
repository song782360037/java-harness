/** 沙箱 HTML 预览统一安全策略与存储垫片（绝不附带 allow-same-origin）。 */
export const HTML_PREVIEW_SANDBOX =
  'allow-scripts allow-forms allow-modals allow-downloads allow-popups allow-popups-to-escape-sandbox'

const HTML_FILE_RE = /\.(html?|xhtml)$/i
const HTML_LANG_RE = /^(html?|xhtml)$/i
const HEAD_ANCHOR = /<head\b[^>]*>/i
const HTML_ANCHOR = /<html\b[^>]*>/i
const DOCTYPE_ANCHOR = /^\s*<!doctype[^>]*>/i
const FULL_DOC_HINT = /<(?:!doctype|html|body)\b/i

const PREVIEW_STORAGE_SHIM = `<script>
(function () {
  function shimStorage(name) {
    try {
      var s = window[name];
      if (s) { s.setItem('__hp_probe__', '1'); s.removeItem('__hp_probe__'); return; }
    } catch (e) {}
    try {
      var bag = Object.create(null);
      var mock = {
        get length() { return Object.keys(bag).length; },
        key: function (i) { var ks = Object.keys(bag); return i >= 0 && i < ks.length ? ks[i] : null; },
        getItem: function (k) { k = String(k); return Object.prototype.hasOwnProperty.call(bag, k) ? bag[k] : null; },
        setItem: function (k, v) { bag[String(k)] = String(v); },
        removeItem: function (k) { delete bag[String(k)]; },
        clear: function () { bag = Object.create(null); }
      };
      Object.defineProperty(window, name, { configurable: true, enumerable: true, get: function () { return mock; } });
    } catch (e) {}
  }
  shimStorage('localStorage');
  shimStorage('sessionStorage');
})();
</script>`

export function isHtmlFilePath(path: string | null | undefined): boolean {
  if (!path) return false
  return HTML_FILE_RE.test(path.trim())
}

export function isHtmlCodeLanguage(lang: string | null | undefined): boolean {
  if (!lang) return false
  return HTML_LANG_RE.test(lang.trim())
}

/** 包装局部 HTML 片段并注入沙箱存储垫片，避免不透明源下访问 localStorage/sessionStorage 报错。 */
export function prepareHtmlForPreview(raw: string): string {
  const source = raw || ''
  if (!source.trim()) {
    return '<!doctype html><html><head><meta charset="utf-8"></head><body></body></html>'
  }
  const doc = FULL_DOC_HINT.test(source)
    ? source
    : `<!doctype html>\n<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head><body>\n${source}\n</body></html>`

  const head = HEAD_ANCHOR.exec(doc)
  if (head) {
    const pos = head.index + head[0].length
    return `${doc.slice(0, pos)}\n${PREVIEW_STORAGE_SHIM}${doc.slice(pos)}`
  }
  const htmlTag = HTML_ANCHOR.exec(doc)
  if (htmlTag) {
    const pos = htmlTag.index + htmlTag[0].length
    return `${doc.slice(0, pos)}\n${PREVIEW_STORAGE_SHIM}${doc.slice(pos)}`
  }
  const doctype = DOCTYPE_ANCHOR.exec(doc)
  if (doctype) {
    const pos = doctype.index + doctype[0].length
    return `${doc.slice(0, pos)}\n${PREVIEW_STORAGE_SHIM}${doc.slice(pos)}`
  }
  return `${PREVIEW_STORAGE_SHIM}\n${doc}`
}

export function downloadHtmlFile(filename: string, content: string): void {
  const safeName = filename.replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_').trim() || 'preview.html'
  const finalName = isHtmlFilePath(safeName) ? safeName : `${safeName}.html`
  const url = URL.createObjectURL(new Blob([content], { type: 'text/html;charset=utf-8' }))
  const link = document.createElement('a')
  link.href = url
  link.download = finalName
  document.body.appendChild(link)
  link.click()
  link.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}
