---
name: agent-browser
description: Verify front-end work in the IntelliJ "Agent Browser", an embedded Chromium tool window driven through the IDE's MCP server (browser_* tools). Use after changing UI code (HTML, CSS, JS/TS, React, Vue, Svelte, Angular) or when asked to check, test, debug or screenshot a web page, dev server or localhost URL — to open it, read it, click, hover and type, check widths, dark mode and reduced motion, and check console errors and failed requests.
---

# Agent Browser (IntelliJ)

The IntelliJ MCP server (often named `idea`; tools appear as `mcp__<server>__browser_*`) provides an
embedded Chromium browser shown in the IDE's **Agent Browser** tool window, where the user can watch.
Use it to verify front-end changes yourself instead of asking the user to check.

Always pass `projectPath` (the current working directory or project root) with every browser tool call;
without it the IDE may not know which project's browser to use.

## Verification loop

1. Make sure the dev server is running (start it, or use a run configuration, if needed). Note its URL.
2. `browser_navigate` with the URL, e.g. `http://localhost:5173/some/route`.
   - Check the returned `HTTP status`; 4xx/5xx means the route or server is wrong.
3. `browser_snapshot` to read the page. Interactive elements carry `[ref=eN]`. Iframe contents (cross-origin
   and nested too) appear under their `iframe` line with refs such as `f1e3`, used like any other ref;
   `browser_evaluate` runs in the top page only.
4. Interact as a user would: `browser_click`, `browser_hover` (for `:hover` styles, tooltips, hover menus),
   `browser_type` (`submit: true` presses Enter), `browser_select_option`, `browser_press_key` (also
   combinations such as `Shift+Tab` or `Control+A`; copy and paste are refused), `browser_drag` (from one
   ref onto another; the snapshot marks `[draggable]` and `[drop target]`), `browser_scroll` (the page or a
   `[scrollable]` box, with the real wheel; for infinite feeds, scroll to the bottom, `browser_wait_for`
   `networkIdle: true`, repeat). Take a new snapshot after the page changes; refs from an old snapshot may
   be gone.
   For forms, the snapshot marks `[required]` and `[invalid: "message"]` (the error the user sees), and a
   click or Enter that a form's validation stops says which fields are invalid. Test both the error states
   and a valid submission.
5. `browser_wait_for` text that should appear (or disappear) after async work, or `networkIdle: true` before
   a screenshot of a page that loads data, instead of guessing delays.
6. Check for problems:
   - `browser_console_messages` with `level: "warning"` — uncaught exceptions, React/Vue warnings, failed loads.
   - `browser_network_requests` with `onlyFailed: true` — 4xx/5xx and network errors (API calls, assets).
7. For layout or visual changes, `browser_take_screenshot` (`fullPage: true` for long pages, `ref` for a
   single component) and open the returned PNG path with your file-reading tool to look at it.
8. For responsive layouts, repeat the snapshot or screenshot at several widths with `browser_resize`
   (`preset: "mobile"`, `"tablet"`, `"desktop"`, or an exact `width` around a CSS breakpoint). Act on its
   warnings: horizontal overflow, or a page that ignores the mobile width because it lacks
   `<meta name="viewport" content="width=device-width, initial-scale=1">`. Finish with `preset: "reset"`.
9. For themes and accessibility, check `browser_emulate_media` with `colorScheme: "dark"` (and `"light"`) and
   `reducedMotion: "reduce"`; finish with `reset: true`. Pages start in the light scheme (a setting the user
   can change), not the IDE's theme, so a dark-mode bug only shows when you emulate dark.
10. Fix what you find, then `browser_reload` (or rely on hot reload) and repeat from step 3. If the page still
    shows the old version, the browser used its cache: `browser_reload` with `ignoreCache: true`.

## Tips

- `browser_status` reports the plugin version and which features are on, without opening the browser. If a
  tool you need is missing, the installed plugin is older; tell the user to update it.
- Dialogs never block. By default alert is accepted and confirm and prompt are cancelled. To answer one,
  call `browser_handle_dialog` (`accept`, optional `promptText`) before the action that opens it. Each dialog
  is logged to `browser_console_messages` as `[dialog] ...`.
- Screenshots are saved outside the project (system temp `agent-browser/screenshots`, newest 50 kept);
  do not copy them into the repository unless asked.
- The user may turn off `browser_evaluate` in Settings → Tools → Agent Browser; then use the other tools.

- Prefer `browser_snapshot` over screenshots for reading text and structure; it is cheaper and exact.
- `browser_evaluate` runs a JavaScript expression and returns JSON — useful for computed styles, element
  sizes, app state or `localStorage`. Wrap statements in an IIFE: `(() => { ...; return x; })()`.
- Bare hosts such as `localhost:3000` are opened as `http://`.
- `browser_resize` and `browser_emulate_media` stay in effect across navigations; tool results show the
  active `Viewport:` and `Media:`.
- The network list restarts at each `browser_navigate` and `browser_reload`; the console keeps recent history across pages.
  Pass `clear: true` to `browser_console_messages` to start fresh before reproducing an issue.
- Each tool call must finish within about 30 seconds; for slow pages, navigate first, then `browser_wait_for`.

## If the browser_* tools are not listed

Older setups expose IDE tools only through the router tool `execute_tool`. Call them there with a
shell-style command line, for example:

```
browser_navigate --url http://localhost:5173
browser_type --ref e1 --text "hello world" --submit true
browser_select_option --ref e2 --values '["blue"]'
browser_evaluate --expression "document.querySelector('h1').textContent"
```

If no browser tools exist at all, the Agent Browser plugin is not installed or the IDE's MCP server is not
enabled (Settings → Tools → MCP Server); tell the user.
