/**
 * The DESCRIBED part of the application-definition schema (ADR-0045 §S7, #277): every section of the
 * document and the objects under it, by property, for editor hover and completion.
 *
 * It constrains NOTHING, by construction: these nodes carry only `description`, `examples`,
 * `properties`, `items`, `additionalProperties` (whose subschemas are themselves description-only),
 * `$ref`, `$defs` and `$comment`. None of those keywords can make a document invalid. Publish reads raw
 * JSON and ignores, coerces or nulls much of what it reads, so any `type` or `enum` written here would
 * underline documents the server publishes. `schema.test.ts` walks this tree and fails on any other
 * keyword. Constraints live only in `generate.ts`, where publish closes a set at every metadata version.
 *
 * A node whose `$comment` starts with "opaque:" describes its whole subtree: a plugin's own `config`,
 * say, whose keys belong to the plugin, not the document.
 */

/** A description-only schema node. */
export interface Described {
  readonly description?: string;
  readonly examples?: readonly unknown[];
  readonly properties?: Readonly<Record<string, Described>>;
  readonly items?: Described;
  readonly additionalProperties?: Described;
  readonly $ref?: string;
  readonly $comment?: string;
}

const DOC = 'doc 07 (docs/design/system/07-metadata-schema.md)';

const leaf = (description: string, examples?: readonly unknown[]): Described =>
  examples === undefined ? { description } : { description, examples };
const obj = (description: string, properties: Record<string, Described>): Described => ({
  description,
  properties,
});
const arr = (description: string, items: Described): Described => ({ description, items });
/** An object keyed by author-chosen ids, each value described by `value`. */
const map = (description: string, value: Described): Described => ({
  description,
  additionalProperties: value,
});
/** One chrome container (ADR-0023, ADR-0029). */
const CHROME_CONTAINER: Described = obj('A chrome container.', {
  labelStyle: leaf('How action labels show.', ['icon', 'text', 'both']),
  pins: arr('Settings and actions pinned to it.', leaf('An id.')),
});
const opaque = (description: string, why: string): Described => ({
  description,
  $comment: `opaque: ${why}`,
});
const ref = (name: string): Described => ({ $ref: `#/$defs/${name}` });

/** Completion lists. Hand-kept; a stale one costs a suggestion, never a false error. */
const SUGGESTIONS = {
  chartTypes: ['line', 'area', 'bar', 'gauge', 'pie', 'scatter', 'histogram', 'heatmap'],
  settingTypes: [
    'string',
    'integer',
    'number',
    'decimal',
    'boolean',
    'enum',
    'color',
    'duration',
    'soundRef',
  ],
  settingScopes: ['global', 'app', 'panel', 'view'],
  tableTypes: ['source', 'virtual'],
} as const;

const iconDefs = {
  icon: {
    description:
      'An icon: a Phosphor icon name (`"ph:star"`) or `{ "asset": "<same-origin path>" }` (ADR-0030, ADR-0026).',
    properties: { asset: leaf('A same-origin relative path to an image asset.') },
  },
  icons: obj('Two-state icons for a toggle action.', {
    on: leaf('The icon while the state is on.'),
    off: leaf('The icon while the state is off.'),
  }),
} satisfies Record<string, Described>;

const action: Described = obj(
  'An action (ADR-0019, doc 07 §Actions and chrome): what it does (`target`), where it is offered (`menuLocation`, `toolbars`, `placement`) and when (`visibleWhen`, `enabledWhen`, `selection`).',
  {
    name: leaf('The action id, unique within its scope (app, panel or view).'),
    label: leaf('The text shown for the action.'),
    description: leaf('A longer description, shown as a tooltip.'),
    icon: ref('icon'),
    icons: ref('icons'),
    control: leaf(
      'How the action is presented: a button, a toggle, a dropdown of choices (ADR-0019, #227).',
      ['button', 'toggle', 'dropdown']
    ),
    primary: leaf('Whether this is the primary action of its group.'),
    menuLocation: leaf('The menu path the action is listed under (ADR-0029).'),
    menuGroup: leaf('The group the action is listed in, within its location.'),
    menuOrder: leaf('The order within its group.'),
    placement: leaf('Where the action is offered (1.9, ADR-0029).', [
      'menu',
      'context',
      'row-inline',
    ]),
    toolbars: map(
      'Per toolbar container (`topbar`, `view-toolbar`, `panel-header`): how the action appears there.',
      leaf('How the action appears in this toolbar.', ['pinned', 'available'])
    ),
    visibleWhen: leaf('An expression (doc 07, ADR-0019): the action is shown only when it holds.'),
    enabledWhen: leaf('An expression: the action is enabled only when it holds.'),
    requiredRoles: arr('Roles a user must hold to see the action.', leaf('A role name.')),
    optionsFromServer: leaf("Whether a dropdown's choices come from the server (#227)."),
    choiceValues: leaf('The values a dropdown offers.'),
    selection: obj('What the action needs selected (ADR-0019 B5).', {
      mode: leaf('How rows are taken from the selection.'),
      min: leaf('The fewest rows that enable the action.'),
      max: leaf('The most rows that enable the action.'),
    }),
    state: obj("A toggle's state source: a setting, or a column of a row in a table (ADR-0019).", {
      setting: leaf('The setting id the toggle reflects.'),
      table: leaf('The table holding the state row.'),
      key: leaf("The state row's key."),
      column: leaf('The column holding the state.'),
      when: leaf('An expression deciding the on state.'),
    }),
    target: obj(
      'What the action does: run a command, open a panel, raise an intent, or a built-in.',
      {
        command: leaf('The command to run.'),
        bind: map(
          "The command's params, each bound to a column, a selection value or a literal (doc 07 §Actions).",
          opaque('A param binding.', 'its shape depends on the param and the target mode')
        ),
        mode: leaf('How the command is invoked: a form for its params, or submitted at once.', [
          'form',
          'submit',
        ]),
        bulk: leaf('How a multi-row selection is sent.'),
        confirm: leaf('Ask before running, with this text.'),
        param: leaf('The param a dropdown choice is sent as.'),
        openPanel: leaf('The panel to open.'),
        intent: leaf('The intent to raise (doc 07 §Panel linking).'),
        context: opaque(
          'The context the intent carries.',
          'a FDC3 context object, whose shape is its type'
        ),
        builtin: leaf('A built-in action.', ['notifications', 'settings', 'add-panel']),
      }
    ),
  }
);

const columnFormat = opaque(
  'How the column renders its values: `pattern` or `intl` (doc 07 §A column `format`, ADR-0034).',
  'pattern and Intl option sets are versioned and locale-dependent; publish checks them'
);

const viewColumn = obj('A column of a table view (doc 07 §Panels and views).', {
  ref: leaf("The table column's id."),
  title: leaf('The header text.'),
  width: leaf('The width in pixels.'),
  align: leaf('Text alignment.'),
  pinned: leaf('Pin the column to a side.'),
  flashOnChange: leaf('Flash the cell when its value changes.'),
  searchable: leaf('Offer the column to Search (a text column, 1.19).'),
  hidden: leaf('Hidden until the user shows it from the column chooser (1.20).'),
  format: columnFormat,
});

const viewConfig = obj(
  "A core view's configuration: table (`columns`, `defaultSort`, …), chart (`chartType`, `series`, …), form (`command`) or record. A PACK view's `config` holds its declared options instead.",
  {
    command: leaf('A form view: the command it submits.'),
    layout: obj(
      'A form view: its sections and columns (1.34, ADR-0055 D5). Every param is placed once.',
      {
        sections: arr(
          'The sections, in order.',
          obj('A section.', {
            title: leaf('The section heading.'),
            columns: leaf('How many columns its fields flow in, 1 to 4 (default 1).'),
            fields: arr('The params it places, in order.', leaf('A param id.')),
          })
        ),
      }
    ),
    onSuccess: leaf('A form view: what a successful result does (1.34, ADR-0055 D6).', [
      'keep',
      'reset',
      'close',
    ]),
    load: map(
      'A form that edits one row (1.34, ADR-0055 D7): command param id → the column of the view table it loads from. Every key column is loaded.',
      leaf('A column id.')
    ),
    columns: arr('A table view: its columns.', viewColumn),
    columnGroups: arr(
      'A table view: grouped column headers.',
      obj('A column group.', {
        title: leaf("The group's header text."),
        children: arr('The column refs in the group.', leaf('A column ref.')),
      })
    ),
    defaultSort: arr(
      'A table view: its initial sort.',
      obj('A sort key.', {
        column: leaf('The column.'),
        dir: leaf('The direction.', ['asc', 'desc']),
      })
    ),
    editable: (() => {
      const cell = obj('An editable column that runs a command on edit.', {
        column: leaf('The editable column.'),
        command: leaf('The command an edit runs.'),
        valueParam: leaf('The param the new value is sent as.'),
        params: map(
          'Further params, each bound to a column of the edited row.',
          leaf('A column ref.')
        ),
      });
      // One editable column, or a list of them: both appear in published documents.
      return {
        ...cell,
        description: 'A table view: an editable column, or a list of them.',
        items: cell,
      };
    })(),
    hierarchy: obj('A table view: rows nested by a parent key.', {
      parentKey: leaf(
        "The column holding each row's parent key. From 1.28 publish refuses one that is not a column of its source table."
      ),
    }),
    rowActions: arr('A table view: actions offered per row.', ref('action')),
    search: leaf('A table view: offer Search over its searchable columns.'),
    userFilter: leaf('A table view: let the user filter rows.'),
    depth: leaf('A record view: how deep nested values are shown.'),
    chartType: leaf('A chart view: its chart type.', SUGGESTIONS.chartTypes),
    titlePosition: leaf("A gauge: where the dial's name is drawn (1.5).", ['top', 'bottom']),
    xAxis: obj("A chart's x axis.", {
      column: leaf('The x column.'),
      type: leaf('The axis type.', ['time', 'value', 'category']),
      range: leaf('The visible window (1.7).'),
      ranges: leaf('The windows the user can pick (1.8).'),
    }),
    series: arr(
      "A chart's series.",
      obj('A series.', {
        id: leaf('The series id.'),
        name: leaf('The legend name.'),
        column: leaf('The y column.'),
        stack: leaf(
          'The stack group: series sharing one on the same y axis draw stacked (line, area, bar; 1.30).'
        ),
        yAxis: leaf('The value axis the series draws on (1.30).', ['left', 'right']),
      })
    ),
    yAxes: obj('A chart: names for its value axes (1.30).', {
      left: obj('The left axis.', { name: leaf("The axis's name.") }),
      right: obj('The right axis; only when a series draws on it.', {
        name: leaf("The axis's name."),
      }),
    }),
    scatter: obj('A scatter: its row-window options (1.30).', {
      label: leaf('The column whose value labels a point in the tooltip.'),
      limit: leaf('The most rows drawn, 1..1000 (default 1000).'),
    }),
    histogram: obj('A histogram binding (1.30).', {
      column: leaf('The numeric column counted into bins.'),
      bins: leaf('The number of equal-width bins, 1..100 (default 20).'),
      min: leaf('The low end of a fixed range, with max.'),
      max: leaf('The high end of a fixed range, with min.'),
      limit: leaf('The most rows counted, 1..1000 (default 1000).'),
    }),
    heatmap: obj('A heatmap binding (1.31).', {
      x: leaf('The column whose values are the x categories.'),
      y: leaf('The column whose values are the y categories.'),
      value: leaf('The numeric column that colours each cell.'),
      min: leaf('The low end of a fixed colour scale, with max.'),
      max: leaf('The high end of a fixed colour scale, with min.'),
      limit: leaf('The most rows drawn, newest x first, 1..1000 (default 1000).'),
    }),
    seriesKey: leaf('A chart: the column whose values split the data into series.'),
    seriesCap: leaf('A chart: the most series drawn.'),
    historyDepth: leaf('A chart: points kept per series.'),
    maxPoints: leaf('A chart: the most points drawn per series (downsampled above it).'),
    pane: leaf('A chart: the pane a series draws in.'),
    gauge: obj('A gauge binding (1.3).', {
      column: leaf('The value column.'),
      keyValue: leaf('The row key to read.'),
      min: leaf('The low end of the dial.'),
      max: leaf('The high end of the dial.'),
      unit: leaf('The unit shown with the value.'),
    }),
    pie: obj('A pie binding (1.4).', {
      category: leaf('The column naming each slice.'),
      value: leaf('The column sizing each slice.'),
      limit: leaf('The most slices drawn (the rest grouped).'),
    }),
  }
);

const linkFields = map(
  'Context field → column.',
  opaque('A field binding.', 'a column ref, or a nested FDC3 id object')
);

const view: Described = obj(
  'A view: what a panel (or one leaf of its layout) shows (doc 07 §Panels and views).',
  {
    type: {
      description:
        'The view type: a core type (`table`, `chart`, `form`, `record`) or a pack type `<pack>.<name>` (1.22).',
      $comment: 'examples are generated from the catalog this schema was built with',
    },
    id: leaf('The view id, unique within its panel.'),
    title: leaf("The view's caption, in a multi-view panel."),
    table: leaf('The table the view shows.'),
    command: leaf('A form view: the command it submits.'),
    config: viewConfig,
    bind: map(
      "A PACK view (1.22): each of the type's slots bound to a column of `table` (ADR-0045 D5).",
      leaf('A column id.')
    ),
    settingDefaults: map(
      "Defaults for the settings this view's type consumes, for this panel (1.22, ADR-0045 D7).",
      leaf("The setting's default here.")
    ),
    commands: map(
      "A PACK view (1.23): each command intent its type declares, mapped onto one of the app's commands (ADR-0048 D2).",
      obj('An intent mapping.', {
        command: leaf('The `commands[]` id the intent sends.'),
        bind: map(
          "Each of the command's params, bound by an action expression over `intent` (`intent.price`, `'BUY'`).",
          leaf('An action expression.')
        ),
      })
    ),
    params: map(
      "The view's params (record views 1.11, table views 1.15; doc 07 §View parameters): named state that scopes the view's subscription.",
      obj('A view param.', {
        scopes: leaf("The column of the view's own table that the param's value scopes."),
        control: obj('The control the user sets it with (record views only).', {
          kind: leaf('The control kind.', ['dropdown']),
          label: leaf("The control's label."),
          from: obj('Where a select control takes its choices.', {
            table: leaf('The table of choices.'),
            value: leaf('The column sent as the value.'),
            label: leaf('The column shown.'),
            limit: leaf('The most choices offered.'),
            orderBy: obj('The order of choices.', {
              column: leaf('The column.'),
              direction: leaf('The direction.', ['asc', 'desc']),
            }),
          }),
        }),
      })
    ),
    actions: arr('Actions of this view (ADR-0019).', ref('action')),
    linking: obj('Panel linking (doc 07 §Panel linking, ADR-0016).', {
      emits: arr(
        'Contexts this view emits on selection.',
        obj('An emit rule.', {
          type: leaf('The context type.'),
          trigger: leaf('What emits it.'),
          fields: linkFields,
        })
      ),
      consumes: arr(
        'Contexts this view reacts to.',
        obj('A consume rule.', {
          type: leaf('The context type.'),
          reaction: leaf('What it does.', ['filter', 'resubscribe', 'highlight', 'parameter']),
          fields: linkFields,
          onUnlink: leaf(
            "What cutting the panel's last source of this type does (1.25, ADR-0050): `clear` (the default) restores the panel's own view; `keep` goes on showing the last scope and persists it. Only on a `resubscribe` rule; `keep` only on a chart or pack view.",
            ['keep', 'clear']
          ),
        })
      ),
    }),
    _comment: leaf('A comment: publish ignores keys it does not read.'),
  }
);

const layoutNode: Described = obj(
  'A layout node: a split of children, or a leaf holding one view.',
  {
    direction: leaf('The split direction.', ['row', 'column']),
    size: leaf("The node's share of its parent's space."),
    children: arr('The child nodes.', ref('layoutNode')),
    view: ref('view'),
  }
);

const document: Described = obj(
  `A SolisCode application definition (${DOC}). Publish validates it and is the authority; this schema describes it for editors and checks only what publish closes at every metadata version.`,
  {
    $schema: leaf('This schema, for editors. Publish ignores it.'),
    metadataVersion: leaf(
      'The document format version, `1.<minor>` (doc 07 §Versioning). Publish refuses one it does not know.',
      ['1.33']
    ),
    app: obj('The application.', {
      id: leaf('The application id.'),
      version: leaf("The application's own version."),
      title: leaf('The title shown in the shell.'),
      requiredRoles: arr('Roles a user must hold to open the app.', leaf('A role name.')),
    }),
    dataSources: arr(
      'Data sources (doc 07 §Data sources): a plugin instance and its adapter group.',
      obj('A data source.', {
        id: leaf('The data source id.'),
        plugin: leaf('The data-source plugin.'),
        adapterGroup: leaf('The adapter group serving it.'),
        config: opaque("The plugin's configuration.", "its keys are the plugin's own"),
        _comment: leaf('A comment: publish ignores keys it does not read.'),
      })
    ),
    tables: arr(
      'Tables (doc 07 §Tables): a source table fed by a data source, or a virtual table computed by a pipeline.',
      obj('A table.', {
        id: leaf('The table id.'),
        type: leaf('Source or virtual.', SUGGESTIONS.tableTypes),
        source: leaf('A source table: its data source.'),
        key: arr('The key columns.', leaf('A column id.')),
        columns: arr(
          'The columns.',
          obj('A column.', {
            id: leaf('The column id.'),
            type: { description: 'The column type.', $comment: 'examples are generated' },
            title: leaf('The default header text.'),
            format: columnFormat,
          })
        ),
        mode: leaf('How rows arrive.'),
        refreshMs: leaf('A polled source: the refresh period.'),
        requiredRoles: arr('Roles a user must hold to see the table.', leaf('A role name.')),
        sourceOptions: map(
          "A source table's options for its plugin (1.18), e.g. `topic`.",
          leaf('An option value.')
        ),
        params: arr(
          "A table's params (1.14 source, 1.17 virtual; ADR-0035).",
          obj('A param.', {
            id: leaf('The param id.'),
            type: leaf('The param type.'),
            required: leaf('Whether a subscription must supply it.'),
            literal: leaf('A literal param: its value (1.21).'),
          })
        ),
        pipeline: arr(
          'A virtual table: its stages, in order.',
          obj('A stage.', {
            op: leaf('The operator.', [
              'filter',
              'project',
              'derive',
              'join',
              'aggregate',
              'union',
            ]),
            input: leaf('The input table.'),
            inputs: arr('`union`: the input tables.', leaf('A table id.')),
            expr: leaf('`filter`: the predicate expression.'),
            right: leaf('`join`: the right-hand table.'),
            on: opaque('`join`: the join keys.', 'its shape is the join operator’s'),
            select: opaque('`join`: the output columns.', 'its shape is the join operator’s'),
            groupBy: arr('Group-by columns.', leaf('A column id.')),
            aggregates: arr(
              'Aggregates.',
              obj('An aggregate.', {
                id: leaf('The output column.'),
                fn: leaf('The function.', ['sum', 'count', 'min', 'max', 'avg', 'last']),
                of: leaf('The input column.'),
                by: leaf('`last`: the ordering column (1.6).'),
              })
            ),
            columns: arr(
              'Computed or projected columns.',
              obj('A column.', {
                id: leaf('The output column.'),
                type: leaf('Its type.'),
                expr: leaf('Its expression.'),
              })
            ),
            paramMap: opaque(
              "Stage params from the table's params (1.17).",
              'ref/literal shapes are version-dependent'
            ),
          })
        ),
        _comment: leaf('A comment: publish ignores keys it does not read.'),
        _commentRoles: leaf('A comment: publish ignores keys it does not read.'),
      })
    ),
    panels: arr(
      'Panels (doc 07 §Panels and views): one view, or a layout of views.',
      obj('A panel.', {
        id: leaf('The panel id.'),
        title: leaf('The panel title.'),
        description: leaf('Shown in the panel catalog.'),
        icon: ref('icon'),
        intents: arr('Intents the panel can be opened for.', leaf('An intent.')),
        view: ref('view'),
        layout: ref('layoutNode'),
        actions: arr('Panel-scope actions.', ref('action')),
      })
    ),
    commands: arr(
      'Commands (doc 07 §Commands): what actions and forms send to the server.',
      obj('A command.', {
        id: leaf('The command id.'),
        title: leaf('The title in forms and confirmations.'),
        source: leaf('The data source that executes it.'),
        timeoutMs: leaf('How long to wait for an outcome.'),
        unknownOutcomeGuidance: leaf('What to tell the user when the outcome is unknown.'),
        defaultsFromServer: leaf('Whether the form asks the server for defaults.'),
        refreshes: arr(
          'Snapshot tables a successful result makes stale, re-read at once (1.29, #316). Each is a source table in the same adapter group as the command source.',
          leaf('A table id.')
        ),
        params: arr(
          'The params.',
          obj('A param.', {
            id: leaf('The param id.'),
            title: leaf('The field label.'),
            type: leaf('The param type.'),
            required: leaf('Whether it must be given.'),
            sensitive: leaf('Whether its value is redacted from the audit log.'),
            minimum: leaf(
              'The lowest value: a number, or on int64/decimal the exact value as a string.'
            ),
            maximum: leaf(
              'The highest value: a number, or on int64/decimal the exact value as a string.'
            ),
            values: arr('An enum param: its values.', leaf('A value.')),
            items: leaf('An array param: its item type.'),
            default: leaf("The field's initial value."),
            placeholder: leaf("The field's placeholder text."),
            help: leaf("The field's help text."),
            visibleWhen: leaf(
              "Hide the field while false: not shown, validated, sent or required (1.34, ADR-0055). An expression over `params.<id>` of this command's params.",
              ["params.orderType == 'LIMIT'"]
            ),
            requiredWhen: leaf(
              'Require the field while true; the server enforces it (1.34, ADR-0055).',
              ["params.orderType == 'STOP'"]
            ),
            enabledWhen: leaf(
              'Make the field read-only while false; it is still sent (1.34, ADR-0055).',
              ["params.orderType != 'MARKET'"]
            ),
          })
        ),
      })
    ),
    actions: arr('App-scope actions (ADR-0019).', ref('action')),
    menus: arr(
      'Menus (doc 07 §Menus).',
      obj('A menu.', {
        id: leaf('The menu id.'),
        title: leaf('The menu title.'),
        items: arr(
          'The items.',
          obj('A menu item.', {
            type: leaf('The item type (1.1).', ['builtin', 'separator']),
            action: leaf('A builtin item: the built-in.', [
              'notifications',
              'settings',
              'add-panel',
            ]),
            panel: leaf('A panel to open (before 1.1).'),
          })
        ),
      })
    ),
    chrome: {
      ...obj(
        "The shell's chrome: each container (ADR-0023, ADR-0029), and the event log (1.24, ADR-0049).",
        {
          eventLog: obj(
            "1.24: the framework's panel-event log, as a catalog entry (ADR-0049). Present means on.",
            {
              requiredRoles: arr(
                'The roles that see it; absent or empty means everyone.',
                leaf('A role.')
              ),
            }
          ),
        }
      ),
      // Any other key is a chrome CONTAINER (`topbar`, `menubar`, …); an unknown one is ignored.
      additionalProperties: CHROME_CONTAINER,
    },
    defaultWorkspace: {
      ...obj(
        "1.24: what a user's FIRST RUN opens, in one window (ADR-0049). A saved workspace always wins.",
        {
          panels: arr('The panels opened, in order (at most 16).', leaf('A panel id.')),
          links: map(
            'First-run direct links (ADR-0031), sink panel id → its source panel ids.',
            arr('The sources the sink follows.', leaf('A panel id.'))
          ),
        }
      ),
      additionalProperties: leaf(
        'Below 1.24 the key is ignored; from 1.24 publish refuses any other key.'
      ),
    },
    dialogs: map(
      'Dialog presentation, per dialog id (`dialog.sc-settings`, …) (ADR-0022).',
      obj('A dialog.', {
        default: leaf('The default presentation.', [
          'floating',
          'drawer-right',
          'drawer-left',
          'window',
        ]),
        presentations: arr(
          'The presentations allowed.',
          leaf('A presentation.', ['floating', 'drawer-right', 'drawer-left', 'window'])
        ),
      })
    ),
    themes: arr('Themes the app adds (doc 07 §Menus, dialogs, themes…).', leaf('A theme.')),
    defaultThemes: obj('The default themes.', {
      light: leaf('The light colour theme.'),
      dark: leaf('The dark colour theme.'),
      density: leaf('The density.'),
    }),
    settings: arr(
      'Settings the app declares (doc 07 §…settings; the settings framework).',
      obj('A setting declaration.', {
        id: leaf('The setting id.'),
        title: leaf('Its label.'),
        type: leaf('Its value type.', SUGGESTIONS.settingTypes),
        default: leaf('Its default value.'),
        minimum: leaf('The lowest value.'),
        maximum: leaf('The highest value.'),
        values: arr('An enum setting: its values.', leaf('A value.')),
        scopes: arr('Where it can be set.', leaf('A scope.', SUGGESTIONS.settingScopes)),
        ui: obj('How the settings dialog shows it.', {
          group: leaf('The group it is listed under.'),
          help: leaf('Help text.'),
        }),
      })
    ),
    sounds: arr('Sounds the app declares.', leaf('A sound.')),
    contextTypes: arr(
      'Context types for panel linking (ADR-0016).',
      obj('A context type.', {
        type: leaf('The type name.'),
        fields: map('Its fields.', leaf("A field's type.")),
      })
    ),
  }
);

/** The described document, its shared definitions, and the generated examples to merge in. */
export function describedDocument(examples: {
  viewTypes: readonly string[];
  columnTypes: readonly string[];
  /** Each DECLARED core type's options (ADR-0052), described under `config` beside the core keys. */
  declaredOptions?: readonly { type: string; options: readonly { id: string; title?: string }[] }[];
}): { root: Described; defs: Record<string, Described> } {
  const typed = (node: Described, list: readonly string[]): Described => ({
    ...node,
    examples: list,
  });
  const v = view as { properties: Record<string, Described> };
  const t = (document.properties?.['tables']?.items as Described).properties;
  const column = (t?.['columns']?.items as { properties: Record<string, Described> }).properties;
  const config = v.properties['config'] ?? {};
  const declared: Record<string, Described> = {};
  for (const { type, options } of examples.declaredOptions ?? []) {
    for (const o of options) {
      // A key a core config already describes keeps its description; this layer constrains nothing.
      if (config.properties?.[o.id] === undefined && declared[o.id] === undefined) {
        declared[o.id] = leaf(`A ${type} view: ${o.title ?? o.id}.`);
      }
    }
  }
  const withView: Described = {
    ...view,
    properties: {
      ...v.properties,
      type: typed(v.properties['type'] ?? {}, examples.viewTypes),
      config: { ...config, properties: { ...config.properties, ...declared } },
    },
  };
  const tables = document.properties?.['tables'] as Described;
  const tableItem = tables.items as Described;
  const columns = tableItem.properties?.['columns'] as Described;
  const withColumnTypes: Described = {
    ...tables,
    items: {
      ...tableItem,
      properties: {
        ...tableItem.properties,
        columns: {
          ...columns,
          items: {
            ...(columns.items as Described),
            properties: { ...column, type: typed(column['type'] ?? {}, examples.columnTypes) },
          },
        },
      },
    },
  };
  return {
    root: { ...document, properties: { ...document.properties, tables: withColumnTypes } },
    defs: { ...iconDefs, action, view: withView, layoutNode },
  };
}
