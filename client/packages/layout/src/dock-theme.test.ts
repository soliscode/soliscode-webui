import { afterEach, describe, expect, it } from 'vitest';

import { injectDockTheme } from './dock-theme.js';

describe('dock theme bridge (#106)', () => {
  afterEach(() => {
    document.getElementById('sc-dock-theme')?.remove();
  });

  it('injects the bridge stylesheet once (idempotent)', () => {
    injectDockTheme();
    injectDockTheme();
    const styles = document.querySelectorAll('#sc-dock-theme');
    expect(styles).toHaveLength(1);
  });

  it('binds the dock chrome to the theme tokens and draws the missing edges', () => {
    injectDockTheme();
    const css = document.getElementById('sc-dock-theme')?.textContent ?? '';
    // The load-bearing bindings: chrome surfaces + text resolve from the Tier-2 dock tokens…
    expect(css).toContain('--dv-group-view-background-color: var(--sc-dock-group-bg)');
    expect(css).toContain(
      '--dv-tabs-and-actions-container-background-color: var(--sc-dock-tabbar-bg)'
    );
    expect(css).toContain(
      '--dv-activegroup-visiblepanel-tab-background-color: var(--sc-dock-tab-active-bg)'
    );
    expect(css).toContain('--dv-separator-border: var(--sc-dock-sash)');
    // …and the edge rules stock dockview lacks are real borders off the STRONG border anchor,
    // with the front tab of each group carrying the primary accent. INTERNAL tab edges are OUR
    // divider, mutually exclusive with dockview's (dead in default horizontal docks — see the
    // stylesheet comment): ours matches only :not(.dv-horizontal), so exactly one can render
    // and edges can never double to 2px (Codex !291). The physical border applies ONLY to the
    // last tab.
    expect(css).toContain('--dv-tab-divider-color: var(--sc-color-border-strong)');
    // Keyboard focus is an explicit contract (#120 review), not a UA accident: the tab chrome's
    // three controls get a themed :focus-visible ring from this sheet (inline styles can't).
    expect(css).toContain('.sc-link-control:has(.sc-link-select:focus-visible)');
    expect(css).toContain('.sc-popout-button:focus-visible');
    expect(css).toContain('.sc-tab-close:focus-visible');
    // The literal fallback is load-bearing: an unset token computes outline-style:none (ring DELETED).
    expect(css).toContain('outline: 2px solid var(--sc-dock-active-outline, #1677ff)');
    expect(css).toContain(':not(.dv-horizontal)');
    expect(css).toContain('background-color: var(--dv-tab-divider-color)');
    // The tab-bar/content boundary is per-piece (#107): tabs + the void + action containers
    // carry the line, the ACTIVE tab punches through it (transparent) so it merges with its
    // panel — never a container-wide border that would run under the active tab.
    expect(css).toContain('border-bottom: 1px solid var(--sc-color-border-strong)');
    expect(css).toContain('.dv-void-container');
    expect(css).toContain('.dv-tab-group-chip');
    expect(css).toContain('border-bottom-color: transparent');
    expect(css).not.toMatch(/\.dv-tabs-and-actions-container[^{]*\{[^}]*border-bottom/);
    expect(css).toContain('.dv-tab:last-child');
    expect(css).not.toMatch(/\.dv-tab \{[^}]*border-right/);
    expect(css).toContain('.dv-tab.dv-active-tab');
    expect(css).toContain('inset 0 2px 0 0 var(--sc-dock-active-outline)');
    // Scoped to the dockview theme classes only — an unthemed dock keeps stock rendering.
    expect(css).toContain('.dockview-theme-light .dv-tab');
    expect(css).toContain('.dockview-theme-dark .dv-tab');
  });

  it('sizes the tab chrome from the DENSITY axis, with literal fallbacks (#134)', () => {
    injectDockTheme();
    const css = document.getElementById('sc-dock-theme')?.textContent ?? '';
    // The strip height, the tab padding dockview exposes no variable for, and the sibling
    // surfaces in the same strip all read the density-axis sizing tokens.
    expect(css).toContain(
      '--dv-tabs-and-actions-container-height: var(--sc-dock-tabbar-height, 35px)'
    );
    expect(css).toContain('padding: 0 var(--sc-dock-tab-pad-x, 8px)');
    expect(css).toContain('margin-right: var(--sc-dock-tab-pad-x, 4px)');
    expect(css).toContain('.dv-tabs-overflow-dropdown-default');
    expect(css).toContain('--dv-tab-group-chip-padding: 0 var(--sc-dock-tab-pad-x, 8px)');

    // Every sizing read carries a LITERAL fallback: this package doesn't depend on the theme
    // package, and an unset token is invalid-at-computed-value-time — which for the strip height
    // collapses it to `height: auto` rather than falling back to dockview's 35px.
    for (const decl of [
      'var(--sc-dock-tabbar-height, 35px)',
      'var(--sc-dock-tab-pad-x, 8px)',
      'var(--sc-dock-tab-pad-x, 4px)',
    ]) {
      expect(css).toContain(decl);
    }
    // The VERTICAL padding is zeroed, not merely reduced: dockview's 4px top/bottom on a
    // border-box tab plus the #107 1px boundary would leave 15px of a 24px compact strip and
    // clip the 20px controls this change exists to protect.
    expect(css).not.toMatch(/\.dv-tab,[\s\S]{0,80}padding: var\(/);
    expect(css).not.toContain('padding: var(--sc-pad)');
  });
});
