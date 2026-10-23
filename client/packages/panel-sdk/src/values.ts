/**
 * What a pack view's declared options and settings become at runtime (ADR-0045 D3, D7). The shell feeds a
 * pack through these and the kit (`@soliscode/panel-sdk/testing`) fakes a context through the SAME ones,
 * so a pack that passes the kit is fed exactly as the shell feeds it (#276).
 */
import {
  valueMatchesDeclaration,
  type Scope,
  type SettingDeclaration,
} from '@soliscode/settings/values';

import type { OptionValue } from './contract.js';
import { asValueRule, type ValueDeclaration, type ViewTypeDeclaration } from './declaration.js';
import { own } from './slots.js';

/** The view's `config` against the declared options: valid values kept, every declared default applied. */
export function resolveOptions(
  viewType: ViewTypeDeclaration,
  config: Readonly<Record<string, unknown>> | undefined
): Readonly<Record<string, OptionValue>> {
  const out: Record<string, OptionValue> = {};
  for (const option of viewType.options) {
    const given = config === undefined ? undefined : own(config, option.id);
    const value =
      given !== undefined && valueMatchesDeclaration(asValueRule(option), given)
        ? given
        : option.default;
    if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') {
      out[option.id] = value;
    }
  }
  return out;
}

/** A pack's declared setting as the settings service registers it. */
export function toSettingDeclaration(decl: ValueDeclaration): SettingDeclaration {
  return {
    id: decl.id,
    title: decl.title ?? decl.id,
    type: decl.type as SettingDeclaration['type'],
    default: decl.default,
    ...(decl.values !== undefined ? { values: [...decl.values] } : {}),
    ...(decl.minimum !== undefined ? { minimum: decl.minimum } : {}),
    ...(decl.maximum !== undefined ? { maximum: decl.maximum } : {}),
    scopes: (decl.scopes ?? []) as Scope[],
  };
}
