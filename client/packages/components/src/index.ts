export {
  ROW_ACTION_COLUMN_ID,
  SolisGrid,
  computeRange,
  flashDirection,
  type GridColumn,
  type GridRowSource,
  type GridSelectionSnapshot,
  type GridVisibility,
  type RowActionCellHandle,
  type RowActionColumn,
  type RowAffordance,
  type SolisGridOptions,
  type ViewportRange,
} from './grid.js';
export {
  type TableViewConfig,
  type TableColumnConfig,
  type ColumnGroup,
  type EditBinding,
  type HierarchyConfig,
  type GridSortSpec,
} from './table-config.js';
export {
  type ChartViewConfig,
  type GaugeBinding,
  type PieBinding,
  type ScatterBinding,
  type HistogramBinding,
  type HeatmapBinding,
  type ChartYAxisSide,
  type ChartType,
  type ChartSeries,
  type ChartXAxis,
} from './chart-config.js';
export {
  SolisChart,
  parseChartViewState,
  type SolisChartProps,
  type RegionLabel,
  type ChartHistorySource,
  type ChartRangeBridge,
  type ChartThemeSource,
  type ChartPanelHost,
  type ChartVisibility,
  type ChartViewState,
  type ChartRowNote,
} from './solis-chart.js';
export { ChartRowNoteBand, formatRowNote } from './chart-row-note.js';
export {
  buildChartOption,
  buildSeries,
  registerChartOptionBuilder,
  registerChartType,
  type ChartOptionBuilder,
  type ChartSeriesBuilder,
  type ChartSeriesOption,
  type SeriesInstanceRef,
} from './chart-options.js';
export {
  createSeriesFeeds,
  createSeriesKeyController,
  createFlushScheduler,
  type SeriesFeed,
  type SeriesInstance,
  type SeriesKeyController,
  type SeriesReconcileResult,
  type ChartTarget,
  type ChartDatum,
  type FlushScheduler,
  type Raf,
} from './chart-stream.js';
export {
  COLUMN_TYPE,
  INTL_DATE_KEYS,
  INTL_EXTRA_KEYS,
  INTL_NUMBER_KEYS,
  checkIntlOptions,
  expandDecimal,
  isRenderableFormat,
  resolveFormatter,
  type ColumnFormat,
  type ColumnFormatter,
  type IntlColumnFormat,
  type IntlFormatOptions,
  type PatternColumnFormat,
  type FormatGrammar,
  type PatternFormatSpec,
} from './value-format.js';
export {
  DatePatternError,
  formatWithDatePattern,
  isUsableTimeZone,
  parseDatePattern,
  type DateFormatOptions,
  type DatePattern,
} from './date-pattern.js';
export {
  PatternError,
  formatWithPattern,
  isRoundingMode,
  parseNumberPattern,
  type NumberPattern,
  type RoundingMode,
} from './decimal-pattern.js';
export {
  type GridViewState,
  parseGridViewState,
  resizeColumn,
  moveColumn,
  hideColumn,
  showColumn,
  resetColumns,
  setColumnPin,
  MIN_COLUMN_WIDTH,
} from './grid-view-state.js';
export {
  type GridFilter,
  type GridFilterClause,
  type GridFilterOp,
  serializeFilter,
  parseGridFilter,
} from './grid-filter.js';
export {
  resolveColumnModel,
  humanizeColumnTitle,
  type ColumnModel,
  type ColumnDescriptor,
  type ResolvedLeafColumn,
  type HeaderCell,
  type HeaderRow,
} from './column-model.js';
export {
  preflightEditBinding,
  buildEditParams,
  type EditPreflight,
  type EditParams,
} from './edit-binding.js';
export {
  createNotificationRowSource,
  NOTIFICATION_COLUMNS,
  type NotificationRowSource,
} from './notification-row-source.js';
export {
  NotificationPanel,
  type NotificationPanelProps,
  type NotificationThemeSource,
} from './notification-panel.js';
export {
  compileField,
  compileFields,
  buildCommandParams,
  fromCommandValue,
  compareDecimal,
  type FieldContract,
  type ParamDeclaration,
  type ParamType,
  type BuildParamsResult,
  type ParamError,
} from './field-contract.js';
export {
  CommandForm,
  type CommandDefinition,
  type CommandFormProps,
  type FieldDeclaration,
  type FormLayout,
  type FormNotice,
} from './command-form.js';
export { compileRules, ruleValue, type CompiledRules, type RuleOutcome } from './param-rules.js';
export {
  createNotificationCenter,
  SEVERITIES,
  type Notification,
  type ClientNotification,
  type NotificationCenter,
  type NotificationCenterOptions,
  type NotificationActionData,
  type NotificationSeverity,
} from './notification-center.js';
export {
  createToastPolicy,
  type ToastPolicy,
  type ToastPolicyOptions,
  type ToastOutcome,
} from './toast-policy.js';
export {
  createToastPresenter,
  type ToastNotifier,
  type ToastView,
  type ToastPresenterOptions,
} from './toast-presenter.js';
export {
  createSoundMap,
  type SoundMap,
  type SoundMapOptions,
  type SoundDeclaration,
  type SoundOverride,
} from './sound-map.js';
export {
  createSoundEngine,
  type SoundEngine,
  type SoundEngineOptions,
  type SoundPlayer,
} from './sound-engine.js';
export { createAntdToastNotifier, type AntdToastNotifierOptions } from './antd-toast-notifier.js';
export { createAudioContextPlayer } from './audio-context-player.js';
export {
  createNotificationRuntime,
  type NotificationRuntime,
  type NotificationRuntimeOptions,
  type NotificationSource,
} from './notification-runtime.js';
export { openChoicePopup, type ClosePopup, type ClosePopupOptions } from './choice-popup.js';
export { claimEscape, pushEscapeLayer } from './escape-layers.js';
export {
  LabeledAction,
  plainOptions,
  type ActionChoice,
  type ChoiceOption,
  type LabeledActionModel,
  type LabeledActionProps,
  type LabelStyle,
} from './labeled-action.js';
export {
  builtinIcon,
  resolveIcon,
  registerIconPath,
  iconElement,
  iconSetLoaded,
  loadIconSet,
  type IconRef,
} from './icon-registry.js';
export type { BuiltinIcon } from './gen/icons-builtin.js';
export { createInlineAffordance, type InlineAffordance } from './inline-affordance.js';
// The asset-ref rule (ADR-0026), re-exported from its leaf (ADR-0054 D2). The app-shell interpreter
// needs it for `soundRef` defaults, whose sink lives in @soliscode/settings.
export { isSafeAssetRef } from '@soliscode/theme/asset-ref';
export {
  ChartRangeControl,
  formatRangeLabel,
  type ChartRangeControlProps,
  type ChartRangeOption,
} from './chart-range-control.js';
