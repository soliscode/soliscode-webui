import { ColumnType } from '@soliscode/protocol';
import { describe, expect, it } from 'vitest';

import { DECIMAL_COLUMN_TYPE, INT64_COLUMN_TYPE, TIMESTAMP_COLUMN_TYPE } from './status.js';

describe('the re-exported wire column-type codes', () => {
  it('match the generated protocol enum, so a renumbering cannot drift silently (#126 review)', () => {
    expect(TIMESTAMP_COLUMN_TYPE).toBe(ColumnType.TIMESTAMP);
    expect(DECIMAL_COLUMN_TYPE).toBe(ColumnType.DECIMAL);
    expect(INT64_COLUMN_TYPE).toBe(ColumnType.INT64);
  });
});
