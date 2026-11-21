/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.rest;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscribers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.Config;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.FieldError;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.QueryCursor;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * An HTTP/JSON data-source plugin (plugin-spi.md; server-apps-and-plugins.md §webui-plugin-rest, the
 * authoritative description of everything below).
 *
 * <ul>
 *   <li><b>QUERY</b> GETs {@code query.<ref>.url}, the params as its query string, and pages the
 *       returned JSON array of objects.</li>
 *   <li><b>SNAPSHOT</b> (a pull table, #318) GETs {@code table.<tableId>.url} on the host's cadence;
 *       the plugin holds nothing between reads. {@code {param}} placeholders are filled from the
 *       scope; a scope param no placeholder consumes goes on the query string. A status listed in
 *       {@code table.<tableId>.emptyOn} (none by default) reads as no rows.</li>
 *   <li><b>COMMAND</b> sends the params as a JSON body (POST by default; {@code command.<id>.method})
 *       to {@code command.<id>.url}, whose placeholders are filled from the params, and replies with the
 *       parsed response or a rejection carrying the body's code, message and field errors, bounded.</li>
 * </ul>
 *
 * <p>Every URL is resolved against an optional {@code baseUrl} and refused if it leaves that origin.
 * The descriptor declares {@link PluginDescriptor#ANY_PARAM}, since a table's params are named by its
 * URL in config, which the descriptor is read before; what the host can then no longer check, each read
 * checks (see {@link #prepare}).
 *
 * <p>Uses the JDK {@link HttpClient}; the host invokes {@code query}/{@code snapshot}/{@code execute}
 * on a scheduler thread, so the blocking send is fine. JSON numbers map to int64, decimal (an integer
 * too big for a long) or float64; a nested object or array is carried as its JSON text; null is omitted.
 */
public final class RestPlugin implements DataSourcePlugin {

    /** The code the framework uses for a param a command cannot take (SubscribeRejects, SystemInfoPlugin). */
    static final String INVALID_PARAMS = "INVALID_PARAMS";
    /** A command whose configured endpoint cannot be resolved, or leaves the configured origin. */
    static final String ENDPOINT_MISCONFIGURED = "ENDPOINT_MISCONFIGURED";
    static final String GENERIC_REFUSAL = "command rejected by the endpoint";
    static final int MAX_MESSAGE = 1024;
    static final int MAX_FIELD = 128;
    static final int MAX_FIELD_ERRORS = 50;
    /** The one reason given for a table whose endpoint is missing or misconfigured. */
    static final String NO_ENDPOINT = "this table has no usable endpoint configured";
    /**
     * The most digits a number in a response may carry, exponent digits included (Jackson's count: a
     * sign, a point or an exponent marker is not counted); a longer number refuses the response.
     *
     * <p>A response is a remote party's text, so its numbers are bounded before they are parsed —
     * {@code BigInteger} parsing is superlinear in the digit count (see {@code DecimalValues}). This
     * is Jackson's own default, stated here so that a Jackson upgrade cannot move it. The other cost
     * of a decimal, its scale, cannot arise: see {@link #jsonToFieldMap}.
     */
    static final int MAX_NUMBER_TEXT = 1000;

    private static final System.Logger LOG = System.getLogger(RestPlugin.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNumberLength(MAX_NUMBER_TEXT).build())
            .build());

    /** W3C trace-propagation headers forwarded from a command's trace context (allowlist). */
    private static final Set<String> TRACE_HEADERS = Set.of("traceparent", "tracestate", "baggage");
    /** A refusal's code is passed through only in this shape; anything else becomes {@code HTTP_<status>}. */
    private static final Pattern REFUSAL_CODE = Pattern.compile("[A-Za-z0-9_.-]{1,64}");
    /** A status {@code table.<id>.emptyOn} may list: 300–599, the non-2xx answers a read can get. */
    private static final Pattern EMPTY_ON_STATUS = Pattern.compile("[345][0-9]{2}");

    /** What {@link #init} read, published to {@code refuseScope} by the one volatile write of it. */
    private record Settings(PluginContext ctx, String baseUrl, Duration httpTimeout, long maxResponseBytes) {
    }

    private volatile HealthStatus health = HealthStatus.down("not started");
    private volatile @Nullable Settings settings;   // null until init()
    private @Nullable HttpClient http;              // null until start()

    /**
     * The public no-arg constructor the host instantiates this plugin with, at discovery and on each
     * (re)start. It holds no configuration until the host calls {@link #init}.
     */
    public RestPlugin() {
        // Nothing to set up: init() reads the configuration.
    }

    @Override
    public PluginDescriptor descriptor() {
        // Must equal the pom's solis.spi.version: discovery cross-checks the manifest (#46). 0.6 is the
        // first SPI with ANY_PARAM, and an older host would treat "*" as a literal id and refuse.
        return new PluginDescriptor("soliscode.rest", Version.of(0, 2, 0), Version.of(0, 6, 0),
                Set.of(Capability.QUERY, Capability.SNAPSHOT, Capability.COMMAND), Set.of(), null,
                Set.of(PluginDescriptor.ANY_PARAM), Set.of());
    }

    @Override
    public void init(final PluginContext context) {
        this.settings = new Settings(context, context.config().getString("baseUrl", ""),
                Duration.ofMillis(context.config().getLong("httpTimeoutMs", 10_000)),
                context.config().getLong("maxResponseBytes", 10L * 1024 * 1024));
    }

    private Settings settings() {
        final Settings initialised = settings;
        if (initialised == null) {
            throw new IllegalStateException("rest plugin used before init()");
        }
        return initialised;
    }

    private Config config() {
        return settings().ctx().config();
    }

    @Override
    public void start() {
        this.http = HttpClient.newBuilder().connectTimeout(settings().httpTimeout()).build();
        health = HealthStatus.up();
    }

    @Override
    public void stop() {
        final HttpClient client = http;
        if (client != null) {
            client.close();   // idempotent; shuts down the client's connection pool / threads
        }
        health = HealthStatus.down("stopped");
    }

    @Override
    public HealthStatus health() {
        return health;
    }

    @Override
    public QueryCursor query(final QuerySpec spec) {
        final Duration httpTimeout = settings().httpTimeout();
        final String path = config().getString("query." + spec.queryRef() + ".url").orElseThrow(
                () -> new IllegalStateException("no configured query 'query." + spec.queryRef() + ".url'"));
        final HttpRequest request = HttpRequest.newBuilder(resolve(path, queryString(spec.params())))
                .timeout(httpTimeout).GET().build();
        final HttpResponse<String> response;
        try {
            response = sendWithin(request, httpTimeout);
        } catch (final IOException e) {
            throw new IllegalStateException("query '" + spec.queryRef() + "' failed", e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("query '" + spec.queryRef() + "' was interrupted", e);
        }
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("query '" + spec.queryRef() + "' returned HTTP " + response.statusCode());
        }
        return new RestQueryCursor(parseRows(response.body()), spec.pageSize());
    }

    // --- SNAPSHOT: a pull table ------------------------------------------------------------------------

    /**
     * Why this scope cannot be read, or empty. The same checks every read makes ({@link #prepare}), so
     * a subscriber is told rather than left waiting on a table that never fills. One fixed reason per
     * kind, naming at most a param id or this plugin's config key: nothing about the service.
     */
    @Override
    public Optional<String> refuseScope(final TableSpec table, final FieldMap params) {
        if (settings == null) {
            return Optional.empty();   // not initialised: nothing to say
        }
        try {
            prepare(table, params);
            return Optional.empty();
        } catch (final Refused refused) {
            return Optional.of(refused.reason());
        }
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        final Prepared read = prepare(table, request.params());
        final Duration httpTimeout = settings().httpTimeout();
        final HttpRequest httpRequest = HttpRequest.newBuilder(read.uri()).timeout(httpTimeout).GET().build();
        final HttpResponse<String> response;
        try {
            response = sendWithin(httpRequest, httpTimeout);
        } catch (final IOException e) {
            throw new IllegalStateException("table '" + table.tableId() + "' could not be read", e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("table '" + table.tableId() + "' read was interrupted", e);
        }
        final Map<RecordKey, FieldMap> rows;
        if (read.emptyOn().contains(response.statusCode())) {
            // The operator listed this status as "the resource is gone": no rows, so the host clears
            // what the table had instead of keeping it. The body is received (within maxResponseBytes) but
            // not parsed.
            rows = Map.of();
        } else if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("table '" + table.tableId() + "' returned HTTP " + response.statusCode());
        } else {
            rows = keyedRows(table, read.stamps(), response.body());
        }
        final List<Map.Entry<RecordKey, FieldMap>> all = new ArrayList<>(rows.entrySet());
        final boolean truncated = all.size() > request.maxRows();
        final Iterator<Map.Entry<RecordKey, FieldMap>> iterator =
                (truncated ? all.subList(0, request.maxRows()) : all).iterator();
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return iterator;
            }

            @Override
            public boolean truncated() {
                return truncated;
            }

            @Override
            public void close() {
                // Nothing held: the body was read whole.
            }
        };
    }

    /**
     * A table read, ready to send: where, which scope columns a row lacking them is given, and which
     * statuses read as no rows ({@code table.<id>.emptyOn}).
     */
    private record Prepared(URI uri, FieldMap stamps, Set<Integer> emptyOn) {
    }

    /**
     * Every check a read of {@code table} at {@code params} makes before it is sent — the checks the
     * host stopped making when this plugin declared {@code ANY_PARAM}, and the ones that keep a client's
     * value from choosing where the request goes.
     *
     * @throws Refused with the client-visible reason
     */
    private Prepared prepare(final TableSpec table, final FieldMap params) {
        final String id = table.tableId();
        final String configured = config().getString("table." + id + ".url").orElse(null);
        if (configured == null || configured.isBlank()) {
            throw new Refused(NO_ENDPOINT);
        }
        final UrlTemplate template;
        try {
            template = UrlTemplate.parse(configured);
            if (configured.indexOf('#') >= 0) {
                throw new IllegalStateException("endpoint for table '" + id + "' has a fragment");
            }
        } catch (final IllegalStateException e) {
            LOG.log(System.Logger.Level.WARNING, () -> "rest table '" + id + "': " + e.getMessage());
            throw new Refused(NO_ENDPOINT);
        }
        refuseUnentitled(table);
        final Set<Integer> emptyOn = emptyOn(id);
        final String expanded;
        try {
            expanded = template.expand(params);
        } catch (final UrlTemplate.Missing e) {
            throw new Refused("'" + e.param() + "' is required to read this table");
        } catch (final UrlTemplate.Invalid e) {
            throw new Refused("'" + e.param() + "' is not a value this table can be read by");
        }
        final URI uri = endpoint(id, configured, expanded, unconsumedQuery(template, params, expanded));
        // Only PATH placeholders address the resource, so only their params may be stamped (below).
        final FieldMap.Builder stamps = FieldMap.builder();
        for (final String param : template.pathParams()) {
            stamps.put(columnOf(table, param), Objects.requireNonNull(params.get(param),
                    "expand() refused a scope missing any placeholder's param, and a path param is a placeholder's"));
        }
        return new Prepared(uri, stamps.build(), emptyOn);
    }

    /**
     * The query string the params no placeholder consumed are sent as, appended to {@code expanded}'s own
     * query when it has one.
     *
     * @throws Refused when a value has no text form
     */
    private static String unconsumedQuery(final UrlTemplate template, final FieldMap params, final String expanded) {
        final StringBuilder query = new StringBuilder();
        for (final String param : template.unconsumed(params)) {
            final Object value = Objects.requireNonNull(params.get(param),
                    "unconsumed() names only columns params holds, and a FieldMap holds no null values");
            final String text;
            try {
                text = UrlTemplate.text(param, value);
            } catch (final UrlTemplate.Invalid e) {
                throw new Refused("'" + e.param() + "' is not a value this table can be read by");
            }
            query.append(query.isEmpty() ? (expanded.indexOf('?') >= 0 ? '&' : '?') : '&')
                    .append(UrlTemplate.encode(param)).append('=').append(UrlTemplate.encode(text));
        }
        return query.toString();
    }

    /**
     * The http(s) URL a table read is sent to.
     *
     * @throws Refused with {@link #NO_ENDPOINT} when it does not resolve to one
     */
    private URI endpoint(final String id, final String configured, final String expanded, final String query) {
        final URI uri;
        try {
            uri = resolve(expanded, query);
        } catch (final IllegalArgumentException | IllegalStateException e) {
            // The exception's message quotes the EXPANDED reference, which carries the client's values:
            // log the configured template and the kind of failure, never the message.
            LOG.log(System.Logger.Level.WARNING, () -> "rest table '" + id + "': endpoint '" + configured
                    + "' refused (" + e.getClass().getSimpleName() + ")");
            throw new Refused(NO_ENDPOINT);
        }
        if (!isHttp(uri)) {
            // A relative URL with no baseUrl, another scheme, or no host: no read could ever succeed, and
            // the JDK's refusal of the last would quote the expanded URL, values and all.
            LOG.log(System.Logger.Level.WARNING, () -> "rest table '" + id + "': endpoint '" + configured
                    + "' is not an http(s) URL");
            throw new Refused(NO_ENDPOINT);
        }
        return uri;
    }

    /**
     * {@code table.<id>.emptyOn}: the statuses a read takes as no rows (#329), say {@code 404} for a
     * scoped resource that has been deleted. Off by default, so a 404 from a misconfigured path still
     * fails the refresh rather than emptying the panel. An entry that is not a status in 300–599 is
     * refused, naming the key: ignoring it would quietly keep a deleted resource's rows, and a 2xx
     * would drop a body the service meant.
     */
    private Set<Integer> emptyOn(final String id) {
        final String key = "table." + id + ".emptyOn";
        final Set<Integer> statuses = new HashSet<>();
        for (final String raw : config().getString(key, "").split(",", -1)) {
            final String entry = raw.trim();
            if (entry.isEmpty()) {
                continue;
            }
            if (!EMPTY_ON_STATUS.matcher(entry).matches()) {
                throw new Refused("config '" + key + "' names '" + entry + "', which is not a non-2xx HTTP status");
            }
            statuses.add(Integer.parseInt(entry));
        }
        return Set.copyOf(statuses);
    }

    /**
     * ADR-0035 §6, which the host cannot enforce for an {@code ANY_PARAM} plugin: a param the operator
     * lists in {@code table.<id>.principalParams} decides whose data a URL reads, and the service is
     * sent no caller identity, so its value must come from the session. A listed id the table does not
     * declare is refused too: a typo must not switch the check off (it would fail OPEN).
     */
    private void refuseUnentitled(final TableSpec table) {
        final String key = "table." + table.tableId() + ".principalParams";
        final String listed = config().getString(key, "");
        for (final String raw : listed.split(",", -1)) {
            final String param = raw.trim();
            if (param.isEmpty()) {
                continue;
            }
            final TableSpec.Param declared = table.params().stream()
                    .filter(p -> p.id().equals(param)).findFirst().orElse(null);
            if (declared == null) {
                throw new Refused("config '" + key + "' names '" + param + "', which this table does not declare");
            }
            if (declared.provenance() != TableSpec.Provenance.PRINCIPAL) {
                throw new Refused("'" + param + "' must come from the session (provenance principal)");
            }
        }
    }

    /** The column a param's value is carried in: its declared column, or its id. */
    private static String columnOf(final TableSpec table, final String param) {
        return table.params().stream().filter(p -> p.id().equals(param)).map(TableSpec.Param::column)
                .findFirst().orElse(param);
    }

    /**
     * Stamp, then key, then check (server-apps-and-plugins.md): the order matters, because a param's
     * column is a key column, so a row of {@code /accounts/{account}/orders} could not be keyed at all
     * until its {@code account} is stamped. A row that carries a stamped column keeps its OWN value, so
     * one that disagrees reaches the host's ingest guard and is dropped there, never relabelled here.
     */
    private static Map<RecordKey, FieldMap> keyedRows(final TableSpec table, final FieldMap stamps,
            final String body) {
        if (body == null || body.isBlank()) {
            return Map.of();   // a 204, or an empty body: no rows
        }
        final JsonNode root = parse(body);
        if (!root.isArray()) {
            throw new IllegalStateException("table '" + table.tableId() + "' expected a JSON array of objects");
        }
        final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        for (final JsonNode element : root) {
            if (!element.isObject()) {
                throw new IllegalStateException("table '" + table.tableId() + "' expected a JSON array of objects");
            }
            FieldMap row = jsonToFieldMap(element);
            final FieldMap.Builder missing = FieldMap.builder();
            boolean stamped = false;
            for (final String column : stamps.columns()) {
                if (!row.has(column)) {
                    missing.put(column, Objects.requireNonNull(stamps.get(column),
                            "a FieldMap holds no null values, and column is one of its columns"));
                    stamped = true;
                }
            }
            if (stamped) {
                row = row.merge(missing.build());
            }
            final RecordKey key = keyOf(table, row);
            if (rows.putIfAbsent(key, row) != null) {
                throw new IllegalStateException("table '" + table.tableId() + "' returned two rows with one key");
            }
        }
        return rows;
    }

    /** One key column's text, or several as {@code <length>:<text>} each — injective across tuples. */
    static RecordKey keyOf(final TableSpec table, final FieldMap row) {
        final List<String> keyColumns = table.keyColumns();
        if (keyColumns.size() == 1) {
            return RecordKey.of(keyText(table, keyColumns.get(0), row));
        }
        final StringBuilder key = new StringBuilder();
        for (final String column : keyColumns) {
            final String text = keyText(table, column, row);
            key.append(text.length()).append(':').append(text);
        }
        return RecordKey.of(key.toString());
    }

    private static String keyText(final TableSpec table, final String column, final FieldMap row) {
        final Object value = row.get(column);
        if (value == null) {
            throw new IllegalStateException("table '" + table.tableId() + "' returned a row without key column '"
                    + column + "'");
        }
        // A row's decimal is a JSON integer (scale 0) or a stamped scope decimal (already bounded), so
        // toPlainString cannot amplify here.
        return value instanceof final BigDecimal decimal ? decimal.toPlainString() : String.valueOf(value);
    }

    // --- COMMAND ---------------------------------------------------------------------------------------

    @Override
    public void execute(final CommandRequest command, final CommandCallback callback) {
        final URI uri = commandUri(command, callback);
        if (uri == null) {
            return;
        }
        send(command, uri, callback);
    }

    /**
     * The http(s) URL a command is sent to, its params expanded into the configured template; or null
     * once a refusal has been sent: no such command, a param that is missing or not valid, or an endpoint
     * that is misconfigured.
     */
    private @Nullable URI commandUri(final CommandRequest command, final CommandCallback callback) {
        final String path = config().getString("command." + command.commandId() + ".url").orElse(null);
        if (path == null) {
            callback.reject("NO_SUCH_COMMAND", "no configured command", List.of());
            return null;
        }
        final String expanded;
        try {
            expanded = UrlTemplate.parse(path).expand(command.params());
        } catch (final UrlTemplate.Missing e) {
            callback.reject(INVALID_PARAMS, "'" + e.param() + "' is required",
                    List.of(new FieldError(e.param(), "required")));
            return null;
        } catch (final UrlTemplate.Invalid e) {
            callback.reject(INVALID_PARAMS, "'" + e.param() + "' is not a valid value for this command",
                    List.of(new FieldError(e.param(), "not a valid value for this command")));
            return null;
        } catch (final IllegalStateException e) {
            // A malformed template: config, not values, so its message may be logged.
            LOG.log(System.Logger.Level.WARNING, () -> "rest command '" + command.commandId() + "': " + e.getMessage());
            callback.reject(ENDPOINT_MISCONFIGURED, "the command's endpoint is misconfigured", List.of());
            return null;
        }
        final URI uri;
        try {
            uri = resolve(expanded, "");
        } catch (final IllegalArgumentException | IllegalStateException e) {
            // As for a table: the message quotes the expanded URL, so it carries the params' values.
            LOG.log(System.Logger.Level.WARNING, () -> "rest command '" + command.commandId() + "': endpoint '"
                    + path + "' refused (" + e.getClass().getSimpleName() + ")");
            callback.reject(ENDPOINT_MISCONFIGURED, "the command's endpoint is misconfigured", List.of());
            return null;
        }
        if (!isHttp(uri)) {
            LOG.log(System.Logger.Level.WARNING, () -> "rest command '" + command.commandId() + "': endpoint '"
                    + path + "' is not an http(s) URL with a host");
            callback.reject(ENDPOINT_MISCONFIGURED, "the command's endpoint is misconfigured", List.of());
            return null;
        }
        return uri;
    }

    /** Send the command: ACK, then the result, or the refusal its response or its failure reads as. */
    private void send(final CommandRequest command, final URI uri, final CommandCallback callback) {
        final String method = config().getString("command." + command.commandId() + ".method", "POST");
        final HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(command.timeout())
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(toJson(command.params())));
        command.traceContext().forEach((name, value) -> {
            if (TRACE_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                builder.header(name, value);
            }
        });
        callback.ack();
        final HttpResponse<String> response;
        try {
            response = sendWithin(builder.build(), command.timeout());
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, () -> "rest command '" + command.commandId() + "' failed: " + e);
            callback.reject("HTTP_ERROR", "command execution failed", List.of());
            return;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            callback.reject("INTERRUPTED", "command interrupted", List.of());
            return;
        }
        if (response.statusCode() / 100 == 2) {
            callback.result(jsonToFieldMap(parseObject(response.body())));
        } else {
            // The status alone is logged: the body is the service's words for the user, not for the log.
            LOG.log(System.Logger.Level.WARNING,
                    () -> "rest command '" + command.commandId() + "' HTTP " + response.statusCode());
            final Refusal refusal = refusal(response.statusCode(), response.body());
            callback.reject(refusal.code(), refusal.message(), refusal.fieldErrors());
        }
    }

    /** A command refusal as the client will see it. */
    record Refusal(String code, String message, List<FieldError> fieldErrors) {
    }

    /**
     * The service's refusal, field by field: each part passes through when it has the right shape and
     * falls back on its own when it does not, so a bad code does not cost a good message. Bounded in
     * size and shape here, because the host passes a reject through unchanged.
     */
    static Refusal refusal(final int status, final String body) {
        String code = "HTTP_" + status;
        String message = GENERIC_REFUSAL;
        final List<FieldError> errors = new ArrayList<>();
        final JsonNode node = parseQuietly(body);
        if (node != null && node.isObject()) {
            final JsonNode codeNode = node.get("code");
            if (codeNode != null && codeNode.isTextual() && REFUSAL_CODE.matcher(codeNode.asText()).matches()) {
                code = codeNode.asText();
            }
            final JsonNode messageNode = node.get("message");
            if (messageNode != null && messageNode.isTextual()) {
                message = clean(messageNode.asText());
            }
            final JsonNode list = node.has("fieldErrors") ? node.get("fieldErrors") : node.get("errors");
            if (list != null && list.isArray()) {
                for (final JsonNode entry : list) {
                    if (errors.size() >= MAX_FIELD_ERRORS) {
                        break;
                    }
                    final FieldError error = fieldError(entry);
                    if (error != null) {
                        errors.add(error);
                    }
                }
            }
        }
        return new Refusal(code, message, List.copyOf(errors));
    }

    private static @Nullable FieldError fieldError(final JsonNode entry) {
        if (!entry.isObject()) {
            return null;
        }
        final JsonNode field = entry.get("field");
        final JsonNode message = entry.get("message");
        if (field == null || !field.isTextual() || message == null || !message.isTextual()) {
            return null;
        }
        final String name = field.asText();
        if (name.isBlank() || name.length() > MAX_FIELD || name.chars().anyMatch(Character::isISOControl)) {
            return null;
        }
        return new FieldError(name, clean(message.asText()));
    }

    /** Control characters to spaces, then cut to {@link #MAX_MESSAGE} without splitting a surrogate pair. */
    static String clean(final String text) {
        final StringBuilder out = new StringBuilder(Math.min(text.length(), MAX_MESSAGE));
        for (int i = 0; i < text.length() && out.length() < MAX_MESSAGE; i++) {
            final char c = text.charAt(i);
            out.append(Character.isISOControl(c) ? ' ' : c);
        }
        if (out.length() == MAX_MESSAGE && Character.isHighSurrogate(out.charAt(MAX_MESSAGE - 1))) {
            out.setLength(MAX_MESSAGE - 1);
        }
        return out.toString();
    }

    private static @Nullable JsonNode parseQuietly(final String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(body);
        } catch (final IOException e) {
            return null;
        }
    }

    // --- HTTP ------------------------------------------------------------------------------------------

    /** Send, bounding the <em>whole</em> exchange (headers + body) by {@code timeout} and capping the body. */
    private HttpResponse<String> sendWithin(final HttpRequest request, final Duration timeout)
            throws IOException, InterruptedException {
        final HttpClient client = http;
        if (client == null) {
            throw new IllegalStateException("rest plugin used before start()");
        }
        final CompletableFuture<HttpResponse<String>> future = client.sendAsync(request, cappedString());
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final TimeoutException e) {
            future.cancel(true);
            throw new IOException("request exceeded " + timeout.toMillis() + "ms", e);
        } catch (final ExecutionException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof final IOException io) {
                throw io;
            }
            throw new IOException("request failed", cause);
        }
    }

    private BodyHandler<String> cappedString() {
        final long maxResponseBytes = settings().maxResponseBytes();
        return info -> BodySubscribers.limiting(BodySubscribers.ofString(StandardCharsets.UTF_8), maxResponseBytes);
    }

    /** Whether {@code uri} is one {@link HttpClient} can send: http(s), with a host. */
    private static boolean isHttp(final URI uri) {
        return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null;
    }

    /** Resolve {@code path + query} against {@code baseUrl}, rejecting anything that escapes its origin. */
    private URI resolve(final String path, final String query) {
        final String reference = path + query;
        final String baseUrl = settings().baseUrl();
        if (baseUrl.isEmpty()) {
            return URI.create(reference);
        }
        final URI base = URI.create(baseUrl);
        final URI uri = base.resolve(reference);   // an absolute reference would override the host → caught below
        if (!Objects.equals(base.getScheme(), uri.getScheme())
                || !Objects.equals(base.getHost(), uri.getHost())
                || base.getPort() != uri.getPort()) {
            throw new IllegalStateException("endpoint escapes the configured origin");   // no path: it has values
        }
        return uri;
    }

    // --- JSON ↔ FieldMap ------------------------------------------------------------------------------

    private static List<FieldMap> parseRows(final String body) {
        final JsonNode root = parse(body);
        if (!root.isArray()) {
            throw new IllegalStateException("expected a JSON array of objects from the query endpoint");
        }
        final List<FieldMap> rows = new ArrayList<>();
        root.forEach(element -> rows.add(jsonToFieldMap(element)));
        return rows;
    }

    private static JsonNode parseObject(final String body) {
        final JsonNode root = parse(body);
        return root.isObject() ? root : JSON.createObjectNode();
    }

    private static JsonNode parse(final String body) {
        try {
            return JSON.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, () -> "invalid JSON response: " + e.getMessage());
            throw new IllegalStateException("invalid JSON response");   // sanitized: no parser text outward
        }
    }

    /**
     * One row from one JSON object.
     *
     * <p>A {@code DECIMAL} column comes only from an integral number too big for a {@code long}, and
     * is built from its {@code BigInteger}, so its scale is 0 by construction: a remote party cannot
     * choose a scale whose {@code toPlainString()} is billions of characters (#200). A number written
     * with an exponent or a fraction, such as {@code 1E-2000000000}, is not integral and becomes a
     * {@code FLOAT64}, which carries no scale.
     */
    private static FieldMap jsonToFieldMap(final JsonNode node) {
        final FieldMap.Builder builder = FieldMap.builder();
        node.properties().forEach(entry -> {
            final JsonNode value = entry.getValue();
            final String name = entry.getKey();
            if (value.isTextual()) {
                builder.string(name, value.asText());
            } else if (value.isBoolean()) {
                builder.bool(name, value.asBoolean());
            } else if (value.isIntegralNumber()) {
                if (value.canConvertToLong()) {
                    builder.int64(name, value.asLong());
                } else {
                    builder.decimal(name, new BigDecimal(value.bigIntegerValue()));   // too big for long; scale 0
                }
            } else if (value.isNumber()) {
                builder.float64(name, value.asDouble());            // past double's range → ±Infinity
            } else if (!value.isNull()) {
                builder.string(name, value.toString());             // nested object/array carried as JSON text
            }
        });
        return builder.build();
    }

    private static String queryString(final FieldMap params) {
        if (params.columns().isEmpty()) {
            return "";
        }
        final StringBuilder query = new StringBuilder("?");
        for (final String column : params.columns()) {
            if (query.length() > 1) {
                query.append('&');
            }
            query.append(URLEncoder.encode(column, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(String.valueOf(params.get(column)), StandardCharsets.UTF_8));
        }
        return query.toString();
    }

    private static String toJson(final FieldMap params) {
        final Map<String, Object> body = new LinkedHashMap<>();
        for (final String column : params.columns()) {
            body.put(column, params.get(column));
        }
        try {
            return JSON.writeValueAsString(body);
        } catch (final IOException e) {
            throw new IllegalStateException("could not serialize command params", e);
        }
    }

    static FieldType carrierType(final Object value) {
        return switch (value) {
            case Long ignored -> FieldType.INT64;
            case Double ignored -> FieldType.FLOAT64;
            case BigDecimal ignored -> FieldType.DECIMAL;
            case Boolean ignored -> FieldType.BOOL;
            default -> FieldType.STRING;
        };
    }

    static TableSchema schemaOf(final List<FieldMap> rows) {
        if (rows.isEmpty()) {
            return new TableSchema(List.of());
        }
        final FieldMap first = rows.get(0);
        final List<TableSchema.Column> columns = new ArrayList<>();
        for (final String column : first.columns()) {
            columns.add(TableSchema.column(column, carrierType(Objects.requireNonNull(first.get(column),
                    "a FieldMap holds no null values, and column is one of its columns"))));
        }
        return new TableSchema(columns);
    }

    /** A read refused before it is sent; the message is the client-visible reason. */
    static final class Refused extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        private final String reason;

        Refused(final String why) {
            super(why);
            this.reason = why;
        }

        /** The client-visible reason: {@link #getMessage()}, typed as never null. */
        String reason() {
            return reason;
        }
    }
}
