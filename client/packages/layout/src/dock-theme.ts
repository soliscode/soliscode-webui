/**
 * The dock-chrome theme bridge (#106; theme-engine.md Tier-2 dock tokens, ADR-0020). Stock
 * `dockview.css` styles its theme classes with literal palettes only — nothing reads our tokens, so
 * the dock ignored the theme entirely (and user theme edits could never reach it). This stylesheet
 * is the binding `built-in-themes.ts` documents: the `--dv-*` chrome variables resolve from the
 * `--sc-dock-*` component tokens (which alias the semantic anchors, so app/user themes flow through
 * natively). Injected once per document by {@link injectDockTheme} — the grid.ts pattern.
 *
 * It also adds the EDGES stock dockview lacks: this dockview version separates tabs and groups by
 * background contrast alone (`.dv-tab` has no border rules; the group separator is a faint
 * translucent line), which the near-neutral palettes render invisible — the demo-review complaint
 * behind #106. Tab dividers, the tab-bar/content boundary, and the group separator are all real
 * 1px borders off the theme's border tokens.
 */

const STYLE_ID = 'sc-dock-theme';

const DOCK_THEME_CSS = `
/* The token bridge: scoped to the two dockview theme classes the shell toggles (light/dark mode);
   user themes flow through the same tokens. */
.dockview-theme-light,
.dockview-theme-dark {
  --dv-group-view-background-color: var(--sc-dock-group-bg);
  --dv-tabs-and-actions-container-background-color: var(--sc-dock-tabbar-bg);
  --dv-activegroup-visiblepanel-tab-background-color: var(--sc-dock-tab-active-bg);
  --dv-inactivegroup-visiblepanel-tab-background-color: var(--sc-dock-tab-active-bg);
  --dv-activegroup-hiddenpanel-tab-background-color: var(--sc-dock-tab-inactive-bg);
  --dv-inactivegroup-hiddenpanel-tab-background-color: var(--sc-dock-tab-inactive-bg);
  --dv-activegroup-visiblepanel-tab-color: var(--sc-dock-tab-text-active);
  --dv-activegroup-hiddenpanel-tab-color: var(--sc-dock-tab-text);
  --dv-inactivegroup-visiblepanel-tab-color: var(--sc-dock-tab-text);
  --dv-inactivegroup-hiddenpanel-tab-color: var(--sc-dock-tab-text);
  --dv-separator-border: var(--sc-dock-sash);
  --dv-paneview-active-outline-color: var(--sc-dock-active-outline);
  --dv-drag-over-background-color: var(--sc-dock-dragover-bg);
  --dv-tab-divider-color: var(--sc-color-border-strong);
}
/* Discernible edges (#106): real borders where stock dockview relies on background contrast —
   off the STRONG border anchor (the generic border reads ~invisible against the neutral
   surfaces; edges that orient the user get the heavier step). */
.dockview-theme-light .dv-tabs-and-actions-container,
.dockview-theme-dark .dv-tabs-and-actions-container {
  border-bottom: 1px solid var(--sc-color-border-strong);
  box-sizing: border-box;
}
.dockview-theme-light .dv-tab,
.dockview-theme-dark .dv-tab {
  border-right: 1px solid var(--sc-color-border-strong);
}
/* Each group's front tab carries the primary accent (inset — no layout shift): with edges on
   every tab, the accent is what says "this one is on top" at a glance. */
.dockview-theme-light .dv-tab.dv-active-tab,
.dockview-theme-dark .dv-tab.dv-active-tab {
  box-shadow: inset 0 2px 0 0 var(--sc-dock-active-outline);
}
`;

/** Injects the dock theme bridge stylesheet once per document (idempotent; no-op without a DOM). */
export function injectDockTheme(): void {
  if (typeof document === 'undefined' || document.getElementById(STYLE_ID) !== null) {
    return;
  }
  const style = document.createElement('style');
  style.id = STYLE_ID;
  style.textContent = DOCK_THEME_CSS;
  document.head.appendChild(style);
}
