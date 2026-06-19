import { waitFor } from '@testing-library/react';
import { notification } from 'antd';
import { afterEach, describe, expect, it } from 'vitest';

import { createAntdToastNotifier } from './antd-toast-notifier.js';

afterEach(() => {
  notification.destroy();
});

describe('antd toast notifier', () => {
  it('renders a severity-styled toast', async () => {
    const notifier = createAntdToastNotifier({ durationSec: 0 });
    notifier.show({
      key: 'n-1',
      severity: 'warning',
      title: 'Order filled',
      body: 'O-1 filled',
      actions: [],
      onClose: () => undefined,
    });
    await waitFor(() => {
      expect(document.body.textContent).toContain('Order filled');
    });
    expect(document.body.querySelector('.sc-toast-warning')).not.toBeNull();
  });

  it('renders an action button that fires its handler', async () => {
    const notifier = createAntdToastNotifier({ durationSec: 0 });
    let clicked = 0;
    notifier.show({
      key: 'n-2',
      severity: 'info',
      title: 'Needs action',
      actions: [
        {
          label: 'Open blotter',
          onClick: () => {
            clicked += 1;
          },
        },
      ],
      onClose: () => undefined,
    });
    const button = await waitFor(() => {
      const found = Array.from(document.body.querySelectorAll('button')).find(
        (b) => b.textContent === 'Open blotter'
      );
      if (!found) {
        throw new Error('action button not rendered yet');
      }
      return found;
    });
    button.click();
    expect(clicked).toBe(1);
  });

  it('releases the visible slot exactly once when an action dismisses the toast', async () => {
    // AntD destroy() does not fire onClose, so the action path must release itself — and only once.
    const notifier = createAntdToastNotifier({ durationSec: 0 });
    let releases = 0;
    notifier.show({
      key: 'n-3',
      severity: 'error',
      title: 'Rejected',
      actions: [{ label: 'Dismiss', onClick: () => undefined }],
      onClose: () => {
        releases += 1;
      },
    });
    const button = await waitFor(() => {
      const found = Array.from(document.body.querySelectorAll('button')).find(
        (b) => b.textContent === 'Dismiss'
      );
      if (!found) {
        throw new Error('action button not rendered yet');
      }
      return found;
    });
    button.click();
    expect(releases).toBe(1);
  });

  it('shows the overflow group with a live count and invokes onClick', async () => {
    const notifier = createAntdToastNotifier();
    let opened = 0;
    notifier.showOverflow(12, () => {
      opened += 1;
    });
    const notice = await waitFor(() => {
      const el = document.body.querySelector('.sc-toast-overflow');
      if (!el) {
        throw new Error('overflow group not rendered yet');
      }
      return el as HTMLElement;
    });
    expect(notice.textContent).toContain('12 more notifications');
    notice.click();
    expect(opened).toBe(1);
    // (DOM removal on dismissOverflow depends on transitionend, which jsdom doesn't fire — covered e2e.)
    notifier.dismissOverflow();
  });
});
