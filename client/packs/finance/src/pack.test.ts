import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import { CONTRACT, parsePackDeclaration } from '@soliscode/panel-sdk';
import { checkPack } from '@soliscode/panel-sdk/testing';
import { describe, expect, it } from 'vitest';

import pack from './index.js';

const declaration: unknown = JSON.parse(
  readFileSync(join(import.meta.dirname, '..', 'pack.json'), 'utf8')
);

describe('the finance pack module agrees with its declaration', () => {
  const parsed = parsePackDeclaration(declaration);

  it('the declaration parses under the shared rules', () => {
    expect(parsed.errors).toEqual([]);
  });

  it('id, version and contract equal pack.json (the shell refuses a module that disagrees)', () => {
    expect(pack.id).toBe(parsed.declaration?.id);
    expect(pack.version).toBe(parsed.declaration?.version);
    expect(pack.contract).toBe(CONTRACT);
  });

  it('every declared view type has a mount, and nothing else does', () => {
    const names = [...(parsed.declaration?.viewTypes.values() ?? [])].map((vt) => vt.name);
    expect(Object.keys(pack.views).sort()).toEqual(names.sort());
  });
});

describe('the panel pack kit (#276)', () => {
  it('the SHIPPED module (canvas renderer) passes, every case of every type', async () => {
    const report = await checkPack(await import('./index.js'), declaration);
    expect(report.failures).toEqual([]);
    expect(report.ran.map((line) => line.split(':')[0])).toEqual([
      'finance.candlestick / every slot bound',
      'finance.candlestick / only the required slots bound',
      'finance.candlestick / every value absent',
      'finance.order-book / every slot bound',
      'finance.order-book / only the required slots bound',
      'finance.order-book / every value absent',
      // Every depth-chart slot is required, so the kit has no "only the required slots" case for it.
      'finance.depth-chart / every slot bound',
      'finance.depth-chart / every value absent',
      'finance.time-and-sales / every slot bound',
      'finance.time-and-sales / only the required slots bound',
      'finance.time-and-sales / every value absent',
      'finance.depth-ladder / every slot bound',
      'finance.depth-ladder / only the required slots bound',
      'finance.depth-ladder / every value absent',
    ]);
  });
});

describe('finance.time-and-sales: the exact declaration (#297)', () => {
  // The shell applies the data declaration, and the kit derives its expectations FROM the declaration,
  // so a change to any public claim here (slot types, required flags, options, settings) is pinned here
  // and nowhere else (Codex design rounds 1 and 2).
  it('matches the published declaration exactly', () => {
    const vt = [...(parsePackDeclaration(declaration).declaration?.viewTypes.values() ?? [])].find(
      (v) => v.name === 'time-and-sales'
    );
    expect(vt).toEqual({
      type: 'finance.time-and-sales',
      name: 'time-and-sales',
      title: 'Time and sales',
      data: { mode: 'rows', window: 200, sort: { slot: 'sequence', dir: 'desc' } },
      slots: {
        sequence: { types: ['int64'], required: true },
        time: { types: ['timestamp'], required: true },
        price: { types: ['decimal', 'float64'], required: true },
        size: { types: ['int64', 'float64', 'decimal'], required: true },
        symbol: { types: ['string'], required: true },
        side: { types: ['string'], required: false },
      },
      options: [
        { id: 'rows', type: 'integer', title: 'Rows shown', default: 50, minimum: 1, maximum: 200 },
        {
          id: 'largeSize',
          type: 'integer',
          title: 'Highlight trades of at least this size (0: off)',
          default: 0,
          minimum: 0,
          maximum: 9007199254740991,
        },
        { id: 'symbolColumn', type: 'boolean', title: 'Symbol column', default: true },
      ],
      settings: [
        {
          id: 'finance.timeAndSales.upColor',
          type: 'color',
          title: 'Up-tick colour',
          scopes: ['global', 'app', 'panel'],
        },
        {
          id: 'finance.timeAndSales.downColor',
          type: 'color',
          title: 'Down-tick colour',
          scopes: ['global', 'app', 'panel'],
        },
      ],
    });
  });
});

describe('finance.depth-ladder: the exact declaration (#298)', () => {
  it('matches the published declaration exactly', () => {
    const vt = [...(parsePackDeclaration(declaration).declaration?.viewTypes.values() ?? [])].find(
      (v) => v.name === 'depth-ladder'
    );
    expect(vt).toEqual({
      type: 'finance.depth-ladder',
      name: 'depth-ladder',
      title: 'Depth ladder',
      data: { mode: 'rows', window: 105, sort: { slot: 'price', dir: 'desc' } },
      slots: {
        symbol: { types: ['string'], required: true },
        price: { types: ['decimal', 'float64'], required: true },
        bidSize: { types: ['int64', 'float64', 'decimal'], required: true },
        askSize: { types: ['int64', 'float64', 'decimal'], required: true },
        volume: { types: ['int64', 'float64', 'decimal'], required: false },
        last: { types: ['bool'], required: false },
      },
      options: [
        {
          id: 'levels',
          type: 'integer',
          title: 'Most rows shown',
          default: 25,
          minimum: 5,
          maximum: 101,
        },
        {
          id: 'tickSize',
          type: 'string',
          title: 'Tick size (empty: derived from the prices)',
          default: '',
        },
        { id: 'autoCenter', type: 'boolean', title: 'Auto-center', default: true },
        { id: 'volumeColumn', type: 'boolean', title: 'Volume column', default: true },
      ],
      settings: [
        {
          id: 'finance.depthLadder.bidColor',
          type: 'color',
          title: 'Bid colour',
          scopes: ['global', 'app', 'panel'],
        },
        {
          id: 'finance.depthLadder.askColor',
          type: 'color',
          title: 'Ask colour',
          scopes: ['global', 'app', 'panel'],
        },
      ],
    });
  });
});
