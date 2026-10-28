import type { ThemeDraft, ThemeEngine, ThemeValidation } from '@soliscode/theme';
import {
  Alert,
  Button,
  Collapse,
  ColorPicker,
  Input,
  List,
  Space,
  Tag,
  Typography,
  type ColorPickerProps,
} from 'antd';
import { useEffect, useRef, useState, type ReactElement } from 'react';

/**
 * The user theme editor (ADR-0020, refining ADR-0017; theme-engine.md). Lists the color themes with
 * provenance, lets the user create or copy one into an owned draft, edit its **semantic anchors** (the
 * ~15 `--sc-color-*` tokens — the editable layer per ADR-0020) with live `:root` preview, and
 * save/delete (owned only — built-in/app themes are read-only, edited only by copy). Optional Tier-0
 * seed ramps (legacy seed-based themes) are tucked behind an "Advanced" panel; component tokens default
 * to their anchors and aren't edited here.
 *
 * Persistence is the {@link ThemeEngine}'s injected store (createConnectionThemeStore). {@code onAction}
 * lets the host record audit events (doc 10 §User-action audit) — the app shell maps them to ACTION_LOG.
 */

/** Friendly labels for the semantic anchors (ADR-0020 Tier-1); unknown tokens fall back to a prettified name. */
const ANCHOR_LABELS: Record<string, string> = {
  '--sc-color-primary': 'Primary',
  '--sc-color-bg-base': 'Background',
  '--sc-color-bg-surface': 'Surface',
  '--sc-color-bg-elevated': 'Elevated surface',
  '--sc-color-border': 'Border',
  '--sc-color-border-strong': 'Strong border',
  '--sc-color-border-subtle': 'Subtle border',
  '--sc-color-text': 'Text',
  '--sc-color-text-secondary': 'Secondary text',
  '--sc-color-text-disabled': 'Disabled text',
  '--sc-color-success': 'Success',
  '--sc-color-warning': 'Warning',
  '--sc-color-error': 'Error',
  '--sc-color-info': 'Info',
  '--sc-color-selected': 'Selected',
  '--sc-color-overlay': 'Overlay',
};

const labelFor = (token: string): string =>
  ANCHOR_LABELS[token] ?? token.replace(/^--sc-color-/, '').replace(/-/g, ' ');

/** The colour object AntD's ColorPicker hands to `onChange` (derived to avoid a deep antd import). */
type PickedColor = Parameters<NonNullable<ColorPickerProps['onChange']>>[0];

/**
 * Serialise a picked colour: keep opaque values as clean hex; preserve alpha (text/overlay anchors are
 * `rgba(...)`) as an `rgba()` string. Both forms are CSS-valid and round-trip through the contrast lint
 * (the oklch parser rejects 8-digit hex, which is exactly what the alpha branch avoids). Exported for test.
 */
export const colorToToken = (color: PickedColor): string =>
  color.toRgb().a < 1 ? color.toRgbString() : color.toHexString();
export function ThemeEditor({
  engine,
  onAction,
}: {
  engine: ThemeEngine;
  onAction?: (action: string, detail: Record<string, unknown>) => void;
}): ReactElement {
  const [draft, setDraft] = useState<ThemeDraft | null>(null);
  const [error, setError] = useState<string | null>(null);
  // Bumped after a save/delete so the list re-reads the engine (which holds the source of truth).
  const [, setVersion] = useState(0);
  const refresh = (): void => {
    setVersion((v) => v + 1);
  };

  // Revert any open live preview if the editor unmounts (e.g. the dialog is closed via its own chrome
  // rather than Cancel/Save), so a transient preview never leaks app-wide with nothing persisted.
  const draftRef = useRef<ThemeDraft | null>(null);
  useEffect(() => {
    draftRef.current = draft;
  }, [draft]);
  useEffect(
    () => () => {
      if (draftRef.current) {
        engine.setColorTheme(engine.current().color);
      }
    },
    [engine]
  );

  const colorThemes = engine.list('color');
  // Saved themes the engine refused to load (#310: a token the rule refuses, or a cycle). They are still
  // stored and count toward the user's cap, but no picker can reach them, so they are listed for deletion.
  const unusable = engine.unusableThemes();

  const beginNew = (): void => {
    const created = engine.createTheme();
    setDraft(created);
    engine.preview(created);
    onAction?.('theme.create', { id: created.id });
  };

  const beginCopy = (id: string): void => {
    const copied = engine.copyTheme(id);
    setDraft(copied);
    engine.preview(copied);
    onAction?.('theme.copy', { from: id, id: copied.id });
  };

  const updateDraft = (next: ThemeDraft): void => {
    setDraft(next);
    engine.preview(next); // live preview on every edit
  };

  const cancel = (): void => {
    setDraft(null);
    setError(null);
    engine.setColorTheme(engine.current().color); // clears the preview, re-applies the active theme
  };

  const save = async (): Promise<void> => {
    if (!draft) {
      return;
    }
    try {
      await engine.saveTheme(draft);
      onAction?.('theme.save', { id: draft.id, name: draft.name });
      setDraft(null);
      setError(null);
      refresh();
    } catch (e) {
      // Keep the draft open + the live preview applied; surface why (invalid draft, or store reject).
      setError(e instanceof Error ? e.message : 'failed to save theme');
    }
  };

  const remove = async (id: string): Promise<void> => {
    try {
      await engine.deleteTheme(id);
      onAction?.('theme.delete', { id });
      setError(null);
      refresh();
    } catch (e) {
      setError(e instanceof Error ? e.message : 'failed to delete theme');
    }
  };

  return (
    <div data-theme-editor="">
      <Space orientation="vertical" style={{ width: '100%' }} size="middle">
        <Button onClick={beginNew}>New theme</Button>
        <List
          size="small"
          dataSource={colorThemes}
          rowKey={(t) => t.id}
          renderItem={(t) => (
            <List.Item
              actions={[
                <Button
                  key="copy"
                  size="small"
                  // A stable hook, like `data-theme-editor` and `data-theme-draft` above it. Not
                  // decoration: a test that reaches this button by ACCESSIBLE NAME pays for a name
                  // computation over the whole rendered shell, which measured 3.7s inside
                  // `app-shell.test.tsx` — most of that test's runtime, and most of the reason it
                  // timed out under suite load (#167).
                  data-theme-copy={t.id}
                  onClick={() => {
                    beginCopy(t.id);
                  }}
                >
                  Copy
                </Button>,
                ...(t.provenance === 'user'
                  ? [
                      <Button
                        key="delete"
                        size="small"
                        danger
                        onClick={() => {
                          void remove(t.id);
                        }}
                      >
                        Delete
                      </Button>,
                    ]
                  : []),
              ]}
            >
              <Space>
                <span>{t.name ?? t.id}</span>
                <Tag>{t.provenance}</Tag>
                {t.mode ? <Tag color={t.mode === 'dark' ? 'default' : 'blue'}>{t.mode}</Tag> : null}
              </Space>
            </List.Item>
          )}
        />
        {unusable.length > 0 ? (
          <List
            size="small"
            header="Saved themes that can no longer be used"
            dataSource={[...unusable]}
            rowKey={(t) => t.id}
            renderItem={(t) => (
              <List.Item
                data-theme-unusable={t.id}
                actions={[
                  <Button
                    key="delete"
                    size="small"
                    danger
                    onClick={() => {
                      void remove(t.id);
                    }}
                  >
                    Delete
                  </Button>,
                ]}
              >
                <Space orientation="vertical" size={0}>
                  <Space>
                    <span>{t.name ?? t.id}</span>
                    <Tag color="warning">unusable</Tag>
                  </Space>
                  <span>{t.reason}</span>
                </Space>
              </List.Item>
            )}
          />
        ) : null}
        {error !== null ? <Alert type="error" showIcon title={error} /> : null}
        {draft ? (
          <DraftEditor
            draft={draft}
            validation={engine.validateDraft(draft)}
            onChange={updateDraft}
            onSave={() => {
              void save();
            }}
            onCancel={cancel}
          />
        ) : null}
      </Space>
    </div>
  );
}

/**
 * The draft pane: editable name + a colour picker per **semantic anchor** (the editable layer,
 * ADR-0020) + an optional "Advanced" panel for legacy seed ramps + a non-blocking contrast warning +
 * actions. Editing an anchor cascades to every component token that aliases it via `var()`.
 */
function DraftEditor({
  draft,
  validation,
  onChange,
  onSave,
  onCancel,
}: {
  draft: ThemeDraft;
  validation: ThemeValidation;
  onChange: (next: ThemeDraft) => void;
  onSave: () => void;
  onCancel: () => void;
}): ReactElement {
  const seedEntries = Object.entries(draft.seeds);
  return (
    <div
      data-theme-draft=""
      style={{ borderTop: '1px solid var(--sc-color-border)', paddingTop: 8 }}
    >
      <Space orientation="vertical" style={{ width: '100%' }} size="small">
        <Typography.Text strong>Editing: {draft.mode} theme</Typography.Text>
        <Input
          aria-label="Theme name"
          value={draft.name}
          onChange={(e) => {
            onChange({ ...draft, name: e.target.value });
          }}
        />
        {Object.entries(draft.semantic).map(([token, value]) => (
          <Space key={token} style={{ justifyContent: 'space-between', width: '100%' }}>
            <span>{labelFor(token)}</span>
            <ColorPicker
              aria-label={token}
              value={value}
              onChange={(color) => {
                onChange({
                  ...draft,
                  semantic: { ...draft.semantic, [token]: colorToToken(color) },
                });
              }}
            />
          </Space>
        ))}
        {seedEntries.length > 0 ? (
          <Collapse
            ghost
            size="small"
            items={[
              {
                key: 'seeds',
                label: 'Advanced: seed ramps',
                children: (
                  <Space orientation="vertical" style={{ width: '100%' }} size="small">
                    {seedEntries.map(([seed, hex]) => (
                      <Space key={seed} style={{ justifyContent: 'space-between', width: '100%' }}>
                        <span>{seed}</span>
                        <ColorPicker
                          aria-label={`${seed} seed`}
                          value={hex}
                          // A seed is #rrggbb: the ramp generator and the token rule (#310) take no alpha.
                          // UNCOVERED by a test (UI wiring); the engine refuses an alpha seed (tested).
                          disabledAlpha
                          onChange={(color) => {
                            onChange({
                              ...draft,
                              seeds: { ...draft.seeds, [seed]: color.toHexString() },
                            });
                          }}
                        />
                      </Space>
                    ))}
                  </Space>
                ),
              },
            ]}
          />
        ) : null}
        {validation.warnings.length > 0 ? (
          <Alert type="warning" showIcon title={validation.warnings.join('; ')} />
        ) : null}
        <Space>
          <Button type="primary" data-theme-save="" onClick={onSave}>
            Save
          </Button>
          <Button onClick={onCancel}>Cancel</Button>
        </Space>
      </Space>
    </div>
  );
}
