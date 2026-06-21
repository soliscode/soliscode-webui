import { useEffect, useState } from 'react';

import type { SettingsAccessor } from './types.js';

/**
 * Subscribe a component to a setting's **effective** value for the given accessor's context
 * (settings-framework.md `useSetting`). Re-renders only when the cascade-resolved value changes;
 * unsubscribes on unmount or when `accessor`/`id` changes.
 */
// Typed hook (settings-framework.md `useSetting<T>`): the caller asserts the value type, mirroring
// SettingsAccessor.get<T>.
// eslint-disable-next-line @typescript-eslint/no-unnecessary-type-parameters
export function useSetting<T>(accessor: SettingsAccessor, id: string): T {
  const [value, setValue] = useState<T>(() => accessor.get<T>(id));
  useEffect(() => {
    setValue(accessor.get<T>(id)); // resync when the accessor or id changes
    return accessor.watch<T>(id, setValue);
  }, [accessor, id]);
  return value;
}
