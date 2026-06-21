import { fireEvent, render, screen } from '@testing-library/react';
import { act } from 'react';
import { describe, expect, it } from 'vitest';

import { SettingsForm } from './settings-form.js';
import { SettingsService } from './settings-service.js';
import type { SettingDeclaration } from './types.js';
import { useSetting } from './use-setting.js';

const DECLS: SettingDeclaration[] = [
  { id: 'dark', title: 'Dark mode', type: 'boolean', default: false, scopes: ['global'] },
  {
    id: 'density',
    title: 'Density',
    type: 'enum',
    values: ['compact', 'normal'],
    default: 'normal',
    scopes: ['global'],
  },
  {
    id: 'flash',
    title: 'Flash',
    type: 'integer',
    default: 400,
    minimum: 0,
    maximum: 2000,
    scopes: ['global'],
  },
];

function setup(): { svc: SettingsService; accessor: ReturnType<SettingsService['accessor']> } {
  const svc = new SettingsService();
  svc.registerAll(DECLS);
  return { svc, accessor: svc.accessor({ appId: 'demo' }) };
}

describe('SettingsForm', () => {
  it('renders a labeled control per declaration with the effective value', () => {
    const { accessor } = setup();
    render(<SettingsForm accessor={accessor} declarations={DECLS} scope="global" />);
    expect(screen.getByText('Dark mode')).toBeInTheDocument();
    expect(screen.getByText('Density')).toBeInTheDocument();
    expect(screen.getByRole('switch')).not.toBeChecked();
    expect(screen.getByRole('spinbutton')).toHaveValue('400');
  });

  it('commits a control change to the accessor at the form scope', () => {
    const { accessor } = setup();
    render(<SettingsForm accessor={accessor} declarations={DECLS} scope="global" />);
    fireEvent.click(screen.getByRole('switch')); // toggle Dark mode on
    expect(accessor.get('dark')).toBe(true); // optimistic local write is synchronous
  });
});

describe('useSetting', () => {
  it('reflects the effective value and re-renders on change', async () => {
    const { accessor } = setup();
    function Probe(): React.ReactElement {
      const flash = useSetting<number>(accessor, 'flash');
      return <span data-testid="flash">{flash}</span>;
    }
    render(<Probe />);
    expect(screen.getByTestId('flash')).toHaveTextContent('400'); // default

    await act(async () => {
      await accessor.set('flash', 700, 'global');
    });
    expect(screen.getByTestId('flash')).toHaveTextContent('700');
  });
});
