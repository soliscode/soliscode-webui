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
  /** Named icon token (built-in inline-SVG registry) or `{ asset }` ref; falls back to a placeholder glyph. */
  icon?: IconRef;
  /** Hover tooltip; falls back to `label` for an icon-only affordance (so it stays discoverable). */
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
}

/**
 * Renders one affordance as an AntD button per the container's `labelStyle`:
 *  - `icon`  — icon-only, `aria-label = label`, tooltip = `description || label`;
 *  - `text`  — text-only, tooltip = `description` (none when absent);
 *  - `both`  — icon + text, tooltip = `description` (none when absent).
 */
export function LabeledAction({
  action,
  labelStyle,
  size,
  name,
}: LabeledActionProps): ReactElement {
  const { label, icon, description, disabled, onInvoke } = action;
  const showIcon = labelStyle === 'icon' || labelStyle === 'both';
  const showText = labelStyle === 'text' || labelStyle === 'both';
  const tooltip = description ?? (labelStyle === 'icon' ? label : undefined);

  const button = (
    <Button
      size={size}
      disabled={disabled}
      icon={showIcon ? resolveIcon(icon) : undefined}
      aria-label={showText ? undefined : label}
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
