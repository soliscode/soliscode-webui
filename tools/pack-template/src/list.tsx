/**
 * `example.list`: the bound rows as an antd table, label and (optional) value.
 *
 * React UI goes through `ctx.render`, into the shell's own React tree, so antd follows the shell's
 * theme, density and font. Never call `createRoot` (the kit fails a pack that does).
 */
import type { MountPanel, PanelContext, SlotRow } from '@soliscode/panel-sdk';
import { Table } from 'antd';
import { useEffect, useState, type ReactElement } from 'react';

function rowsOf(ctx: PanelContext): readonly SlotRow[] {
  return ctx.data.mode === 'rows' ? ctx.data.rows() : [];
}

function List({ ctx }: { ctx: PanelContext }): ReactElement {
  const [rows, setRows] = useState(() => rowsOf(ctx));
  // Every subscription is returned from the effect, so it ends when the panel is disposed.
  useEffect(() => {
    if (ctx.data.mode !== 'rows') {
      return undefined;
    }
    return ctx.data.onChange(() => {
      setRows(rowsOf(ctx));
    });
  }, [ctx]);
  const maxRows = typeof ctx.options['maxRows'] === 'number' ? ctx.options['maxRows'] : 20;
  const showValue = ctx.bound('value');
  return (
    <Table
      size="small"
      pagination={false}
      rowKey="key"
      dataSource={rows.slice(0, maxRows).map((row) => ({
        key: row.key,
        // A field can be absent from a row: show a dash, never throw.
        label: String(row.get('label') ?? '—'),
        value: row.get('value') === undefined ? '—' : String(row.get('value')),
      }))}
      columns={[
        { title: 'Label', dataIndex: 'label' },
        ...(showValue ? [{ title: 'Value', dataIndex: 'value', align: 'right' as const }] : []),
      ]}
    />
  );
}

export const listMount: MountPanel = (_element, ctx) => {
  ctx.render(<List ctx={ctx} />);
  return {
    dispose: () => {
      ctx.render(null);
    },
  };
};
