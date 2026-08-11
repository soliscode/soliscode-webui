import { Button, ColorPicker, Input, InputNumber, Segmented, Select, Space, Switch } from 'antd';
import type { ColorPickerProps } from 'antd';
import type { ReactElement } from 'react';

import type { SettingDeclaration } from './types.js';

/** The props a setting widget receives: its declaration, current value, and a commit callback. `commit`
 *  with `null`/`undefined` clears the scope override (the value falls back through the cascade).
 *  `variant` (ADR-0023): `row` is the settings-surface form; `compact` is the topbar-pin rendition —
 *  only rendered for widgets whose descriptor declares `compact: true`. */
export interface SettingWidgetProps {
  decl: SettingDeclaration;
  value: unknown;
  commit: (next: unknown) => void;
  variant?: 'row' | 'compact';
}

export type SettingWidget = (props: SettingWidgetProps) => ReactElement;

/**
 * A registered widget's descriptor (ADR-0023): the component plus an INTROSPECTABLE compact
 * capability — `pinnable()` reads the flag; nothing ever probe-renders to find out.
 */
export interface SettingWidgetDescriptor {
  widget: SettingWidget;
  /** Whether the widget has an honest compact (topbar-pin) rendition. */
  compact: boolean;
}

/**
 * The widget registry (settings-framework.md §Schema-driven rendering): a declaration's `type` (or a
 * `ui.widget` override) selects the control. Built-ins cover the forms field catalog plus the framework
 * extras (`color`, `soundRef`); apps register custom controls via {@link registerSettingWidget}. Shared by
 * both settings surfaces — {@code SettingsForm} and the global {@code SettingsDialog} — and by the
 * topbar pin strip (compact variant, ADR-0023).
 */
const registry = new Map<string, SettingWidgetDescriptor>();

/** Register a custom setting widget under `name` (matched against a declaration's `ui.widget`, else its
 *  `type`). Overrides a built-in of the same name. The extension point for app-specific controls. A bare
 *  component registers with `compact: false`; pass a descriptor to declare a compact rendition. */
export function registerSettingWidget(
  name: string,
  widget: SettingWidget | SettingWidgetDescriptor
): void {
  registry.set(name, typeof widget === 'function' ? { widget, compact: false } : widget);
}

/** The descriptor a declaration resolves to: `ui.widget` override, else the type built-in, else text. */
function resolveDescriptor(decl: SettingDeclaration): SettingWidgetDescriptor {
  const override = decl.ui?.widget !== undefined ? registry.get(decl.ui.widget) : undefined;
  return override ?? registry.get(decl.type) ?? { widget: TextWidget, compact: false };
}

/** Whether a declaration's resolved widget declares a compact (pinnable) rendition (ADR-0023). */
export function widgetSupportsCompact(decl: SettingDeclaration): boolean {
  return resolveDescriptor(decl).compact;
}

/** Resolve a declaration + value to its control: a `ui.widget` override wins, then the type's built-in,
 *  then a plain text input. Signature unchanged from the pre-registry helper, so callers are untouched. */
export function renderWidget(
  decl: SettingDeclaration,
  value: unknown,
  commit: (next: unknown) => void,
  variant: 'row' | 'compact' = 'row'
): ReactElement {
  // Render as a COMPONENT boundary (not `widget(props)`) so a registered widget may legitimately use
  // hooks — `registerSettingWidget(name, component)` takes a component, per settings-framework.md.
  const { widget: Widget } = resolveDescriptor(decl);
  return <Widget decl={decl} value={value} commit={commit} variant={variant} />;
}

function BooleanWidget({ value, commit }: SettingWidgetProps): ReactElement {
  return (
    <Switch
      checked={value === true}
      onChange={(checked) => {
        commit(checked);
      }}
    />
  );
}

function EnumWidget({ decl, value, commit, variant }: SettingWidgetProps): ReactElement {
  if (variant === 'compact') {
    // The pin rendition (ADR-0023): a one-click Segmented, labeled with the raw values.
    return (
      <Segmented
        size="small"
        aria-label={decl.title}
        value={value as string | number}
        options={(decl.values ?? []).map((v) => ({
          value: v as string | number,
          label: String(v),
        }))}
        onChange={(next) => {
          commit(next);
        }}
      />
    );
  }
  return (
    <Select
      value={value as string | number | undefined}
      style={{ minWidth: 180 }}
      options={(decl.values ?? []).map((v) => ({ value: v as string | number, label: String(v) }))}
      onChange={(next) => {
        commit(next);
      }}
    />
  );
}

function NumberWidget({ decl, value, commit }: SettingWidgetProps): ReactElement {
  return (
    <InputNumber
      value={typeof value === 'number' ? value : undefined}
      min={decl.minimum}
      max={decl.maximum}
      onChange={(next) => {
        commit(next);
      }}
    />
  );
}

function TextWidget({ value, commit }: SettingWidgetProps): ReactElement {
  return (
    <Input
      value={typeof value === 'string' ? value : ''}
      onChange={(e) => {
        commit(e.target.value);
      }}
    />
  );
}

/** The Color object AntD's ColorPicker hands to `onChange` (derived to avoid a deep antd import). */
type PickedColor = Parameters<NonNullable<ColorPickerProps['onChange']>>[0];

/** Serialize a picked colour: opaque → clean hex, translucent → `rgba(...)` (both CSS-valid). Matches the
 *  theme editor's anchor serialization. */
function colorToToken(color: PickedColor): string {
  return color.toRgb().a < 1 ? color.toRgbString() : color.toHexString();
}

function ColorWidget({ value, commit }: SettingWidgetProps): ReactElement {
  return (
    <ColorPicker
      value={typeof value === 'string' ? value : undefined}
      onChange={(color) => {
        commit(colorToToken(color));
      }}
    />
  );
}

/** Play a sound asset for preview; a missing/blocked asset degrades to silence (never throws to the UI). */
function previewSound(ref: string): void {
  try {
    void new Audio(ref).play().catch(() => undefined);
  } catch {
    // No audio support in this environment (e.g. jsdom) — preview is best-effort.
  }
}

function SoundRefWidget({ value, commit }: SettingWidgetProps): ReactElement {
  const ref = typeof value === 'string' ? value : '';
  return (
    <Space.Compact>
      <Input
        value={ref}
        placeholder="sound asset URL"
        style={{ minWidth: 200 }}
        onChange={(e) => {
          commit(e.target.value);
        }}
      />
      <Button
        disabled={ref === ''}
        data-sound-preview=""
        onClick={() => {
          previewSound(ref);
        }}
      >
        Preview
      </Button>
    </Space.Compact>
  );
}

// Built-ins: enum + boolean carry honest compact renditions (ADR-0023 pinnability); the rest are
// row-only — no honest compact form — unless a registered widget overrides.
registry.set('boolean', { widget: BooleanWidget, compact: true });
registry.set('enum', { widget: EnumWidget, compact: true });
registry.set('integer', { widget: NumberWidget, compact: false });
registry.set('number', { widget: NumberWidget, compact: false });
registry.set('decimal', { widget: NumberWidget, compact: false });
registry.set('duration', { widget: NumberWidget, compact: false });
registry.set('string', { widget: TextWidget, compact: false });
registry.set('color', { widget: ColorWidget, compact: false });
registry.set('soundRef', { widget: SoundRefWidget, compact: false });
