/**
 * `@soliscode/app-schema`: the application-definition JSON Schema (doc 07, ADR-0045 §S7, #277).
 *
 * `app-definition.schema.json` (this package's export of that name) covers the core view types and the
 * first-party panel packs. For a deployment with operator packs, compose one with
 * `appDefinitionSchema` or the `soliscode-app-schema` CLI. The schema is ADVISORY: it describes the
 * document for editors and checks only what publish closes at every metadata version; publish is the
 * authority.
 */
export { appDefinitionSchema, SchemaInputError, type SchemaInputs } from './generate.js';
export { valueSchema, COVERED_TYPES, type Schema } from './values.js';
