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

    function interactive(el, r) {
      if (r && INTERACTIVE_ROLES.has(r)) return true;
      if (el.hasAttribute('onclick')) return true;
      const tabindex = el.getAttribute('tabindex');
      if (tabindex !== null && +tabindex >= 0 && el.tagName !== 'BODY') return true;
      return false;
    }

    function refFor(el) {
      if (!el.__agentRef) {
        el.__agentRef = 'e' + (++counter);
      }
      refs.set(el.__agentRef, el);
      return el.__agentRef;
    }

    function ownText(el) {
      let text = '';
      for (const child of el.childNodes) if (child.nodeType === Node.TEXT_NODE) text += child.textContent;
      return clean(text, 200);
    }

    function snapshot(maxLines) {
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
        const r = role(el);
        const isInteractive = interactive(el, r);
        let childDepth = depth;

        if (isInteractive || r) {
          let line = (r || el.tagName.toLowerCase());
          // Containers are named by ARIA or their own text only, not by everything inside them.
          const n = (CONTAINERS.has(r) && !isInteractive) ? (ariaName(el) || ownText(el)) : name(el);
          if (n) line += ' "' + n.replace(/"/g, '\\"') + '"';
          line += titleOf(el, n);
          if (r === 'heading') line += ' [level=' + el.tagName.slice(1) + ']';
          if (el.tagName === 'A' && el.getAttribute('href')) line += ' [href=' + clean(el.getAttribute('href'), 80) + ']';
          if ('value' in el && ['INPUT','TEXTAREA','SELECT'].includes(el.tagName) && !['checkbox','radio','button','submit'].includes(el.type)) {
            line += ' [value="' + clean(String(el.value), 80) + '"]';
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
          if (document.activeElement === el) line += ' [focused]';
          if (isInteractive || r === 'img') line += ' [ref=' + refFor(el) + ']';
          if (!emit(depth, line) && isInteractive) hiddenRefs++;
          childDepth = depth + 1;
          // Leaf-like controls: their text is already in the name.
          if (isInteractive && !['dialog','form','list','listbox','table','navigation','main'].includes(r) &&
              el.tagName !== 'SELECT' && !el.querySelector('a[href],button,input,select,textarea,[role=button],[role=link]')) return;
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
      if (truncated) {
        lines.push('… (truncated at ' + maxLines + ' lines' +
          (hiddenRefs ? '; ' + hiddenRefs + ' more interactive elements not shown: raise maxLines to see them' : '') + ')');
      }
      return lines.join('\n');
    }

    function resolve(ref) {
      const el = refs.get(ref);
      if (!el || !el.isConnected) throw new Error('Element ref "' + ref + '" not found. Take a new browser_snapshot.');
      return el;
    }

    function describe(el) {
      const r = role(el);
      const n = CONTAINERS.has(r) ? ariaName(el) : name(el);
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

    // Element box in document coordinates (CSS px), for clipped screenshots.
    function rect(ref) {
      const el = resolve(ref);
      el.scrollIntoView({block: 'center', inline: 'center', behavior: 'instant'});
      const r = el.getBoundingClientRect();
      return {x: r.left + window.scrollX, y: r.top + window.scrollY, width: r.width, height: r.height, target: describe(el)};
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

    return {snapshot, resolve, point, rect, selectAll, selectOption, describe};
  })();
}
""".trimIndent()

    private fun call(expression: String) = "(() => {\n$HELPERS\nreturn $expression;\n})()"

    fun snapshot(maxLines: Int) = call("window.__agentBrowser.snapshot($maxLines)")

    fun point(ref: String) = call("window.__agentBrowser.point(${js(ref)})")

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

    fun rect(ref: String) = call("window.__agentBrowser.rect(${js(ref)})")

    fun selectAll(ref: String) = call("window.__agentBrowser.selectAll(${js(ref)})")

    fun selectOption(ref: String, values: List<String>) =
        call("window.__agentBrowser.selectOption(${js(ref)}, [${values.joinToString(",") { js(it) }}])")

    /** Encodes a Kotlin string as a JavaScript string literal. */
    fun js(value: String): String = JsonPrimitive(value).toString()
}
