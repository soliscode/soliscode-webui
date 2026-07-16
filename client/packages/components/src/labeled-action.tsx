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
  const { label, icon, description, disabled, onInvoke } = action;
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
      {...data}
      data-action={name}
      data-label-style={labelStyle}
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
