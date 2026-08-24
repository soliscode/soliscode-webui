import { Button, Tooltip } from 'antd';
import type { ReactElement } from 'react';

import { resolveIcon, type IconRef } from './icon-registry.js';

/** How a container presents its affordances (actions-framework.md): icon-only, text-only, or both. */
export type LabelStyle = 'icon' | 'text' | 'both';

/**
 * The presentational shape a surface hands {@link LabeledAction} — decoupled from the action registry so
 * chrome, toolbars, menus, and rows all render through one primitive (actions-framework.md §Presentation).
 */
export interface LabeledActionModel {
  /** The accessible name; shown as text under `text`/`both`, and the icon button's aria-label under `icon`. */
  label: string;
  /** Named icon token (built-in inline-SVG registry) or `{ asset }` ref; an unregistered name falls back to a placeholder glyph. */
  icon?: IconRef;
  /** Hover tooltip; falls back to `label` when the label text is hidden (an icon-only affordance), so it stays discoverable. */
  description?: string;
  disabled?: boolean;
  /**
   * Toggle state (ADR-0029 §1). **Present ⇒ this affordance is a toggle**, rendered with
   * `aria-pressed` and a `data-pressed` hook the theme styles; absent ⇒ an ordinary button.
   *
   * The *resolved* state, not the declaration: an action declares `icons: { on, off }` and the surface
   * hands over whichever one applies, so this primitive stays decoupled from the action registry the
   * way the rest of its shape already is.
   *
   * `aria-pressed` rather than `aria-checked`, on every surface including the overflow menu — that menu
   * is deliberately a plain button list rather than `role="menu"` (ADR-0019 #70), so `menuitemcheckbox`
   * semantics would be a lie about the surrounding structure.
   *
   * **`'mixed'`** is ARIA's own value for a partially-pressed toggle, used when a multi-row selection
   * disagrees. That is not the "tri-state rendering" ADR-0029 §2 rules out: the control is still
   * disabled and still refuses an ambiguous click, so nothing can be actioned that the user did not
   * see. Omitting the attribute instead would announce it as a plain button and lose that it is a
   * toggle at all; picking a side would be a claim about data that disagrees.
   */
  pressed?: boolean | 'mixed';
  /**
   * A data-backed toggle awaiting its authoritative value (ADR-0029 §2). Rendered `aria-busy` and
   * left showing the OLD state — never flipped early, because an optimistic flip that silently
   * reverts is indistinguishable from success until the revert. The caller also passes
   * `disabled`; this is the *reason*, so assistive technology can say why.
   */
  pending?: boolean;
  onInvoke: () => void;
}

export interface LabeledActionProps {
  action: LabeledActionModel;
  /** The container's effective label-style (user setting → app default → framework default). */
  labelStyle: LabelStyle;
  size?: 'small' | 'middle' | 'large';
  /** Optional identity emitted as `data-action` for tests/e2e. */
  name?: string;
  /**
   * Extra `data-*` attributes for a surface's own test hooks (e.g. a menu item's `data-panel`). Spread
   * **before** the fixed attributes, so a caller can never shadow `data-action`/`data-label-style`.
   */
  data?: Record<string, string>;
}

/**
 * Renders one affordance as an AntD button per the container's `labelStyle`. `labelStyle` is a
 * *preference*: the icon shows only when requested **and** available; text shows when requested **or**
 * there is no icon — so an icon-less action never renders as a blank/placeholder button.
 *  - `icon`  — icon-only when an icon resolves (`aria-label = label`, tooltip = `description || label`),
 *              else falls back to text;
 *  - `text`  — text-only, tooltip = `description` (none when absent);
 *  - `both`  — icon (when available) + text, tooltip = `description` (none when absent).
 */
export function LabeledAction({
  action,
  labelStyle,
  size,
  name,
  data,
}: LabeledActionProps): ReactElement {
  const { label, icon, description, disabled, pressed, pending, onInvoke } = action;
  const resolvedIcon =
    labelStyle === 'icon' || labelStyle === 'both' ? resolveIcon(icon) : undefined;
  // Text shows when the container asks for it, or whenever there's no icon to carry the affordance —
  // never leave a button with neither icon nor text.
  const showText = labelStyle === 'text' || labelStyle === 'both' || resolvedIcon === undefined;
  const tooltip = description ?? (showText ? undefined : label);

  const button = (
    <Button
      size={size}
      disabled={disabled}
      icon={resolvedIcon}
      aria-label={showText ? undefined : label}
      {...(pressed === undefined ? {} : { 'aria-pressed': pressed })}
      {...(pending === true ? { 'aria-busy': true } : {})}
      {...data}
      data-action={name}
      data-label-style={labelStyle}
      {...(pressed === undefined ? {} : { 'data-pressed': String(pressed) })}
      {...(pending === true ? { 'data-pending': 'true' } : {})}
      onClick={onInvoke}
    >
      {showText ? label : null}
    </Button>
  );

  // Wrap in a neutral inline element so the tooltip target still receives hover/focus even when the
  // button is disabled (a disabled native button emits no pointer events, and AntD's icon-only affordance
  // relies on its tooltip to stay discoverable).
  return tooltip !== undefined ? (
    <Tooltip title={tooltip}>
      <span style={{ display: 'inline-flex' }}>{button}</span>
    </Tooltip>
  ) : (
    button
  );
}
