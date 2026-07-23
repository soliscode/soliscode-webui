/**
 * The intent disambiguation picker (ADR-0016 Phase 2, #69): when a raised intent resolves to MORE THAN ONE
 * handler panel, the user chooses which one services it (the FDC3 `raiseIntent` resolver UI). A themed AntD
 * modal with one button per candidate panel (by title); rendered inside the app-shell's ConfigProvider so it
 * inherits the theme, and keyboard-dismissable (Escape / cancel → the caller records a `cancelled` outcome).
 */
import { Button, Modal } from 'antd';
import type { ReactElement } from 'react';

import type { IntentHandler } from './intent-resolver.js';

export interface IntentDisambiguationModalProps {
  /** The raised intent name (shown in the title); `null` when the picker is closed. */
  intent: string | null;
  /** The candidate handler panels (only rendered when ≥2). */
  handlers: IntentHandler[];
  /** The user chose a handler panel. */
  onPick: (panelId: string) => void;
  /** The user dismissed the picker without choosing (Escape / close / backdrop). */
  onCancel: () => void;
}

export function IntentDisambiguationModal({
  intent,
  handlers,
  onPick,
  onCancel,
}: IntentDisambiguationModalProps): ReactElement | null {
  // Unmount entirely when there is no intent (rather than an `open={false}` Modal), so closing it — including
  // a forced close on a live metadata refresh (#69) — leaves no lingering picker button in the DOM.
  if (intent === null) {
    return null;
  }
  return (
    <Modal open title={`Open “${intent}” with…`} footer={null} destroyOnHidden onCancel={onCancel}>
      <div
        className="sc-intent-disambiguation"
        data-intent-disambiguation={intent}
        style={{ display: 'flex', flexDirection: 'column', alignItems: 'stretch', gap: '8px' }}
      >
        {handlers.map((handler) => (
          <Button
            key={handler.panelId}
            block
            data-intent-handler={handler.panelId}
            onClick={() => {
              onPick(handler.panelId);
            }}
          >
            {handler.title}
          </Button>
        ))}
      </div>
    </Modal>
  );
}
