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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandCallback;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.QueryCursor;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * An HTTP/JSON data-source plugin (plugin-spi.md). QUERY does an HTTP GET of a metadata-defined endpoint
 * and pages the returned JSON array of objects; COMMAND sends the request parameters as a JSON body
 * (POST by default) and replies with the parsed response or a sanitized rejection. Endpoints come from
 * config: {@code query.<ref>.url} and {@code command.<id>.url} (resolved against an optional
 * {@code baseUrl}); {@code command.<id>.method} overrides the HTTP method.
 *
 * <p>Uses the JDK {@link HttpClient}; the host invokes {@code query}/{@code execute} on a scheduler
 * thread, so the blocking send is fine. JSON numbers map to int (integral) or double; objects/arrays are
 * carried as their JSON text.
 */
public final class RestPlugin implements DataSourcePlugin {

    private static final System.Logger LOG = System.getLogger(RestPlugin.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();

    /** W3C trace-propagation headers forwarded from a command's trace context (allowlist). */
    private static final Set<String> TRACE_HEADERS = Set.of("traceparent", "tracestate", "baggage");

    private final AtomicReference<HealthStatus> health = new AtomicReference<>(HealthStatus.down("not started"));
    private PluginContext ctx;
    private HttpClient http;
    private String baseUrl;
    private Duration httpTimeout;
    private long maxResponseBytes;

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("soliscode.rest", Version.of(0, 1, 0), Version.of(0, 1, 0),
                Set.of(Capability.QUERY, Capability.COMMAND));
    }

    @Override
    public void init(final PluginContext context) {
        this.ctx = context;
        this.baseUrl = context.config().getString("baseUrl", "");
        this.httpTimeout = Duration.ofMillis(context.config().getLong("httpTimeoutMs", 10_000));
        this.maxResponseBytes = context.config().getLong("maxResponseBytes", 10L * 1024 * 1024);
    }

    @Override
    public void start() {
        this.http = HttpClient.newBuilder().connectTimeout(httpTimeout).build();
        health.set(HealthStatus.up());
    }

    @Override
    public void stop() {
        if (http != null) {
            http.close();   // idempotent; shuts down the client's connection pool / threads
        }
        health.set(HealthStatus.down("stopped"));
    }

    @Override
    public HealthStatus health() {
        return health.get();
    }

    @Override
    public QueryCursor query(final QuerySpec spec) {
        final String path = ctx.config().getString("query." + spec.queryRef() + ".url").orElseThrow(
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

    @Override
    public void execute(final CommandRequest command, final CommandCallback callback) {
        final String path = ctx.config().getString("command." + command.commandId() + ".url").orElse(null);
        if (path == null) {
            callback.reject("NO_SUCH_COMMAND", "no configured command", List.of());
            return;
        }
        final String method = ctx.config().getString("command." + command.commandId() + ".method", "POST");
        final HttpRequest.Builder builder = HttpRequest.newBuilder(resolve(path, ""))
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
            LOG.log(System.Logger.Level.WARNING,
                    () -> "rest command '" + command.commandId() + "' HTTP " + response.statusCode());
            callback.reject("HTTP_" + response.statusCode(), "command rejected by the endpoint", List.of());
        }
    }

    /** Send, bounding the <em>whole</em> exchange (headers + body) by {@code timeout} and capping the body. */
    private HttpResponse<String> sendWithin(final HttpRequest request, final Duration timeout)
            throws IOException, InterruptedException {
        final CompletableFuture<HttpResponse<String>> future = http.sendAsync(request, cappedString());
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
        return info -> BodySubscribers.limiting(BodySubscribers.ofString(StandardCharsets.UTF_8), maxResponseBytes);
    }

    /** Resolve {@code path + query} against {@code baseUrl}, rejecting anything that escapes its origin. */
    private URI resolve(final String path, final String query) {
        final String reference = path + query;
        if (baseUrl.isEmpty()) {
            return URI.create(reference);
        }
        final URI base = URI.create(baseUrl);
        final URI uri = base.resolve(reference);   // an absolute reference would override the host → caught below
        if (!Objects.equals(base.getScheme(), uri.getScheme())
                || !Objects.equals(base.getHost(), uri.getHost())
                || base.getPort() != uri.getPort()) {
            throw new IllegalStateException("endpoint '" + path + "' escapes the configured origin");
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
                    builder.decimal(name, value.decimalValue());   // too big for long → keep as decimal
                }
            } else if (value.isNumber()) {
                builder.float64(name, value.asDouble());            // finite for valid JSON (MVP: double precision)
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
            columns.add(TableSchema.column(column, carrierType(first.get(column))));
        }
        return new TableSchema(columns);
    }
}
