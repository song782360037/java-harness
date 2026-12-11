// 基于 Electron webContents.debugger 的原生 CDP 驱动：
// 提供隔离世界 Snapshot + 稳定 @eN 短引用、单/多步批量动作、截图、受控 eval、Console/Network 采集与弹窗防死锁。

const DEFAULT_CDP_TIMEOUT_MS = 15_000
const DEFAULT_EVAL_TIMEOUT_MS = 5_000
const MAX_CONSOLE_ENTRIES = 120
const MAX_NETWORK_ENTRIES = 120
const MAX_SNAPSHOT_CHARS = 16_000
const MAX_EVAL_OUTPUT_CHARS = 16_000
const MAX_BATCH_STEPS = 10
const ISOLATED_WORLD_NAME = 'harness-browser-world'

const SPECIAL_KEYS = Object.freeze({
  Enter: { key: 'Enter', code: 'Enter', windowsVirtualKeyCode: 13, text: '\r' },
  Tab: { key: 'Tab', code: 'Tab', windowsVirtualKeyCode: 9 },
  Escape: { key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27 },
  Esc: { key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27 },
  Backspace: { key: 'Backspace', code: 'Backspace', windowsVirtualKeyCode: 8 },
  Delete: { key: 'Delete', code: 'Delete', windowsVirtualKeyCode: 46 },
  Space: { key: ' ', code: 'Space', windowsVirtualKeyCode: 32, text: ' ' },
  ArrowUp: { key: 'ArrowUp', code: 'ArrowUp', windowsVirtualKeyCode: 38 },
  ArrowDown: { key: 'ArrowDown', code: 'ArrowDown', windowsVirtualKeyCode: 40 },
  ArrowLeft: { key: 'ArrowLeft', code: 'ArrowLeft', windowsVirtualKeyCode: 37 },
  ArrowRight: { key: 'ArrowRight', code: 'ArrowRight', windowsVirtualKeyCode: 39 },
  Home: { key: 'Home', code: 'Home', windowsVirtualKeyCode: 36 },
  End: { key: 'End', code: 'End', windowsVirtualKeyCode: 35 },
  PageUp: { key: 'PageUp', code: 'PageUp', windowsVirtualKeyCode: 33 },
  PageDown: { key: 'PageDown', code: 'PageDown', windowsVirtualKeyCode: 34 },
})

const MODIFIER_BITS = Object.freeze({
  alt: 1,
  option: 1,
  ctrl: 2,
  control: 2,
  meta: 4,
  cmd: 4,
  command: 4,
  shift: 8,
})

function sleep(ms, signal) {
  if (ms <= 0) return Promise.resolve()
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(abortError(signal))
      return
    }
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    const onAbort = () => {
      clearTimeout(timer)
      reject(abortError(signal))
    }
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

function abortError(signal) {
  if (signal?.reason instanceof Error) return signal.reason
  const err = new Error(typeof signal?.reason === 'string' && signal.reason ? signal.reason : '操作已中止')
  err.code = 'ABORTED'
  return err
}

function withTimeout(promise, ms, label, signal) {
  if (signal?.aborted) return Promise.reject(abortError(signal))
  return new Promise((resolve, reject) => {
    let settled = false
    const timer = setTimeout(() => {
      if (settled) return
      settled = true
      signal?.removeEventListener('abort', onAbort)
      const err = new Error(`${label} 超时（>${ms}ms）`)
      err.code = 'CDP_TIMEOUT'
      reject(err)
    }, ms)
    const onAbort = () => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      reject(abortError(signal))
    }
    signal?.addEventListener('abort', onAbort, { once: true })
    Promise.resolve(promise).then(
      value => {
        if (settled) return
        settled = true
        clearTimeout(timer)
        signal?.removeEventListener('abort', onAbort)
        resolve(value)
      },
      error => {
        if (settled) return
        settled = true
        clearTimeout(timer)
        signal?.removeEventListener('abort', onAbort)
        reject(error)
      },
    )
  })
}

/** 解析组合键字符串（如 "Control+a"、"Enter"、"Shift+Tab"）。 */
export function parseKeyChord(rawKey) {
  const text = String(rawKey ?? '').trim()
  if (!text) throw new Error('按键名称不能为空')
  const parts = text.split('+').map(part => part.trim()).filter(Boolean)
  let modifiers = 0
  let mainKey = parts[parts.length - 1]
  for (let i = 0; i < parts.length - 1; i++) {
    const bit = MODIFIER_BITS[parts[i].toLowerCase()]
    if (!bit) throw new Error(`不支持的修饰键：${parts[i]}`)
    modifiers |= bit
  }
  const special = SPECIAL_KEYS[mainKey]
  if (special) {
    return {
      modifiers,
      key: special.key,
      code: special.code,
      windowsVirtualKeyCode: special.windowsVirtualKeyCode,
      text: modifiers === 0 ? special.text : undefined,
    }
  }
  if (mainKey.length === 1) {
    const upper = mainKey.toUpperCase()
    const code = /^[A-Z]$/.test(upper)
      ? `Key${upper}`
      : /^[0-9]$/.test(upper)
        ? `Digit${upper}`
        : ''
    return {
      modifiers,
      key: mainKey,
      code,
      windowsVirtualKeyCode: upper.charCodeAt(0),
      text: modifiers === 0 || modifiers === 8 ? mainKey : undefined,
    }
  }
  return { modifiers, key: mainKey, code: mainKey, windowsVirtualKeyCode: 0 }
}

/**
 * 隔离世界内执行的页面快照提取脚本：
 * - 不修改页面 DOM 属性，避免污染 React/Vue 状态或触发页面 MutationObserver；
 * - 将稳定元素引用保存在隔离世界全局 Map 中（按 snapshotId 索引），供后续点击/填写/上传复用。
 */
function buildSnapshotScript({ snapshotId, interactiveOnly, rootRef, maxChars }) {
  const cfg = JSON.stringify({ snapshotId, interactiveOnly: !!interactiveOnly, rootRef: rootRef || '', maxChars })
  return `(() => {
    const cfg = ${cfg};
    const STORE_KEY = '__harnessBrowserRefStore';
    if (!globalThis[STORE_KEY]) {
      globalThis[STORE_KEY] = { latestId: '', snapshots: new Map() };
    }
    const store = globalThis[STORE_KEY];
    const refMap = new Map();
    let refSeq = 0;

    const INTERACTIVE_TAGS = new Set(['A', 'BUTTON', 'INPUT', 'TEXTAREA', 'SELECT', 'SUMMARY', 'DETAILS', 'OPTION']);
    const INTERACTIVE_ROLES = new Set([
      'button', 'link', 'textbox', 'searchbox', 'checkbox', 'radio', 'switch',
      'tab', 'menuitem', 'menuitemcheckbox', 'menuitemradio', 'combobox', 'option',
      'listbox', 'slider', 'spinbutton', 'treeitem'
    ]);
    const HEADING_TAGS = new Set(['H1', 'H2', 'H3', 'H4', 'H5', 'H6']);
    const LANDMARK_TAGS = new Set(['MAIN', 'NAV', 'HEADER', 'FOOTER', 'ASIDE', 'FORM', 'DIALOG', 'SECTION', 'ARTICLE']);
    const SKIP_TAGS = new Set(['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'SVG', 'PATH', 'META', 'LINK', 'HEAD']);

    const clean = (s, limit = 160) => {
      if (!s) return '';
      const out = String(s).replace(/\\s+/g, ' ').trim();
      return out.length > limit ? out.slice(0, limit - 1) + '…' : out;
    };

    const isVisible = (el) => {
      if (!el || el.nodeType !== 1) return false;
      const win = el.ownerDocument?.defaultView || window;
      const style = win.getComputedStyle(el);
      if (!style) return false;
      if (style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse') return false;
      if (Number(style.opacity) === 0 && el.tagName !== 'INPUT') return false;
      const rect = el.getBoundingClientRect();
      if (rect.width <= 0 && rect.height <= 0 && el.tagName !== 'OPTION') return false;
      return true;
    };

    const isInteractive = (el) => {
      if (!el || el.nodeType !== 1) return false;
      const tag = el.tagName;
      if (INTERACTIVE_TAGS.has(tag)) {
        if (tag === 'A' && !el.hasAttribute('href') && !el.onclick && el.getAttribute('role') !== 'button') return false;
        if (tag === 'INPUT' && (el.type || '').toLowerCase() === 'hidden') return false;
        return true;
      }
      const role = (el.getAttribute('role') || '').toLowerCase();
      if (INTERACTIVE_ROLES.has(role)) return true;
      if (el.isContentEditable) return true;
      const tabIndex = el.getAttribute('tabindex');
      if (tabIndex !== null && tabIndex !== '-1') return true;
      if (typeof el.onclick === 'function' || el.hasAttribute('onclick')) return true;
      return false;
    };

    const labelOf = (el) => {
      const aria = el.getAttribute('aria-label');
      if (aria && aria.trim()) return clean(aria);
      const labelledBy = el.getAttribute('aria-labelledby');
      if (labelledBy) {
        const doc = el.ownerDocument || document;
        const parts = labelledBy.split(/\\s+/).map(id => clean(doc.getElementById(id)?.textContent || '')).filter(Boolean);
        if (parts.length) return clean(parts.join(' '));
      }
      if (el.id && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.tagName === 'SELECT')) {
        const doc = el.ownerDocument || document;
        const label = doc.querySelector('label[for="' + CSS.escape(el.id) + '"]');
        if (label) {
          const text = clean(label.textContent || '');
          if (text) return text;
        }
      }
      const wrappingLabel = el.closest?.('label');
      if (wrappingLabel && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.tagName === 'SELECT')) {
        const text = clean(wrappingLabel.textContent || '');
        if (text) return text;
      }
      if (el.getAttribute('placeholder')) return clean(el.getAttribute('placeholder'));
      if (el.getAttribute('title')) return clean(el.getAttribute('title'));
      if (el.getAttribute('alt')) return clean(el.getAttribute('alt'));
      if (el.tagName === 'INPUT' && ['button', 'submit', 'reset'].includes((el.type || '').toLowerCase())) {
        return clean(el.value || el.type);
      }
      return clean(el.innerText || el.textContent || '');
    };

    const roleOf = (el) => {
      const explicit = (el.getAttribute('role') || '').toLowerCase();
      if (explicit) return explicit;
      const tag = el.tagName;
      if (tag === 'A') return 'link';
      if (tag === 'BUTTON') return 'button';
      if (tag === 'TEXTAREA') return 'textbox';
      if (tag === 'SELECT') return 'combobox';
      if (tag === 'INPUT') {
        const t = (el.type || 'text').toLowerCase();
        if (t === 'checkbox') return 'checkbox';
        if (t === 'radio') return 'radio';
        if (t === 'file') return 'file_input';
        if (t === 'submit' || t === 'button' || t === 'reset') return 'button';
        if (t === 'search') return 'searchbox';
        return 'input:' + t;
      }
      if (el.isContentEditable) return 'textbox';
      return tag.toLowerCase();
    };

    let rootEl = document.body || document.documentElement;
    if (cfg.rootRef) {
      const prev = store.snapshots.get(store.latestId);
      const resolved = prev?.get(cfg.rootRef);
      if (!resolved || !resolved.isConnected) {
        return { error: 'STALE_REF', message: '指定的 rootRef 已失效，请先不带 rootRef 重新调用 browser_snapshot' };
      }
      rootEl = resolved;
    }

    const lines = [];
    let chars = 0;
    let truncated = false;
    let totalInteractive = 0;
    const seenText = new Set();

    const pushLine = (line) => {
      if (truncated) return false;
      if (chars + line.length + 1 > cfg.maxChars) {
        truncated = true;
        return false;
      }
      lines.push(line);
      chars += line.length + 1;
      return true;
    };

    const describeInteractive = (el, frameOffset) => {
      const ref = '@e' + (++refSeq);
      refMap.set(ref, { el, frameOffset });
      totalInteractive++;
      const role = roleOf(el);
      const label = labelOf(el);
      const attrs = [];
      if (el.disabled || el.getAttribute('aria-disabled') === 'true') attrs.push('disabled');
      if (el.readOnly) attrs.push('readonly');
      if (el.required || el.getAttribute('aria-required') === 'true') attrs.push('required');
      if (el.tagName === 'INPUT') {
        const t = (el.type || 'text').toLowerCase();
        if (t === 'checkbox' || t === 'radio') {
          attrs.push(el.checked ? 'checked' : 'unchecked');
        } else if (t === 'password') {
          if (el.value) attrs.push('value="***"');
        } else if (el.value) {
          attrs.push('value=' + JSON.stringify(clean(el.value, 80)));
        }
      } else if (el.tagName === 'TEXTAREA') {
        if (el.value) attrs.push('value=' + JSON.stringify(clean(el.value, 80)));
      } else if (el.tagName === 'SELECT') {
        const selected = el.options?.[el.selectedIndex];
        if (selected) attrs.push('selected=' + JSON.stringify(clean(selected.text || selected.value, 60)));
        const opts = Array.from(el.options || []).slice(0, 8).map(o => clean(o.text || o.value, 32));
        if (opts.length) attrs.push('options=[' + opts.map(o => JSON.stringify(o)).join(', ') + (el.options.length > 8 ? ', ...' : '') + ']');
      } else if (el.isContentEditable) {
        const txt = clean(el.innerText || '', 80);
        if (txt) attrs.push('value=' + JSON.stringify(txt));
      }
      if (el.tagName === 'A' && el.getAttribute('href')) {
        const href = clean(el.getAttribute('href'), 100);
        if (href && !href.startsWith('javascript:')) attrs.push('href=' + JSON.stringify(href));
      }
      const expanded = el.getAttribute('aria-expanded');
      if (expanded === 'true' || expanded === 'false') attrs.push('expanded=' + expanded);
      if (document.activeElement === el) attrs.push('focused');
      const rect = el.getBoundingClientRect();
      const inView = rect.bottom >= 0 && rect.top <= window.innerHeight && rect.right >= 0 && rect.left <= window.innerWidth;
      if (!inView) attrs.push('offscreen');
      const namePart = label ? ' ' + JSON.stringify(label) : '';
      const attrPart = attrs.length ? ' {' + attrs.join(', ') + '}' : '';
      return ref + ' [' + role + ']' + namePart + attrPart;
    };

    const walk = (node, depth, frameOffset) => {
      if (!node || truncated) return;
      if (node.nodeType === 3) {
        if (cfg.interactiveOnly) return;
        const text = clean(node.nodeValue || '', 220);
        if (!text || text.length < 2) return;
        const parent = node.parentElement;
        if (parent && (SKIP_TAGS.has(parent.tagName) || isInteractive(parent))) return;
        if (seenText.has(text)) return;
        seenText.add(text);
        const indent = '  '.repeat(Math.min(depth, 5));
        pushLine(indent + text);
        return;
      }
      if (node.nodeType !== 1) return;
      const el = node;
      const tag = el.tagName;
      if (SKIP_TAGS.has(tag)) return;
      if (!isVisible(el)) return;

      if (tag === 'IFRAME') {
        const rect = el.getBoundingClientRect();
        const src = clean(el.getAttribute('src') || '', 120);
        try {
          const doc = el.contentDocument;
          if (doc && doc.body) {
            pushLine('  '.repeat(Math.min(depth, 5)) + '[iframe' + (src ? ' src=' + JSON.stringify(src) : '') + ']');
            walk(doc.body, depth + 1, { x: frameOffset.x + rect.left, y: frameOffset.y + rect.top });
            return;
          }
        } catch {}
        pushLine('  '.repeat(Math.min(depth, 5)) + '[iframe cross-origin' + (src ? ' src=' + JSON.stringify(src) : '') + ']');
        return;
      }

      const indent = '  '.repeat(Math.min(depth, 5));
      if (HEADING_TAGS.has(tag)) {
        const text = clean(el.innerText || el.textContent || '', 160);
        if (text) {
          seenText.add(text);
          pushLine(indent + '[' + tag.toLowerCase() + '] ' + JSON.stringify(text));
        }
      }

      if (isInteractive(el)) {
        pushLine(indent + describeInteractive(el, frameOffset));
        // 若容器自身是交互元素但内部含独立子控件（如 card link 内有按钮），仍遍历其子交互控件。
        for (const child of el.children) {
          if (isInteractive(child)) walk(child, depth + 1, frameOffset);
        }
        return;
      }

      const nextDepth = LANDMARK_TAGS.has(tag) ? depth + 1 : depth;
      if (!cfg.interactiveOnly && (tag === 'DIALOG' || el.getAttribute('role') === 'dialog' || el.getAttribute('role') === 'alert')) {
        pushLine(indent + '[' + (el.getAttribute('role') || tag.toLowerCase()) + ']');
      }

      if (el.shadowRoot) {
        for (const child of el.shadowRoot.childNodes) walk(child, nextDepth, frameOffset);
      }
      for (const child of el.childNodes) walk(child, nextDepth, frameOffset);
    };

    if (rootEl) walk(rootEl, 0, { x: 0, y: 0 });

    // 保留最近 4 次快照映射，旧的自动淘汰防止内存增长。
    store.snapshots.set(cfg.snapshotId, refMap);
    store.latestId = cfg.snapshotId;
    while (store.snapshots.size > 4) {
      const oldest = store.snapshots.keys().next().value;
      store.snapshots.delete(oldest);
    }

    return {
      snapshotId: cfg.snapshotId,
      url: location.href,
      title: document.title || '',
      viewport: { width: window.innerWidth, height: window.innerHeight },
      scroll: {
        x: Math.round(window.scrollX),
        y: Math.round(window.scrollY),
        maxY: Math.max(0, Math.round((document.documentElement?.scrollHeight || 0) - window.innerHeight)),
      },
      interactiveCount: totalInteractive,
      truncated,
      tree: lines.join('\\n'),
    };
  })()`
}

/** 在隔离世界解析 @eN 或 CSS 选择器并滚动到可见位置，返回交互所需的中心点与控件元数据。 */
function buildResolveElementScript({ ref, selector, requireEnabled = true, requireVisible = true }) {
  const cfg = JSON.stringify({ ref: ref || '', selector: selector || '', requireEnabled, requireVisible })
  return `(() => {
    const cfg = ${cfg};
    const store = globalThis.__harnessBrowserRefStore;
    let el = null;
    let frameOffset = { x: 0, y: 0 };
    if (cfg.ref) {
      if (store) {
        const latest = store.snapshots.get(store.latestId);
        const entry = latest?.get(cfg.ref);
        if (entry) {
          el = entry.el;
          frameOffset = entry.frameOffset || { x: 0, y: 0 };
        } else {
          for (const map of Array.from(store.snapshots.values()).reverse()) {
            const found = map.get(cfg.ref);
            if (found) {
              el = found.el;
              frameOffset = found.frameOffset || { x: 0, y: 0 };
              break;
            }
          }
        }
      }
      if (!el || !el.isConnected) {
        return { error: 'STALE_REF', message: '元素引用 ' + cfg.ref + ' 已失效或不在当前页面，请重新调用 browser_snapshot 获取最新引用。' };
      }
    } else if (cfg.selector) {
      try {
        el = document.querySelector(cfg.selector);
      } catch (err) {
        return { error: 'INVALID_SELECTOR', message: '无效选择器 ' + cfg.selector + '：' + err.message };
      }
      if (!el) {
        return { error: 'NOT_FOUND', message: '未找到匹配选择器 ' + cfg.selector + ' 的元素。' };
      }
    } else {
      return { error: 'INVALID_ARG', message: '请提供元素引用 ref（如 @e1）或 selector。' };
    }

    if (cfg.requireEnabled && (el.disabled || el.getAttribute('aria-disabled') === 'true')) {
      return { error: 'ELEMENT_DISABLED', message: '目标元素当前处于禁用状态，无法执行交互。' };
    }

    try {
      el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
    } catch {}

    const rect = el.getBoundingClientRect();
    if (cfg.requireVisible && (rect.width <= 0 || rect.height <= 0)) {
      return { error: 'NOT_VISIBLE', message: '目标元素不可见或尺寸为 0。' };
    }
    globalThis.__harnessResolvedElement = el;
    return {
      ok: true,
      tag: el.tagName,
      type: (el.type || '').toLowerCase(),
      isContentEditable: !!el.isContentEditable,
      x: Math.round(frameOffset.x + rect.left + rect.width / 2),
      y: Math.round(frameOffset.y + rect.top + rect.height / 2),
      rect: {
        x: Math.max(0, Math.round(frameOffset.x + rect.left)),
        y: Math.max(0, Math.round(frameOffset.y + rect.top)),
        width: Math.max(1, Math.round(rect.width)),
        height: Math.max(1, Math.round(rect.height)),
      },
    };
  })()`
}

export class CdpDriver {
  constructor(webContents, { nativeImage = null, now = () => Date.now() } = {}) {
    this.webContents = webContents
    this.nativeImage = nativeImage
    this.now = now
    this.attached = false
    this.domainsEnabled = false
    this.dispatchingInputDepth = 0
    this.snapshotCounter = 0
    this.consoleLogs = []
    this.networkLogs = []
    this.inflightRequests = new Map()
    this.pendingDialog = null
    this.isolatedWorldCache = new Map()
    this._onMessage = this._handleMessage.bind(this)
    this._onDetach = this._handleDetach.bind(this)
  }

  /** 是否正由 CDP 合成派发键鼠输入（用于与真实人类点击/按键区分）。 */
  isDispatchingInput() {
    return this.dispatchingInputDepth > 0
  }

  async ensureAttached() {
    if (!this.webContents || this.webContents.isDestroyed?.()) {
      throw new Error('目标标签页已关闭')
    }
    const dbg = this.webContents.debugger
    if (!dbg) throw new Error('当前环境不支持 Electron CDP Debugger')
    if (!this.attached || !dbg.isAttached?.()) {
      try {
        dbg.attach('1.3')
      } catch (error) {
        if (!/already attached/i.test(String(error?.message || ''))) throw error
      }
      this.attached = true
      this.domainsEnabled = false
      this.isolatedWorldCache.clear()
      dbg.removeListener?.('message', this._onMessage)
      dbg.removeListener?.('detach', this._onDetach)
      dbg.on?.('message', this._onMessage)
      dbg.on?.('detach', this._onDetach)
    }
    if (!this.domainsEnabled) {
      await Promise.allSettled([
        this.send('Page.enable', {}, { timeoutMs: 4000 }),
        this.send('DOM.enable', {}, { timeoutMs: 4000 }),
        this.send('Runtime.enable', {}, { timeoutMs: 4000 }),
        this.send('Network.enable', {}, { timeoutMs: 4000 }),
        this.send('Log.enable', {}, { timeoutMs: 4000 }),
      ])
      this.domainsEnabled = true
    }
  }

  detach() {
    const dbg = this.webContents?.debugger
    if (dbg) {
      dbg.removeListener?.('message', this._onMessage)
      dbg.removeListener?.('detach', this._onDetach)
      if (dbg.isAttached?.()) {
        try { dbg.detach() } catch { /* 忽略关闭阶段解绑错误 */ }
      }
    }
    this.attached = false
    this.domainsEnabled = false
    this.isolatedWorldCache.clear()
  }

  _handleDetach() {
    this.attached = false
    this.domainsEnabled = false
    this.isolatedWorldCache.clear()
  }

  _handleMessage(_event, method, params = {}) {
    const ts = new Date(this.now()).toISOString()
    if (method === 'Page.frameNavigated' && !params.frame?.parentId) {
      this.isolatedWorldCache.clear()
      this.pendingDialog = null
      return
    }
    if (method === 'Page.javascriptDialogOpening') {
      this.pendingDialog = {
        type: params.type || 'alert',
        message: params.message || '',
        url: params.url || '',
        defaultPrompt: params.defaultPrompt || '',
        openedAt: ts,
      }
      return
    }
    if (method === 'Page.javascriptDialogClosed') {
      this.pendingDialog = null
      return
    }
    if (method === 'Runtime.consoleAPICalled') {
      const text = (params.args || [])
        .map(arg => (arg.value !== undefined ? String(arg.value) : arg.description || arg.type || ''))
        .join(' ')
        .slice(0, 1000)
      this._pushConsole({ level: params.type || 'log', text, ts, source: 'console' })
      return
    }
    if (method === 'Runtime.exceptionThrown') {
      const detail = params.exceptionDetails || {}
      const text = (detail.exception?.description || detail.text || 'Uncaught exception').slice(0, 1000)
      this._pushConsole({ level: 'error', text, ts, source: 'exception', url: detail.url || '', line: detail.lineNumber })
      return
    }
    if (method === 'Log.entryAdded' && params.entry) {
      this._pushConsole({
        level: params.entry.level || 'info',
        text: String(params.entry.text || '').slice(0, 1000),
        ts,
        source: params.entry.source || 'browser',
        url: params.entry.url || '',
      })
      return
    }
    if (method === 'Network.requestWillBeSent') {
      this.inflightRequests.set(params.requestId, {
        requestId: params.requestId,
        method: params.request?.method || 'GET',
        url: params.request?.url || '',
        resourceType: params.type || '',
        startedAt: this.now(),
        ts,
      })
      return
    }
    if (method === 'Network.responseReceived') {
      const req = this.inflightRequests.get(params.requestId)
      if (req) {
        req.status = params.response?.status ?? 0
        req.statusText = params.response?.statusText || ''
        req.mimeType = params.response?.mimeType || ''
      }
      return
    }
    if (method === 'Network.loadingFinished') {
      const req = this.inflightRequests.get(params.requestId)
      if (req) {
        this.inflightRequests.delete(params.requestId)
        this._pushNetwork({
          method: req.method,
          url: req.url,
          resourceType: req.resourceType,
          status: req.status ?? 200,
          statusText: req.statusText || '',
          durationMs: Math.max(0, this.now() - req.startedAt),
          failed: (req.status ?? 200) >= 400,
          ts: req.ts,
        })
      }
      return
    }
    if (method === 'Network.loadingFailed') {
      const req = this.inflightRequests.get(params.requestId)
      this.inflightRequests.delete(params.requestId)
      this._pushNetwork({
        method: req?.method || 'GET',
        url: req?.url || '',
        resourceType: req?.resourceType || params.type || '',
        status: req?.status ?? 0,
        errorText: params.errorText || 'failed',
        durationMs: req ? Math.max(0, this.now() - req.startedAt) : 0,
        failed: true,
        ts: req?.ts || ts,
      })
    }
  }

  _pushConsole(entry) {
    this.consoleLogs.push(entry)
    if (this.consoleLogs.length > MAX_CONSOLE_ENTRIES) {
      this.consoleLogs.splice(0, this.consoleLogs.length - MAX_CONSOLE_ENTRIES)
    }
  }

  _pushNetwork(entry) {
    this.networkLogs.push(entry)
    if (this.networkLogs.length > MAX_NETWORK_ENTRIES) {
      this.networkLogs.splice(0, this.networkLogs.length - MAX_NETWORK_ENTRIES)
    }
  }

  async send(method, params = {}, { timeoutMs = DEFAULT_CDP_TIMEOUT_MS, signal } = {}) {
    if (!this.attached) await this.ensureAttached()
    if (this.pendingDialog && method !== 'Page.handleJavaScriptDialog') {
      const d = this.pendingDialog
      const err = new Error(`页面存在未处理的 JS ${d.type} 弹窗（"${d.message}"），请先使用 dialog 动作确认或取消。`)
      err.code = 'PAGE_DIALOG_OPEN'
      throw err
    }
    return withTimeout(
      this.webContents.debugger.sendCommand(method, params),
      timeoutMs,
      `CDP ${method}`,
      signal,
    )
  }

  async _isolatedContextId(signal) {
    const tree = await this.send('Page.getFrameTree', {}, { signal })
    const frameId = tree?.frameTree?.frame?.id
    if (!frameId) throw new Error('无法获取当前页面主 Frame')
    const cached = this.isolatedWorldCache.get(frameId)
    if (cached) return cached
    const created = await this.send(
      'Page.createIsolatedWorld',
      { frameId, worldName: ISOLATED_WORLD_NAME, grantUniveralAccess: true },
      { signal },
    )
    const contextId = created?.executionContextId
    if (!contextId) throw new Error('无法创建页面隔离执行上下文')
    this.isolatedWorldCache.set(frameId, contextId)
    return contextId
  }

  async _evalIsolated(expression, { signal, returnByValue = true, timeoutMs = DEFAULT_CDP_TIMEOUT_MS } = {}) {
    const runOnce = async () => {
      const contextId = await this._isolatedContextId(signal)
      const result = await this.send(
        'Runtime.evaluate',
        {
          contextId,
          expression,
          returnByValue,
          awaitPromise: true,
        },
        { signal, timeoutMs },
      )
      if (result?.exceptionDetails) {
        const msg = result.exceptionDetails.exception?.description || result.exceptionDetails.text || '页面脚本执行异常'
        throw new Error(msg)
      }
      return returnByValue ? result?.result?.value : result?.result
    }
    try {
      return await runOnce()
    } catch (error) {
      if (/Cannot find context|Execution context was destroyed/i.test(String(error?.message || ''))) {
        this.isolatedWorldCache.clear()
        return await runOnce()
      }
      throw error
    }
  }

  async _withSyntheticInput(fn) {
    this.dispatchingInputDepth++
    try {
      return await fn()
    } finally {
      this.dispatchingInputDepth = Math.max(0, this.dispatchingInputDepth - 1)
    }
  }

  async snapshot({ interactiveOnly = false, rootRef = '', maxChars = MAX_SNAPSHOT_CHARS, signal } = {}) {
    await this.ensureAttached()
    const clampedChars = Math.max(1000, Math.min(40_000, Number(maxChars) || MAX_SNAPSHOT_CHARS))
    const snapshotId = `snap_${++this.snapshotCounter}`
    const data = await this._evalIsolated(
      buildSnapshotScript({ snapshotId, interactiveOnly, rootRef, maxChars: clampedChars }),
      { signal },
    )
    if (data?.error) {
      const err = new Error(data.message || data.error)
      err.code = data.error
      throw err
    }
    return {
      ...data,
      pendingDialog: this.pendingDialog,
    }
  }

  async screenshot({ ref = '', selector = '', maxEdge = 1280, fullPage = false, signal } = {}) {
    await this.ensureAttached()
    const params = { format: 'png' }
    if (ref || selector) {
      const resolved = await this._evalIsolated(
        buildResolveElementScript({ ref, selector, requireEnabled: false, requireVisible: true }),
        { signal },
      )
      if (resolved?.error) {
        const err = new Error(resolved.message || resolved.error)
        err.code = resolved.error
        throw err
      }
      params.clip = { ...resolved.rect, scale: 1 }
    } else if (fullPage) {
      params.captureBeyondViewport = true
    }
    const raw = await this.send('Page.captureScreenshot', params, { signal })
    const base64 = raw?.data || ''
    if (!base64) throw new Error('页面截图返回为空')
    let buffer = Buffer.from(base64, 'base64')
    let width = 0
    let height = 0
    const clampedEdge = Math.max(320, Math.min(4096, Number(maxEdge) || 1280))
    if (this.nativeImage?.createFromBuffer) {
      let img = this.nativeImage.createFromBuffer(buffer)
      const size = img.getSize()
      width = size.width
      height = size.height
      const maxDim = Math.max(width, height)
      if (maxDim > clampedEdge && maxDim > 0) {
        const scale = clampedEdge / maxDim
        img = img.resize({ width: Math.max(1, Math.round(width * scale)), height: Math.max(1, Math.round(height * scale)) })
        buffer = img.toPNG()
        const resized = img.getSize()
        width = resized.width
        height = resized.height
      }
    }
    return {
      mediaType: 'image/png',
      width,
      height,
      base64: buffer.toString('base64'),
      url: this.webContents.getURL?.() || '',
      title: this.webContents.getTitle?.() || '',
    }
  }

  async evalScript(expression, { timeoutMs = DEFAULT_EVAL_TIMEOUT_MS, signal } = {}) {
    await this.ensureAttached()
    const source = String(expression ?? '').trim()
    if (!source) throw new Error('expression 不能为空')
    const wrapped = `(async () => { ${source.includes('return') || source.includes(';') ? source : `return (${source});`} })()`
    const result = await this.send(
      'Runtime.evaluate',
      {
        expression: wrapped,
        returnByValue: true,
        awaitPromise: true,
        timeout: Math.max(500, Math.min(15_000, Number(timeoutMs) || DEFAULT_EVAL_TIMEOUT_MS)),
      },
      { signal, timeoutMs: Math.max(1000, Math.min(16_000, (Number(timeoutMs) || DEFAULT_EVAL_TIMEOUT_MS) + 1000)) },
    )
    if (result?.exceptionDetails) {
      const msg = result.exceptionDetails.exception?.description || result.exceptionDetails.text || 'JS 执行异常'
      throw new Error(msg)
    }
    const value = result?.result?.value
    let text
    if (value === undefined) text = 'undefined'
    else if (typeof value === 'string') text = value
    else {
      try { text = JSON.stringify(value, null, 2) } catch { text = String(value) }
    }
    const truncated = text.length > MAX_EVAL_OUTPUT_CHARS
    return {
      output: truncated ? `${text.slice(0, MAX_EVAL_OUTPUT_CHARS)}\n...[结果已截断]` : text,
      truncated,
      url: this.webContents.getURL?.() || '',
    }
  }

  consoleAndNetwork({ limit = 40, onlyErrors = false, clear = false } = {}) {
    const cap = Math.max(1, Math.min(100, Number(limit) || 40))
    const consoleItems = (onlyErrors
      ? this.consoleLogs.filter(item => item.level === 'error' || item.level === 'warning' || item.level === 'warn')
      : this.consoleLogs
    ).slice(-cap)
    const networkItems = (onlyErrors
      ? this.networkLogs.filter(item => item.failed || (item.status && item.status >= 400))
      : this.networkLogs
    ).slice(-cap)
    const pendingRequests = this.inflightRequests.size
    if (clear) {
      this.consoleLogs = []
      this.networkLogs = []
    }
    return {
      url: this.webContents.getURL?.() || '',
      title: this.webContents.getTitle?.() || '',
      pendingRequests,
      pendingDialog: this.pendingDialog,
      console: consoleItems,
      network: networkItems,
    }
  }

  async waitForSettled({ timeoutMs = 4000, idleMs = 350, signal } = {}) {
    const deadline = this.now() + Math.max(200, Math.min(10_000, timeoutMs))
    let quietSince = this.inflightRequests.size === 0 ? this.now() : 0
    while (this.now() < deadline) {
      if (signal?.aborted) throw abortError(signal)
      if (!this.webContents.isLoading?.() && this.inflightRequests.size === 0) {
        if (!quietSince) quietSince = this.now()
        if (this.now() - quietSince >= idleMs) return
      } else {
        quietSince = 0
      }
      await sleep(80, signal)
    }
  }

  async act(steps, { includeSnapshot = true, interactiveOnly = false, signal, checkControl } = {}) {
    await this.ensureAttached()
    const list = Array.isArray(steps) ? steps : [steps]
    if (!list.length) throw new Error('至少需要提供一个动作步骤')
    if (list.length > MAX_BATCH_STEPS) {
      throw new Error(`单次批量动作最多支持 ${MAX_BATCH_STEPS} 步`)
    }
    const results = []
    for (let index = 0; index < list.length; index++) {
      if (signal?.aborted) throw abortError(signal)
      checkControl?.()
      const step = list[index] || {}
      const action = String(step.action || '').trim().toLowerCase()
      try {
        const outcome = await this._runSingleStep(action, step, signal)
        results.push({ index, action, ok: true, detail: outcome })
      } catch (error) {
        results.push({
          index,
          action,
          ok: false,
          code: error?.code || 'ACTION_FAILED',
          error: error?.message || String(error),
        })
        let snapshot = null
        if (includeSnapshot && !signal?.aborted && error?.code !== 'PAGE_DIALOG_OPEN' && error?.code !== 'USER_TOOK_OVER') {
          try { snapshot = await this.snapshot({ interactiveOnly, signal }) } catch { /* ignore */ }
        }
        return {
          ok: false,
          completedSteps: index,
          totalSteps: list.length,
          results,
          url: this.webContents.getURL?.() || '',
          title: this.webContents.getTitle?.() || '',
          snapshot,
        }
      }
    }
    if (includeSnapshot) {
      await sleep(150, signal).catch(() => {})
    }
    let snapshot = null
    if (includeSnapshot && !signal?.aborted && !this.pendingDialog) {
      try { snapshot = await this.snapshot({ interactiveOnly, signal }) } catch { /* ignore */ }
    }
    return {
      ok: true,
      completedSteps: list.length,
      totalSteps: list.length,
      results,
      url: this.webContents.getURL?.() || '',
      title: this.webContents.getTitle?.() || '',
      snapshot,
    }
  }

  async _runSingleStep(action, step, signal) {
    if (action === 'dialog') {
      const accept = step.accept !== false
      const promptText = step.text !== undefined ? String(step.text) : undefined
      await this.send('Page.handleJavaScriptDialog', { accept, ...(promptText !== undefined ? { promptText } : {}) }, { signal })
      this.pendingDialog = null
      return accept ? '已确认页面弹窗' : '已取消页面弹窗'
    }

    if (action === 'click' || action === 'hover') {
      let x = Number(step.x)
      let y = Number(step.y)
      if (!Number.isFinite(x) || !Number.isFinite(y) || step.ref || step.selector) {
        const resolved = await this._evalIsolated(
          buildResolveElementScript({
            ref: step.ref,
            selector: step.selector,
            requireEnabled: action === 'click',
            requireVisible: true,
          }),
          { signal },
        )
        if (resolved?.error) {
          const err = new Error(resolved.message || resolved.error)
          err.code = resolved.error
          throw err
        }
        x = resolved.x
        y = resolved.y
      }
      const button = step.button === 'right' ? 'right' : step.button === 'middle' ? 'middle' : 'left'
      const clickCount = Number(step.clickCount) === 2 ? 2 : 1
      await this._withSyntheticInput(async () => {
        await this.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x, y, button: 'none' }, { signal })
        if (action === 'click') {
          await this.send('Input.dispatchMouseEvent', { type: 'mousePressed', x, y, button, clickCount }, { signal })
          await this.send('Input.dispatchMouseEvent', { type: 'mouseReleased', x, y, button, clickCount }, { signal })
        }
      })
      return action === 'hover' ? `已悬停 (${x}, ${y})` : `已点击 (${x}, ${y})`
    }

    if (action === 'fill' || action === 'type') {
      const text = String(step.text ?? step.value ?? '')
      if (step.ref || step.selector) {
        const resolved = await this._evalIsolated(
          buildResolveElementScript({ ref: step.ref, selector: step.selector, requireEnabled: true, requireVisible: true }),
          { signal },
        )
        if (resolved?.error) {
          const err = new Error(resolved.message || resolved.error)
          err.code = resolved.error
          throw err
        }
        await this._withSyntheticInput(async () => {
          await this.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x: resolved.x, y: resolved.y, button: 'none' }, { signal })
          await this.send('Input.dispatchMouseEvent', { type: 'mousePressed', x: resolved.x, y: resolved.y, button: 'left', clickCount: 1 }, { signal })
          await this.send('Input.dispatchMouseEvent', { type: 'mouseReleased', x: resolved.x, y: resolved.y, button: 'left', clickCount: 1 }, { signal })
        })
        if (action === 'fill') {
          // 通过原生原型 setter + 选中清空，兼容 React/Vue 受控输入框。
          await this._evalIsolated(`(() => {
            const el = globalThis.__harnessResolvedElement;
            if (!el) return;
            el.focus();
            if (el.isContentEditable) {
              el.textContent = '';
              el.dispatchEvent(new Event('input', { bubbles: true }));
              return;
            }
            const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
            const desc = Object.getOwnPropertyDescriptor(proto, 'value');
            if (desc?.set) desc.set.call(el, '');
            else el.value = '';
            el.dispatchEvent(new Event('input', { bubbles: true }));
          })()`, { signal })
        }
      }
      if (text) {
        await this._withSyntheticInput(() => this.send('Input.insertText', { text }, { signal }))
      }
      if (step.submit) {
        await this._dispatchKeyChord('Enter', signal)
      }
      return action === 'fill' ? `已填写 ${text.length} 个字符` : `已输入 ${text.length} 个字符`
    }

    if (action === 'press') {
      const key = String(step.key || '')
      await this._dispatchKeyChord(key, signal)
      return `已按键 ${key}`
    }

    if (action === 'select') {
      const resolved = await this._evalIsolated(
        buildResolveElementScript({ ref: step.ref, selector: step.selector, requireEnabled: true, requireVisible: false }),
        { signal },
      )
      if (resolved?.error) {
        const err = new Error(resolved.message || resolved.error)
        err.code = resolved.error
        throw err
      }
      const targetVal = JSON.stringify(String(step.value ?? step.label ?? ''))
      const res = await this._evalIsolated(`(() => {
        const el = globalThis.__harnessResolvedElement;
        if (!el || el.tagName !== 'SELECT') return { error: '目标元素不是 <select> 下拉框' };
        const want = ${targetVal};
        const opt = Array.from(el.options).find(o => o.value === want || (o.text || '').trim() === want);
        if (!opt) return { error: '未找到匹配的下拉选项：' + want };
        el.value = opt.value;
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
        return { ok: true, label: (opt.text || opt.value).trim() };
      })()`, { signal })
      if (res?.error) throw new Error(res.error)
      return `已选择选项：${res?.label || ''}`
    }

    if (action === 'scroll') {
      const direction = String(step.direction || '').toLowerCase()
      const amount = Number.isFinite(Number(step.amount)) ? Number(step.amount) : 520
      const deltaY = Number.isFinite(Number(step.deltaY))
        ? Number(step.deltaY)
        : direction === 'up'
          ? -amount
          : direction === 'down'
            ? amount
            : direction === 'top'
              ? -999999
              : direction === 'bottom'
                ? 999999
                : amount
      const deltaX = Number.isFinite(Number(step.deltaX)) ? Number(step.deltaX) : 0
      if (step.ref || step.selector) {
        const resolved = await this._evalIsolated(
          buildResolveElementScript({ ref: step.ref, selector: step.selector, requireEnabled: false, requireVisible: true }),
          { signal },
        )
        if (resolved?.error) throw new Error(resolved.message || resolved.error)
        await this._evalIsolated(`(() => {
          const el = globalThis.__harnessResolvedElement;
          if (el) el.scrollBy(${deltaX}, ${deltaY});
        })()`, { signal })
      } else {
        await this._evalIsolated(`window.scrollBy(${deltaX}, ${deltaY})`, { signal })
      }
      return `已滚动 (${deltaX}, ${deltaY})`
    }

    if (action === 'wait') {
      const timeoutMs = Math.max(100, Math.min(10_000, Number(step.ms || step.timeoutMs) || 1000))
      if (step.text || step.selector) {
        const deadline = this.now() + timeoutMs
        const wantText = step.text ? String(step.text) : ''
        const wantSelector = step.selector ? String(step.selector) : ''
        const state = step.state === 'hidden' ? 'hidden' : 'visible'
        while (this.now() < deadline) {
          if (signal?.aborted) throw abortError(signal)
          const matched = await this._evalIsolated(`(() => {
            const text = ${JSON.stringify(wantText)};
            const sel = ${JSON.stringify(wantSelector)};
            let found = false;
            if (sel) {
              const el = document.querySelector(sel);
              if (el) {
                const r = el.getBoundingClientRect();
                found = r.width > 0 && r.height > 0;
              }
            } else if (text) {
              found = (document.body?.innerText || '').includes(text);
            }
            return found;
          })()`, { signal })
          if ((state === 'visible' && matched) || (state === 'hidden' && !matched)) {
            return `等待条件已满足（${wantSelector || wantText} ${state}）`
          }
          await sleep(120, signal)
        }
        throw new Error(`等待超时（${wantSelector || wantText} 未进入 ${state} 状态）`)
      }
      if (step.networkIdle) {
        await this.waitForSettled({ timeoutMs, signal })
        return '网络已静默'
      }
      await sleep(timeoutMs, signal)
      return `已等待 ${timeoutMs}ms`
    }

    if (action === 'upload') {
      const files = Array.isArray(step.files) ? step.files.map(String).filter(Boolean) : step.file ? [String(step.file)] : []
      if (!files.length) throw new Error('upload 动作需要提供 files 文件路径列表')
      const resolved = await this._evalIsolated(
        buildResolveElementScript({ ref: step.ref, selector: step.selector, requireEnabled: true, requireVisible: false }),
        { signal },
      )
      if (resolved?.error) throw new Error(resolved.message || resolved.error)
      const remoteObj = await this._evalIsolated('globalThis.__harnessResolvedElement', { signal, returnByValue: false })
      if (!remoteObj?.objectId) throw new Error('无法解析文件输入框节点')
      const described = await this.send('DOM.describeNode', { objectId: remoteObj.objectId }, { signal })
      const backendNodeId = described?.node?.backendNodeId
      if (!backendNodeId) throw new Error('无法获取文件输入框 backendNodeId')
      await this.send('DOM.setFileInputFiles', { backendNodeId, files }, { signal })
      return `已上传 ${files.length} 个文件`
    }

    throw new Error(`不支持的浏览器动作：${action || '(空)'}`)
  }

  async _dispatchKeyChord(chord, signal) {
    const parsed = parseKeyChord(chord)
    await this._withSyntheticInput(async () => {
      await this.send(
        'Input.dispatchKeyEvent',
        {
          type: parsed.text ? 'keyDown' : 'rawKeyDown',
          modifiers: parsed.modifiers,
          key: parsed.key,
          code: parsed.code,
          windowsVirtualKeyCode: parsed.windowsVirtualKeyCode,
          ...(parsed.text ? { text: parsed.text, unmodifiedText: parsed.text } : {}),
        },
        { signal },
      )
      await this.send(
        'Input.dispatchKeyEvent',
        {
          type: 'keyUp',
          modifiers: parsed.modifiers,
          key: parsed.key,
          code: parsed.code,
          windowsVirtualKeyCode: parsed.windowsVirtualKeyCode,
        },
        { signal },
      )
    })
  }
}
