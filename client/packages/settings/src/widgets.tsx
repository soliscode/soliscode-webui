import { Button, ColorPicker, Input, InputNumber, Segmented, Select, Space, Switch } from 'antd';
import type { ColorPickerProps } from 'antd';
import { useId, useState, type ReactElement } from 'react';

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
  /**
   * Whether a candidate value would be accepted, without writing it (ADR-0026 §6).
   *
   * REQUIRED, and that is the point. It began optional so isolated renders could omit it, and the
   * fallback — treat everything as acceptable — meant a render site that forgot it silently stopped
   * enforcing, with no type error and no failing test. Two of the three production sites were
   * forgotten exactly that way. Required moves the guarantee from a source-grep test to the
   * compiler; renders that genuinely do not care pass `() => true` and say so.
   */
  validate: (next: unknown) => boolean;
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
  /** See {@link SettingWidgetProps.validate} — required so it cannot be forgotten. */
  validate: (next: unknown) => boolean,
  variant: 'row' | 'compact' = 'row'
): ReactElement {
  // Render as a COMPONENT boundary (not `widget(props)`) so a registered widget may legitimately use
  // hooks — `registerSettingWidget(name, component)` takes a component, per settings-framework.md.
  const { widget: Widget } = resolveDescriptor(decl);
  return <Widget decl={decl} value={value} commit={commit} variant={variant} validate={validate} />;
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

/** `SoundMap`'s existing sentinels — silence, and "fall back to the metadata declaration". */
const SOUND_SILENT = 'none';
/** Exported so the interpreter can use it as the emitted setting's default rather than restating it. */
export const SOUND_DEFAULT_SENTINEL = 'default';

/**
 * The widget name the framework's emitted `sound.<eventClass>` settings select via `ui.widget`
 * (ADR-0027). Exported so the interpreter names it rather than restating the string.
 */
export const SOUND_OVERRIDE_WIDGET = 'sound-override';

/**
 * The tri-state control for a framework-emitted sound override (ADR-0027, #145).
 *
 * The stock {@link SoundRefWidget} is an input plus a Preview that calls `new Audio(ref)`, which is
 * dishonest for these rows: `default` would render as though it were a file path, and previewing
 * `none` genuinely tries to fetch `/none`. T12's three choices are modes, so they are shown as modes.
 *
 * "Default" stores the `'default'` SENTINEL rather than resetting. Resetting reads better, and makes
 * "no override" indistinguishable from "an override equal to the declaration's asset" — so the
 * control could not render its own state and a fresh setting opened as Custom. `SoundMap` already
 * reads `'default'` as "fall back to the declaration", so this is its existing vocabulary.
 */
function SoundOverrideWidget(props: SettingWidgetProps): ReactElement {
  const { value, commit } = props;
  const stored = typeof value === 'string' ? value : SOUND_DEFAULT_SENTINEL;
  const storedMode =
    stored === SOUND_SILENT ? 'silent' : stored === SOUND_DEFAULT_SENTINEL ? 'default' : 'custom';

  // Mode is LOCAL, not derived on every render. Choosing Custom must show the path input before
  // anything is stored — the empty string it would otherwise commit is not a valid ref and would be
  // rejected, snapping the control back to Silent and leaving the input unreachable. Adjusted during
  // render (not in an effect) when the stored value changes underneath, e.g. another window.
  const [mode, setMode] = useState(storedMode);
  const [seenMode, setSeenMode] = useState(storedMode);
  if (storedMode !== seenMode) {
    setSeenMode(storedMode);
    setMode(storedMode);
  }

  return (
    <Space orientation="vertical" size={4}>
      <Segmented
        value={mode}
        options={[
          { label: 'Default', value: 'default' },
          { label: 'Silent', value: 'silent' },
          { label: 'Custom', value: 'custom' },
        ]}
        onChange={(next) => {
          setMode(next);
          if (next === 'default') {
            commit(SOUND_DEFAULT_SENTINEL);
          } else if (next === 'silent') {
            commit(SOUND_SILENT);
          }
          // Custom stores nothing yet — the path input below writes when it holds a valid ref.
        }}
      />
      {mode === 'custom' ? (
        // A sentinel is not a path, so the input starts empty rather than showing `none`/`default`.
        //
        // The commit is wrapped to swallow the inner input's blank-means-RESET. In a bare soundRef
        // field, clearing the box sensibly resets the override; here it is destructive and silent:
        // select Custom over a stored Silent, type something invalid, delete it — and the blank
        // resets a real override. At app scope that uncovers an inherited global value; at global
        // scope it unsilences a muted class. Here blank means "no path chosen yet"; resetting is
        // what the Default mode is for.
        <SoundRefWidget
          {...props}
          value={storedMode === 'custom' ? stored : ''}
          commit={(next) => {
            if (next !== null) {
              commit(next);
            }
          }}
        />
      ) : null}
    </Space>
  );
}

/**
 * A sound asset ref, with a local DRAFT (ADR-0026 §6).
 *
 * The draft is the whole point. A sound ref must be a same-origin relative path, and this control is
 * value-controlled by the settings cascade — so committing every keystroke against a rule that
 * rejects `https:` means the input snaps back the moment someone types the colon, and the field
 * cannot be typed into at all. The draft holds what the user is writing; only a value the service
 * would actually accept is committed.
 *
 * Blank commits `null` rather than `''`, which the form reads as "reset this scope's override" —
 * clearing the box falls back through the cascade instead of storing an empty ref that no rule would
 * accept anyway.
 */
function SoundRefWidget({ value, commit, validate }: SettingWidgetProps): ReactElement {
  const ref = typeof value === 'string' ? value : '';
  const [draft, setDraft] = useState(ref);
  // Adopt the effective value when it changes underneath us (another window, a scope reset, a
  // metadata update) WITHOUT clobbering an in-progress draft on unrelated re-renders. An ACTUAL
  // external change does replace a dirty draft, deliberately: the rest of the settings framework is
  // last-writer-wins across windows, and a control that quietly kept showing a superseded value
  // would be lying about what is stored. Adjusted
  // during render rather than in an effect: an effect would render once with the stale draft and
  // then again with the new one, which is the cascading render `react-hooks` flags.
  const [seenRef, setSeenRef] = useState(ref);
  if (ref !== seenRef) {
    setSeenRef(ref);
    setDraft(ref);
  }

  // Per-instance, because a dialog can render several soundRef fields at once and a hard-coded id
  // would make `aria-errormessage` ambiguous across them.
  const errorId = useId();
  const accepted = draft === '' || validate(draft);
  // The error sits OUTSIDE Space.Compact: Compact clones its children to join their borders and
  // mangles anything that is not a control, so an error node inside it never renders.
  return (
    <>
      <Space.Compact>
        <Input
          value={draft}
          placeholder="sound asset URL"
          status={accepted ? undefined : 'error'}
          aria-invalid={accepted ? undefined : true}
          aria-errormessage={accepted ? undefined : errorId}
          style={{ minWidth: 200 }}
          onChange={(e) => {
            const next = e.target.value;
            setDraft(next);
            if (next === '') {
              commit(null); // clear the override; the form maps null to reset
            } else if (validate(next)) {
              commit(next);
            }
            // ...otherwise hold it on screen unwritten, with the error below.
          }}
        />
        <Button
          disabled={draft === '' || !accepted}
          data-sound-preview=""
          onClick={() => {
            previewSound(draft);
          }}
        >
          Preview
        </Button>
      </Space.Compact>
      {accepted ? null : (
        <div id={errorId} role="alert" className="sc-setting-error">
          must be a same-origin path, such as sounds/ping.mp3
        </div>
      )}
    </>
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
registerSettingWidget(SOUND_OVERRIDE_WIDGET, SoundOverrideWidget);
