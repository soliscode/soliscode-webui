import type { ThemeDraft, ThemeEngine, ThemeValidation } from '@soliscode/theme';
import { Alert, Button, ColorPicker, Input, List, Space, Tag, Typography } from 'antd';
import { useEffect, useRef, useState, type ReactElement } from 'react';

/**
 * The user theme editor (ADR-0017; theme-engine.md). Lists the color themes with provenance, lets the
 * user create or copy one into an owned draft, edit its **seed** colours with live `:root` preview, and
 * save/delete (owned only — built-in/app themes are read-only, edited only by copy). Semantic/component
 * fine-tuning is a later slice; seed editing is the ADR's primary "quick reskin" path.
 *
 * Persistence is the {@link ThemeEngine}'s injected store (createConnectionThemeStore). {@code onAction}
 * lets the host record audit events (doc 10 §User-action audit) — the app shell maps them to ACTION_LOG.
 */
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

/** The draft pane: editable name + seed colour pickers + a non-blocking contrast warning + actions. */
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
        {Object.entries(draft.seeds).map(([seed, hex]) => (
          <Space key={seed} style={{ justifyContent: 'space-between', width: '100%' }}>
            <span>{seed}</span>
            <ColorPicker
              aria-label={`${seed} seed`}
              value={hex}
              onChange={(color) => {
                onChange({ ...draft, seeds: { ...draft.seeds, [seed]: color.toHexString() } });
              }}
            />
          </Space>
        ))}
        {validation.warnings.length > 0 ? (
          <Alert type="warning" showIcon title={validation.warnings.join('; ')} />
        ) : null}
        <Space>
          <Button type="primary" onClick={onSave}>
            Save
          </Button>
          <Button onClick={onCancel}>Cancel</Button>
        </Space>
      </Space>
    </div>
  );
}
