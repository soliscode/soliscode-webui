/**
 * The shell's own base stylesheet: the surface the document font cannot reach (#225), and the panel problem
 * state (#273).
 *
 * <p>`font-family` is established on the document root by the ThemeEngine, and everything in the DOM
 * inherits it — except form controls. `<button>`, `<input>`, `<select>` and `<textarea>` do not inherit
 * `font-family`; they fall back to the UA's own control font, measured as `Arial`. So a root
 * declaration leaves every raw control in a different font than the text beside it.
 *
 * <p>The framework renders several raw controls that do not set `font: inherit` themselves — the
 * panel-reload banner's button, the catalog items, the restore and pick buttons (MR review) — and
 * patching each one is the "rule in N places" shape that caused #225 in the first place. One rule,
 * injected once per document, covers them and anything added later.
 *
 * <p><b>`font-family` only, never the `font:` shorthand</b>: the shorthand would also reset the UA's
 * control sizing and weight, which nothing here is asking to change. And a bare element selector, so
 * any class-based rule still wins — AntD styles its own controls through generated classes and is
 * unaffected.
 *
 * <p>Injected beside each `engine.applyTo(...)` — the main window's and the detached dialog window's —
 * because that is where the responsibility for "this document has a font" already lives. Idempotent
 * per document, the `grid.ts`/`dock-theme.ts` pattern. The app's own HTML keeps the same reset for the
 * pre-boot frame, exactly as it keeps a font literal.
 */
const STYLE_ID = 'sc-base-styles';

const BASE_CSS = `
button,
input,
select,
textarea {
  font-family: inherit;
}
/* The panel problem state (ADR-0045 D8, #273): what a panel shows instead of going blank. Shared by the
   pack mount and every portal's error boundary, so it is a class here rather than inline at each site. */
.sc-panel-problem {
  padding: 16px;
  color: var(--sc-color-text-muted);
  font-size: 12px;
}
.sc-panel-problem__title {
  font-weight: 600;
  margin-bottom: 4px;
  color: var(--sc-color-text);
}
.sc-panel-loading {
  padding: 16px;
  color: var(--sc-color-text-muted);
  font-size: 12px;
}
`;

/**
 * Injects the shell's base stylesheet once per document (idempotent; no-op without a DOM).
 *
 * The `typeof` guard rather than a default parameter of `globalThis.document`: the DOM lib types that
 * as always present, which is false under Node — so a `doc === undefined` check against it is dead
 * code to the type checker (`no-unnecessary-condition`) while being the live path on the server. This
 * is the same idiom `grid.ts` and `dock-theme.ts` already use, and it keeps the no-DOM branch testable.
 *
 * @param doc the document to inject into; defaults to the ambient one, or none under Node
 */
export function injectBaseStyles(doc?: Document): void {
  const target = doc ?? (typeof document === 'undefined' ? undefined : document);
  if (target === undefined || target.getElementById(STYLE_ID) !== null) {
    return;
  }
  const style = target.createElement('style');
  style.id = STYLE_ID;
  style.textContent = BASE_CSS;
  target.head.appendChild(style);
}
