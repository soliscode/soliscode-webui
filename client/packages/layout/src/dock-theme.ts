/**
 * The dock-chrome theme bridge (#106; theme-engine.md Tier-2 dock tokens, ADR-0020). Stock
 * `dockview.css` styles its theme classes with literal palettes only — nothing reads our tokens, so
 * the dock ignored the theme entirely (and user theme edits could never reach it). This stylesheet
 * is the binding `built-in-themes.ts` documents: the `--dv-*` chrome variables resolve from the
 * `--sc-dock-*` tokens — COLOURS from the Tier-2 component map (which alias the semantic anchors,
 * so app/user themes flow through natively), and since #134 the three SIZING tokens
 * (`--sc-dock-tabbar-height`/`--sc-dock-tab-pad-x`/`--sc-dock-tab-gap`) from the DENSITY axis, so
 * the dock finally follows compact/normal/spacious. Injected once per document by
 * {@link injectDockTheme} — the grid.ts pattern.
 *
 * Every read carries a LITERAL fallback: this package does not depend on `@soliscode/theme`, and an
 * unset token makes the declaration invalid at computed-value time — which for the strip height
 * would collapse it to `height: auto`, not fall back to dockview's 35px (the same trap the focus
 * ring below records).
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
  /* Density sizing (#134): dockview ships a flat 35px that no density ever reached. */
  --dv-tabs-and-actions-container-height: var(--sc-dock-tabbar-height, 35px);
  /* The chip is align-self:center with line-height:1 — NOT stretched by the strip — so the
     vertical-budget argument does not apply to it; zeroing would only pull the #107 boundary it
     carries away from the strip edge (review). Keep a vertical component. */
  --dv-tab-group-chip-padding: var(--sc-dock-tab-pad-x, 4px) var(--sc-dock-tab-pad-x, 8px);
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
  --dv-paneview-header-border-color: var(--sc-color-border-strong);
  --dv-drag-over-background-color: var(--sc-dock-dragover-bg);
  --dv-drag-over-border-color: var(--sc-dock-active-outline);
  --dv-icon-hover-background-color: var(--sc-color-selected);
  --dv-tab-divider-color: var(--sc-color-border-strong);
}
/* Discernible edges (#106): real borders where stock dockview relies on background contrast —
   off the STRONG border anchor (the generic border reads ~invisible against the neutral
   surfaces; edges that orient the user get the heavier step). INTERNAL tab edges: dockview's
   own 1px divider (::before, colored by the --dv-tab-divider-color binding above) is DEAD in
   default horizontal docks — its rule requires the dv-horizontal class, which the orientation
   setter only applies on a direction CHANGE (the initial value early-returns) — so we draw the
   same divider ourselves, scoped :not(.dv-horizontal): if dockview ever fixes the class, its
   rule takes over and ours stops matching — exactly one divider can ever render (a blanket tab
   border here would risk 2px edges; Codex !291). Only the LAST tab carries a physical trailing
   border. */
.dockview-theme-light .dv-tabs-container:not(.dv-horizontal):not(.dv-tabs-container-vertical) .dv-tab:not(:first-child)::before,
.dockview-theme-dark .dv-tabs-container:not(.dv-horizontal):not(.dv-tabs-container-vertical) .dv-tab:not(:first-child)::before {
  content: ' ';
  position: absolute;
  top: 0;
  left: 0;
  z-index: 5;
  pointer-events: none;
  width: 1px;
  height: 100%;
  background-color: var(--dv-tab-divider-color);
}
/* The tab-bar/content boundary is drawn PER PIECE, not on the container (#107): each tab and
   the empty bar space carry the line, and each group's front tab sets it transparent — the
   connected-tab treatment: active tab and panel read as ONE surface, which is also the
   strongest "this one is open" affordance. The action containers and tab-group chips (chips:
   unused by the shell today; covered so the line never gaps if tab-group support is ever
   exposed — Codex !292) get the line too. */
.dockview-theme-light .dv-tab,
.dockview-theme-dark .dv-tab,
.dockview-theme-light .dv-void-container,
.dockview-theme-dark .dv-void-container,
.dockview-theme-light .dv-pre-actions-container,
.dockview-theme-dark .dv-pre-actions-container,
.dockview-theme-light .dv-left-actions-container,
.dockview-theme-dark .dv-left-actions-container,
.dockview-theme-light .dv-right-actions-container,
.dockview-theme-dark .dv-right-actions-container,
.dockview-theme-light .dv-tab-group-chip,
.dockview-theme-dark .dv-tab-group-chip {
  border-bottom: 1px solid var(--sc-color-border-strong);
  box-sizing: border-box;
}
.dockview-theme-light .dv-tab.dv-active-tab,
.dockview-theme-dark .dv-tab.dv-active-tab {
  border-bottom-color: transparent;
}
.dockview-theme-light .dv-tabs-container .dv-tab:last-child,
.dockview-theme-dark .dv-tabs-container .dv-tab:last-child {
  border-right: 1px solid var(--sc-color-border-strong);
}
/* Each group's front tab carries the primary accent (inset — no layout shift): with edges on
   every tab, the accent is what says "this one is on top" at a glance. */
.dockview-theme-light .dv-tab.dv-active-tab,
.dockview-theme-dark .dv-tab.dv-active-tab {
  box-shadow: inset 0 2px 0 0 var(--sc-dock-active-outline);
}

/* Tab SPACING follows density (#134). dockview hard-codes .dv-tab padding (0.25rem 0.5rem) with
   no --dv-* to bind, so the padding is rewritten here — and the VERTICAL half is zeroed because
   the strip height IS the vertical budget: paired with .sc-panel-tab's height:100%, zero vertical
   padding CENTRES the control row in the strip. (Measured: it does not prevent clipping — nothing
   below the strip clips — it prevents the row bottom-anchoring onto the #107 boundary, which at a
   24px strip puts the controls flush against that line.)

   SCOPED TO THE STRIP, not the theme class: dockview's tab-overflow popover renders .dv-tab rows
   too, and it is prepended into the dockview ROOT, outside this container. A blanket
   .dockview-theme-* .dv-tab also tightened those popover rows to 21px at EVERY density —
   including spacious, where density is supposed to ADD whitespace (review). The popover has no
   strip budget forcing the zero, so it keeps dockview's own padding. */
.dockview-theme-light .dv-tabs-and-actions-container .dv-tab,
.dockview-theme-dark .dv-tabs-and-actions-container .dv-tab {
  padding: 0 var(--sc-dock-tab-pad-x, 8px);
}
/* An inter-control GAP (title → pop-out), so it rides the gap token, not the padding one — an app
   density theme that sets the two differently should get what it asked for (review). */
.dockview-theme-light .dv-tab .dv-default-tab .dv-default-tab-content,
.dockview-theme-dark .dv-tab .dv-default-tab .dv-default-tab-content {
  margin-right: var(--sc-dock-tab-gap, 4px);
}
.dockview-theme-light .dv-tabs-overflow-dropdown-default,
.dockview-theme-dark .dv-tabs-overflow-dropdown-default {
  padding: 0 var(--sc-dock-tab-pad-x, 8px);
}

/* Keyboard focus (#120 review): the tab chrome is inline-styled, so :focus-visible cannot live in
   the components — this injected sheet is the package's CSS vehicle, and the token carries a
   literal fallback (an unset token would otherwise compute outline-style:none and DELETE the UA
   ring — the opposite of this rule's purpose in a host without the ThemeEngine). The link control
   was a third entry here until ADR-0031: the tab now carries a READ-OUT of what the panel follows,
   not a picker, so it is non-interactive and has no ring to theme. */
.sc-popout-button:focus-visible,
.sc-tab-close:focus-visible {
  outline: 2px solid var(--sc-dock-active-outline, #1677ff);
  outline-offset: 1px;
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
