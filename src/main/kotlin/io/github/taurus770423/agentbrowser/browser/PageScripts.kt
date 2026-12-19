package io.github.taurus770423.agentbrowser.browser

import kotlinx.serialization.json.JsonPrimitive

/**
 * JavaScript injected into the page. `window.__agentBrowser` assigns stable refs (e1, e2, ...) to elements
 * so that the agent can address them in later calls.
 */
object PageScripts {

    private val HELPERS = """
if (!window.__agentBrowser) {
  window.__agentBrowser = (() => {
    const refs = new Map();
    let counter = 0;
    // Refs inside an iframe start with the frame's prefix (f2e5), so the agent can tell which frame they are in.
    let prefix = '';
    // The iframes met by the last snapshot, so the caller can look inside each one.
    let frames = [];
    const INTERACTIVE_ROLES = new Set(['button','link','checkbox','radio','switch','tab','menuitem','menuitemcheckbox',
      'menuitemradio','option','textbox','searchbox','combobox','slider','spinbutton','treeitem']);
    const LANDMARKS = {HEADER:'banner', NAV:'navigation', MAIN:'main', FOOTER:'contentinfo', ASIDE:'complementary',
      FORM:'form', DIALOG:'dialog', TABLE:'table', UL:'list', OL:'list', LI:'listitem'};
    const SKIP = new Set(['SCRIPT','STYLE','NOSCRIPT','TEMPLATE','META','LINK','HEAD','SVG','PATH']);

    const clean = (s, max = 100) => {
      s = (s || '').replace(/\s+/g, ' ').trim();
      return s.length > max ? s.slice(0, max - 1) + '…' : s;
    };

    function visible(el) {
      const style = getComputedStyle(el);
      if (style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse') return false;
      if (parseFloat(style.opacity) === 0) return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0 || style.display === 'contents';
    }

    function role(el) {
      const explicit = el.getAttribute('role');
      if (explicit) return explicit.split(' ')[0];
      const tag = el.tagName;
      if (tag === 'A' && el.hasAttribute('href')) return 'link';
      if (tag === 'BUTTON' || tag === 'SUMMARY') return 'button';
      if (tag === 'SELECT') return el.multiple ? 'listbox' : 'combobox';
      if (tag === 'TEXTAREA') return 'textbox';
      if (tag === 'OPTION') return 'option';
      if (tag === 'IMG') return 'img';
      if (/^H[1-6]$/.test(tag)) return 'heading';
      if (tag === 'INPUT') {
        const t = (el.type || 'text').toLowerCase();
        if (t === 'hidden') return null;
        if (['button','submit','reset','image'].includes(t)) return 'button';
        if (t === 'checkbox') return 'checkbox';
        if (t === 'radio') return 'radio';
        if (t === 'range') return 'slider';
        if (t === 'number') return 'spinbutton';
        if (t === 'search') return 'searchbox';
        return 'textbox';
      }
      if (el.isContentEditable && (!el.parentElement || !el.parentElement.isContentEditable)) return 'textbox';
      return LANDMARKS[tag] || null;
    }

    const CONTAINERS = new Set(['banner','navigation','main','contentinfo','complementary','form','dialog','table',
      'list','listitem','region','group','tabpanel','menu','menubar','toolbar','tablist','tree','grid','row','cell']);

    function ariaName(el) {
      const label = el.getAttribute('aria-label');
      if (label) return clean(label);
      const by = el.getAttribute('aria-labelledby');
      if (by) {
        const text = by.split(/\s+/).map(id => document.getElementById(id)?.innerText || '').join(' ');
        if (clean(text)) return clean(text);
      }
      return '';
    }

    function name(el) {
      const aria = ariaName(el);
      if (aria) return aria;
      if (el.labels && el.labels.length) return clean([...el.labels].map(l => l.innerText).join(' '));
      if (el.tagName === 'IMG') return clean(el.alt || el.title);
      if (el.tagName === 'INPUT' && ['button','submit','reset'].includes(el.type)) return clean(el.value);
      if (['INPUT','TEXTAREA','SELECT'].includes(el.tagName)) return clean(el.placeholder || el.title || el.name);
      return clean(el.innerText || el.textContent || el.title);
    }

    // The title attribute is a tooltip the agent cannot see (the browser draws it outside the page), so show it
    // whenever it says something the element's name does not.
    function titleOf(el, shownName) {
      const t = clean(el.getAttribute('title'), 120);
      return t && t !== shownName ? ' [title="' + t.replace(/"/g, '\\"') + '"]' : '';
    }

    // Elements a drag can start from or end on, so browser_drag has refs to use. Drop targets are found from
    // the listeners DRAG_HOOK saw being added, or from ondrop/ondragover handlers.
    function draggable(el) { return el.getAttribute('draggable') === 'true'; }
    function dropTarget(el) { return !!(el.__agentDrop || el.ondrop || el.ondragover); }

    // A box with its own scrollbar (not the page itself), so browser_scroll can scroll it.
    function scrollable(el) {
      if (el === document.documentElement || el === document.body) return false;
      const s = getComputedStyle(el);
      const y = /(auto|scroll|overlay)/.test(s.overflowY) && el.scrollHeight > el.clientHeight + 1;
      const x = /(auto|scroll|overlay)/.test(s.overflowX) && el.scrollWidth > el.clientWidth + 1;
      return y || x;
    }

    const idText = ids => clean((ids || '').split(/\s+/).map(id => document.getElementById(id)?.innerText || '').join(' '), 160);
    const quote = t => '"' + t.replace(/"/g, '\\"') + '"';

    // Required and invalid state, with the message the user would see. Native rules count only once the field
    // shows its error (:user-invalid: after the user changed it or tried to submit), as its red border would.
    function validation(el) {
      let out = '';
      if (el.required || el.getAttribute('aria-required') === 'true') out += ' [required]';
      let userInvalid = false;
      try { userInvalid = el.willValidate && !el.validity.valid && el.matches(':user-invalid'); } catch (e) {}
      const aria = (el.getAttribute('aria-invalid') || 'false') !== 'false';
      if (!userInvalid && !aria) return out;
      const native = userInvalid ? clean(el.validationMessage, 160) : '';
      out += native ? ' [invalid: ' + quote(native) + ']' : ' [invalid]';
      const error = idText(el.getAttribute('aria-errormessage')) || idText(el.getAttribute('aria-describedby'));
      if (error && error !== native) out += ' [error: ' + quote(error) + ']';
      return out;
    }

    // Collects the controls a form submission finds invalid ("invalid" events), around a click or Enter.
    function watchInvalid() {
      const found = [];
      const handler = e => found.push({target: describe(e.target), message: clean(e.target.validationMessage, 160)});
      document.addEventListener('invalid', handler, true);
      window.__agentBrowserInvalid = {found, handler};
      return true;
    }

    function takeInvalid() {
      const w = window.__agentBrowserInvalid;
      if (!w) return [];
      document.removeEventListener('invalid', w.handler, true);
      delete window.__agentBrowserInvalid;
      return w.found;
    }

    function interactive(el, r) {
      if (r && INTERACTIVE_ROLES.has(r)) return true;
      if (el.hasAttribute('onclick')) return true;
      if (draggable(el) || dropTarget(el) || scrollable(el)) return true;
      const tabindex = el.getAttribute('tabindex');
      if (tabindex !== null && +tabindex >= 0 && el.tagName !== 'BODY') return true;
      return false;
    }

    function refFor(el) {
      if (!el.__agentRef) {
        el.__agentRef = prefix + 'e' + (++counter);
      }
      refs.set(el.__agentRef, el);
      return el.__agentRef;
    }

    function ownText(el) {
      let text = '';
      for (const child of el.childNodes) if (child.nodeType === Node.TEXT_NODE) text += child.textContent;
      return clean(text, 200);
    }

    function snapshot(maxLines, framePrefix) {
      prefix = framePrefix || '';
      frames = [];
      const lines = [];
      let truncated = false;
      let hiddenRefs = 0;
      // Past the limit the walk goes on without output, so elements left out still get refs that work.
      const emit = (depth, line) => {
        if (lines.length >= maxLines) { truncated = true; return false; }
        lines.push('  '.repeat(depth) + '- ' + line);
        return true;
      };

      function walk(el, depth) {
        if (SKIP.has(el.tagName.toUpperCase())) return;
        if (el.getAttribute('aria-hidden') === 'true') return;
        if (!visible(el)) return;
        // An iframe gets a ref of its own and a marker; the caller walks the frame's document and puts it under here.
        if (el.tagName === 'IFRAME' || el.tagName === 'FRAME') {
          const n = ariaName(el) || clean(el.getAttribute('title')) || clean(el.getAttribute('name'));
          frames.push(el);
          emit(depth, 'iframe' + (n ? ' "' + n.replace(/"/g, '\\"') + '"' : '') + ' [ref=' + refFor(el) + '] [frame-slot=' + (frames.length - 1) + ']');
          return;
        }
        const r = role(el);
        const isInteractive = interactive(el, r);
        let childDepth = depth;

        if (isInteractive || r) {
          let line = (r || el.tagName.toLowerCase());
          // Containers are named by ARIA or their own text only, not by everything inside them.
          // So are drop zones, which hold the items dropped on them.
          const n = ((CONTAINERS.has(r) && !isInteractive) || (!r && (dropTarget(el) || scrollable(el)))) ? (ariaName(el) || ownText(el)) : name(el);
          if (n) line += ' "' + n.replace(/"/g, '\\"') + '"';
          line += titleOf(el, n);
          if (r === 'heading') line += ' [level=' + el.tagName.slice(1) + ']';
          if (el.tagName === 'A' && el.getAttribute('href')) line += ' [href=' + clean(el.getAttribute('href'), 80) + ']';
          if ('value' in el && ['INPUT','TEXTAREA','SELECT'].includes(el.tagName) && !['checkbox','radio','button','submit'].includes(el.type)) {
            // A password is never shown: the browser may have filled in one of the user's own.
            if (el.type === 'password' && el.value) line += ' [value: ' + el.value.length + ' characters, hidden]';
            else line += ' [value="' + clean(String(el.value), 80) + '"]';
          }
          if (el.tagName === 'SELECT') {
            const opts = [...el.options].slice(0, 25).map(o => clean(o.label || o.text, 40) + (o.selected ? '*' : ''));
            line += ' [options: ' + opts.join(' | ') + (el.options.length > 25 ? ' | …' : '') + ']';
          }
          if (el.type === 'checkbox' || el.type === 'radio') line += el.checked ? ' [checked]' : ' [unchecked]';
          if (el.getAttribute('aria-checked')) line += ' [checked=' + el.getAttribute('aria-checked') + ']';
          if (el.getAttribute('aria-expanded')) line += ' [expanded=' + el.getAttribute('aria-expanded') + ']';
          if (el.getAttribute('aria-selected') === 'true') line += ' [selected]';
          if (el.disabled || el.getAttribute('aria-disabled') === 'true') line += ' [disabled]';
          line += validation(el);
          if (document.activeElement === el) line += ' [focused]';
          if (draggable(el)) line += ' [draggable]';
          if (dropTarget(el)) line += ' [drop target]';
          if (scrollable(el)) line += ' [scrollable]';
          if (isInteractive || r === 'img') line += ' [ref=' + refFor(el) + ']';
          if (!emit(depth, line) && isInteractive) hiddenRefs++;
          childDepth = depth + 1;
          // Leaf-like controls: their text is already in the name.
          if (isInteractive && !['dialog','form','list','listbox','table','navigation','main'].includes(r) &&
              el.tagName !== 'SELECT' && !dropTarget(el) && !scrollable(el) &&
              !el.querySelector('a[href],button,input,select,textarea,[role=button],[role=link],[draggable=true]')) return;
        } else {
          const text = ownText(el);
          const title = titleOf(el, text);
          if (text) emit(depth, 'text: ' + text + title);
          // An icon or other element with no text of its own but a tooltip.
          else if (title) emit(depth, 'generic' + title);
        }

        const children = el.shadowRoot ? [...el.shadowRoot.children, ...el.children] : [...el.children];
        for (const child of children) walk(child, childDepth);
      }

      refs.clear();
      walk(document.body || document.documentElement, 0);
      return {lines, truncated, hidden: hiddenRefs};
    }

    function frameSlot(i) { return frames[i]; }

    function resolve(ref) {
      const el = refs.get(ref);
      if (!el || !el.isConnected) throw new Error('Element ref "' + ref + '" not found. Take a new browser_snapshot.');
      return el;
    }

    function describe(el) {
      const r = role(el);
      // A drop zone is named by its own text, as in the snapshot, not by the items dropped on it.
      const n = CONTAINERS.has(r) ? ariaName(el) : (!r && (dropTarget(el) || scrollable(el))) ? (ariaName(el) || ownText(el)) : name(el);
      return (r || el.tagName.toLowerCase()) + (n ? ' "' + n + '"' : '');
    }

    function point(ref) {
      const el = resolve(ref);
      el.scrollIntoView({block: 'center', inline: 'center', behavior: 'instant'});
      const r = el.getBoundingClientRect();
      const x = r.left + r.width / 2, y = r.top + r.height / 2;
      const hit = document.elementFromPoint(x, y);
      const covered = hit && hit !== el && !el.contains(hit) && !hit.contains(el)
        ? describe(hit) : null;
      return {x, y, target: describe(el), covered};
    }

    // Start and end points for a drag. The start is scrolled to the center; the end is scrolled into view only if
    // it is off-screen, and then both must still be visible, since a drag cannot scroll the page as it goes.
    function dragPoints(from, to) {
      const a = resolve(from), b = resolve(to);
      if (a === b) throw new Error('The drag starts and ends on the same element');
      a.scrollIntoView({block: 'center', inline: 'center', behavior: 'instant'});
      const inView = r => r.left + r.width / 2 >= 0 && r.top + r.height / 2 >= 0 &&
        r.left + r.width / 2 <= innerWidth && r.top + r.height / 2 <= innerHeight;
      if (!inView(b.getBoundingClientRect())) b.scrollIntoView({block: 'nearest', inline: 'nearest', behavior: 'instant'});
      const ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
      if (!inView(ra) || !inView(rb)) {
        throw new Error(from + ' and ' + to + ' do not fit in the viewport together; use browser_resize for a taller viewport');
      }
      const at = (el, r) => {
        const x = r.left + r.width / 2, y = r.top + r.height / 2;
        const hit = document.elementFromPoint(x, y);
        return {x, y, target: describe(el), covered: hit && hit !== el && !el.contains(hit) && !hit.contains(el) ? describe(hit) : null};
      };
      return {from: at(a, ra), to: at(b, rb)};
    }

    // Where to turn the mouse wheel to scroll a box (by ref) or the page (no ref), and how far it can go.
    // For the page the point must not be over an inner scroll box, which would catch the wheel first.
    function scrollPoint(ref) {
      const page = document.scrollingElement || document.documentElement;
      let box = null;
      if (ref) {
        box = resolve(ref);
        while (box && box !== document.body && !scrollable(box)) box = box.parentElement;
        if (!box || box === document.body) box = null;
      }
      // An iframe also catches the wheel (it scrolls its own document), so the page point must avoid one.
      const inner = el => {
        for (let e = el; e && e !== document.body; e = e.parentElement) if (scrollable(e) || e.tagName === 'IFRAME' || e.tagName === 'FRAME') return e;
        return null;
      };
      let x, y;
      if (box) {
        box.scrollIntoView({block: 'nearest', inline: 'nearest', behavior: 'instant'});
        const r = box.getBoundingClientRect();
        const left = Math.max(r.left, 0), top = Math.max(r.top, 0);
        const right = Math.min(r.right, innerWidth), bottom = Math.min(r.bottom, innerHeight);
        x = (left + right) / 2; y = (top + bottom) / 2;
      } else {
        const candidates = [];
        for (const fy of [0.5, 0.25, 0.75, 0.1, 0.9]) for (const fx of [0.5, 0.1, 0.9]) candidates.push([innerWidth * fx, innerHeight * fy]);
        const free = candidates.find(([cx, cy]) => !inner(document.elementFromPoint(cx, cy)));
        [x, y] = free || candidates[0];
      }
      // Name the box by its own ref, which may differ from the ref of an element inside it that was given.
      return Object.assign({x, y, target: box ? describe(box) + ' [ref=' + refFor(box) + ']' : 'the page'}, scrollState(ref ? box : null));
    }

    function scrollState(box) {
      const el = box || document.scrollingElement || document.documentElement;
      return {
        top: Math.round(el.scrollTop), left: Math.round(el.scrollLeft),
        maxTop: Math.max(0, el.scrollHeight - el.clientHeight), maxLeft: Math.max(0, el.scrollWidth - el.clientWidth),
        height: el.clientHeight, width: el.clientWidth,
      };
    }

    function scrollStateOf(ref) {
      if (!ref) return scrollState(null);
      let box = resolve(ref);
      while (box && box !== document.body && !scrollable(box)) box = box.parentElement;
      return scrollState(box && box !== document.body ? box : null);
    }

    // Element box in document coordinates (CSS px), for clipped screenshots.
    function rect(ref) {
      const el = resolve(ref);
      el.scrollIntoView({block: 'center', inline: 'center', behavior: 'instant'});
      const r = el.getBoundingClientRect();
      return {x: r.left + window.scrollX, y: r.top + window.scrollY, vx: r.left, vy: r.top, width: r.width, height: r.height, target: describe(el)};
    }

    function selectAll(ref) {
      const el = resolve(ref);
      el.focus();
      if (typeof el.select === 'function') el.select();
      else if (el.isContentEditable) document.execCommand('selectAll');
      return describe(el);
    }

    function selectOption(ref, values) {
      const el = resolve(ref);
      if (el.tagName !== 'SELECT') throw new Error('Element ' + ref + ' is not a <select>');
      const wanted = new Set(values);
      let matched = [];
      for (const opt of el.options) {
        const hit = wanted.has(opt.value) || wanted.has(opt.label) || wanted.has(opt.text.trim());
        opt.selected = hit;
        if (hit) matched.push(opt.label || opt.value);
      }
      if (!matched.length) throw new Error('No option matched ' + JSON.stringify(values));
      el.dispatchEvent(new Event('input', {bubbles: true}));
      el.dispatchEvent(new Event('change', {bubbles: true}));
      return matched;
    }

    return {snapshot, frameSlot, watchInvalid, takeInvalid, resolve, point, dragPoints, scrollPoint, scrollStateOf, rect, selectAll, selectOption, describe};
  })();
}
""".trimIndent()

    private fun call(expression: String) = "(() => {\n$HELPERS\nreturn $expression;\n})()"

    fun snapshot(maxLines: Int, prefix: String = "") = call("window.__agentBrowser.snapshot($maxLines, ${js(prefix)})")

    /** The iframe element behind a `[frame-slot=N]` marker of the last snapshot in this frame. */
    fun frameSlot(slot: Int) = call("window.__agentBrowser.frameSlot($slot)")

    fun point(ref: String) = call("window.__agentBrowser.point(${js(ref)})")

    fun scrollPoint(ref: String?) = call("window.__agentBrowser.scrollPoint(${ref?.let { js(it) } ?: "null"})")

    fun scrollState(ref: String?) = call("window.__agentBrowser.scrollStateOf(${ref?.let { js(it) } ?: "null"})")

    fun dragPoints(from: String, to: String) = call("window.__agentBrowser.dragPoints(${js(from)}, ${js(to)})")

    /**
     * Notes which elements get drop or dragover listeners, so the snapshot can give drop zones a ref. Runs before
     * the page's own scripts; the listeners themselves are untouched.
     */
    const val DRAG_HOOK = """
        (() => {
          if (window.__agentBrowserDragHook) return;
          window.__agentBrowserDragHook = true;
          const add = EventTarget.prototype.addEventListener;
          const kinds = new Set(['drop', 'dragover', 'dragenter']);
          EventTarget.prototype.addEventListener = function (type, listener, options) {
            if (kinds.has(type) && this instanceof Element) this.__agentDrop = true;
            return add.call(this, type, listener, options);
          };
        })()
    """

    /** The CSS `Canvas` system colour for the root element: the colour Chrome paints behind the page. */
    const val CANVAS_COLOR = """
        (() => {
          const probe = document.createElement('div');
          probe.style.cssText = 'position:absolute;width:0;height:0;background-color:Canvas';
          document.documentElement.appendChild(probe);
          const color = getComputedStyle(probe).backgroundColor;
          probe.remove();
          return color;
        })()
    """

    /**
     * Replaces alert, confirm and prompt so they never block: each logs "[dialog] ..." as a console warning and
     * answers from window.__agentBrowserNextDialog ({accept, text}, set by browser_handle_dialog, used once),
     * or by default with OK for alert and Cancel for confirm and prompt.
     */
    val DIALOGS = """
        (() => {
          if (window.__agentBrowserDialogs) return;
          window.__agentBrowserDialogs = true;
          const take = () => { const r = window.__agentBrowserNextDialog; window.__agentBrowserNextDialog = undefined; return r; };
          const log = (type, message, outcome, byDefault) => console.warn(
            '[dialog] ' + type + ' "' + String(message ?? '').slice(0, 200) + '" -> ' + outcome + (byDefault ? ' (default)' : ''));
          window.alert = function (message) {
            const r = take();
            log('alert', message, r && !r.accept ? 'closed with OK (an alert has no Cancel)' : 'closed with OK', !r);
          };
          window.confirm = function (message) {
            const r = take();
            const ok = r ? !!r.accept : false;
            log('confirm', message, ok ? 'accepted' : 'dismissed', !r);
            return ok;
          };
          window.prompt = function (message, defaultValue) {
            const r = take();
            const ok = r ? !!r.accept : false;
            const value = ok ? (r.text ?? defaultValue ?? '') : null;
            log('prompt', message, ok ? 'accepted with "' + value + '"' : 'dismissed', !r);
            return value;
          };
        })()
    """.trimIndent()

    fun watchInvalid() = call("window.__agentBrowser.watchInvalid()")

    fun takeInvalid() = call("window.__agentBrowser.takeInvalid()")

    fun rect(ref: String) = call("window.__agentBrowser.rect(${js(ref)})")

    fun selectAll(ref: String) = call("window.__agentBrowser.selectAll(${js(ref)})")

    fun selectOption(ref: String, values: List<String>) =
        call("window.__agentBrowser.selectOption(${js(ref)}, [${values.joinToString(",") { js(it) }}])")

    /** Encodes a Kotlin string as a JavaScript string literal. */
    fun js(value: String): String = JsonPrimitive(value).toString()
}
