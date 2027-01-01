/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.filesystem;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * Lists a directory named by a scope param, beneath a root an operator configured (ADR-0035 slice 7).
 *
 * <p>ADR-0035's motivating case, and the first source whose param is a <em>path</em>. §6 is built on
 * the distinction this class implements: the framework "does not know that {@code dir} is a path, that
 * paths have a root, or that {@code ..} traverses. Only the source knows." So the confinement is here,
 * and it is the whole of this plugin's security contract.
 *
 * <p>A <strong>pull</strong> source: it implements {@link #snapshot} and nothing else. The host drives
 * it on the table's declared cadence, on its own scheduler, and hands it the scope in
 * {@link SnapshotRequest#params()}. There is no stream to hold open, which is exactly right for a
 * directory listing — the data has no events, only a current state.
 */
public final class FilesystemPlugin implements DataSourcePlugin {

    /** The param naming which directory to list. Declared in {@code supportedParams}. */
    public static final String PARAM_DIR = "dir";

    /** The operator's bound. No default: see {@link #init}. */
    public static final String CONFIG_ROOT = "root";

    private static final String PLUGIN_ID = "soliscode.filesystem";

    /**
     * The ONE reason a client is ever given. See {@link #refuseScope}: a reason that discriminated
     * among {@link #confine}'s outcomes would be a filesystem-existence oracle for paths outside the
     * root, which is the boundary §6 exists to hold rather than to describe.
     */
    private static final String REFUSED = "'" + PARAM_DIR + "' is not a directory this source can read";

    private static final System.Logger LOG = System.getLogger(FilesystemPlugin.class.getName());

    private static final String COL_NAME = "name";
    private static final String COL_DIR = "dir";
    private static final String COL_SIZE = "sizeBytes";
    private static final String COL_DIRECTORY = "directory";
    private static final String COL_MODIFIED = "modified";

    private volatile @Nullable Path root;   // null until init() binds it

    /**
     * The public no-arg constructor the host instantiates this plugin with, at discovery and on each
     * (re)start. It holds no configuration until the host calls {@link #init}.
     */
    public FilesystemPlugin() {
        // Nothing to set up: init() reads the configuration.
    }

    @Override
    public PluginDescriptor descriptor() {
        // SNAPSHOT alone: a directory listing is read on demand, not streamed. `supportedParams`
        // declares what this plugin can be SCOPED by, and the host refuses to start a source whose
        // table uses a param not named here (ADR-0035 §2). `dir` is NOT entitlement-bearing — it
        // selects which directory, not whose data; what a session may see is the root's job, and the
        // root is the operator's.
        return new PluginDescriptor(PLUGIN_ID, Version.of(0, 1, 0), Version.of(0, 4, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null,
                Set.of(PARAM_DIR), Set.of());
    }

    /**
     * Resolve the operator's root, or refuse to start.
     *
     * <p><strong>No default, deliberately.</strong> A filesystem source that reads somewhere nobody
     * named is the failure ADR-0035 §6 exists to prevent, so the absence of a root is a startup
     * failure rather than a fallback. It is read from the data source's {@code config}, which the
     * reconciler resolves {@code ${ENV}} placeholders in, so the value can live in the environment
     * rather than in a published document.
     *
     * <p>Checked HERE rather than at serve time because this is the only place the refusal is visible:
     * a throw from {@link #snapshot} is contained by the host as a failed refresh, which would leave a
     * misconfigured source running and answering nothing.
     */
    @Override
    public void init(final PluginContext context) {
        final String configured = context.config().getString(CONFIG_ROOT)
                .filter(value -> !value.isBlank())
                .orElseThrow(() -> new IllegalStateException(
                        "filesystem source requires a '" + CONFIG_ROOT + "' in its config: it is the"
                                + " bound every 'dir' is resolved beneath, and there is no default"));
        final Path resolved;
        try {
            resolved = Path.of(configured).toRealPath();
        } catch (final IOException | InvalidPathException e) {
            throw new IllegalStateException(
                    "filesystem source root '" + configured + "' cannot be resolved", e);
        }
        if (!Files.isDirectory(resolved)) {
            throw new IllegalStateException(
                    "filesystem source root '" + configured + "' is not a directory");
        }
        this.root = resolved;
    }

    /**
     * Nothing to start: the root was resolved at {@link #init} and a listing holds no state between
     * reads. That statelessness is what ADR-0035 §4 means by a pull source staying stateless — the
     * host owns the cadence, the scope set and what each scope is showing.
     */
    @Override
    public void start() {
        // Intentionally empty.
    }

    /** Nothing to release: no watches, no handles, no threads. Slice 9's watch will change that. */
    @Override
    public void stop() {
        // Intentionally empty.
    }

    /**
     * List one directory's entries, or refuse.
     *
     * <p>The confinement runs on <strong>every read</strong>, not once when a subscription is
     * accepted, and that is not belt-and-braces: a symlink can be repointed between one read and the
     * next, and two paths reach this method without any subscribe of their own — a virtual table's
     * scopes are translated before they become demand, and a resumed session keeps its held scopes
     * across a detach. The boundary has to be where the read is.
     *
     * <p>Refusal is a throw. The host contains it as a failed refresh, so the subscriber sees a
     * pending subscription rather than a reason — a known deviation from §6, filed, and message
     * quality rather than containment: nothing outside the root is ever read.
     */
    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        // The param AS THE CLIENT WROTE IT, carried through to the rows. The resolution below is for
        // the READ; it must not reach a column, because the framework decides row-to-scope membership
        // by comparing the `dir` COLUMN to the param VALUE. Emitting the resolved path instead makes
        // those two different spellings of one thing, and the ingest bridge then drops every row —
        // silently, before the cache. `dir="."` is the sharpest case: it relativises to the EMPTY
        // path, so the one spelling that names the root matched nothing at all.
        final @Nullable String param = request.params().getString(PARAM_DIR);
        final Path directory = confine(param);
        final String requested = Objects.requireNonNull(param, "confine refuses an absent dir");
        final int maxRows = request.maxRows();
        final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        boolean cut = false;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (final Path entry : entries) {
                if (rows.size() >= maxRows) {
                    // Stopped rather than read whole. A `dir` is client-supplied, so "how many
                    // entries" is not this source's to assume — and the host asks for UNBOUNDED,
                    // which makes honouring the bound the plugin's job rather than a formality.
                    cut = true;
                    break;
                }
                row(requested, entry, rows);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot list '" + requested + "'", e);
        }
        final boolean truncated = cut;
        final Iterator<Map.Entry<RecordKey, FieldMap>> iterator = rows.entrySet().iterator();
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
                // Nothing held: the stream was drained before this was returned.
            }
        };
    }

    /**
     * Whether {@code params} names a directory this source may list — the §6 message (ADR-0035 slice 8).
     *
     * <p><strong>Every refusal reads the same, and that is the design.</strong> {@link #confine}
     * distinguishes five outcomes, and two of them differ only by whether a path OUTSIDE the root
     * exists: {@code ../../etc} resolves and then fails the containment check, while
     * {@code ../../nope} does not resolve at all. Those are useful in a log and are a
     * <em>filesystem-existence oracle</em> on the wire — any session entitled to this table could
     * probe arbitrary paths outside the operator's bound by reading which sentence came back. So the
     * detail is logged and one constant reason is returned.
     *
     * <p>The exception is never rendered, not even its message. {@code toRealPath} throws
     * {@link java.nio.file.NoSuchFileException}, whose message IS the absolute resolved path, and it
     * arrives here as the cause of the {@code IllegalArgumentException} {@code confine} throws. A
     * top-level string that keeps the root out of sight is not the same as an exception that does.
     *
     * <p>Not an enforcement point: the confinement is in {@link #snapshot}, on every read. This runs
     * once, at SUBSCRIBE, and exists so a refusal reads as a refusal instead of an empty table.
     */
    @Override
    public Optional<String> refuseScope(final TableSpec table, final FieldMap params) {
        if (root == null) {
            // No bound yet (or ever): a host condition, not a client's mistake. Answering "refused"
            // here would reject a legitimate subscription because this source failed to start — so
            // say nothing and let the host's fail-open ruling stand.
            return Optional.empty();
        }
        final @Nullable String dir;
        try {
            dir = params.getString(PARAM_DIR);
        } catch (final RuntimeException notAString) {
            // The framework handed a `dir` of the wrong TYPE — a declaration or host fault, not the
            // client's, and unreachable while this table declares `dir` as a string. Reporting it as a
            // refusal would blame a caller for something it could not have done.
            LOG.log(System.Logger.Level.WARNING,
                    () -> "'" + PARAM_DIR + "' arrived with an unexpected type", notAString);
            return Optional.empty();
        }
        try {
            confine(dir);
            return Optional.empty();
        } catch (final RuntimeException refused) {
            // WHICH outcome, with its cause, to the log ONLY — this is the discrimination the return
            // value deliberately throws away.
            LOG.log(System.Logger.Level.DEBUG,
                    () -> "refusing a scope for table '" + table.tableId() + "'", refused);
            return Optional.of(REFUSED);
        }
    }

    /** Healthy once a root is bound; the absence of one is a startup failure, not a degraded state. */
    @Override
    public HealthStatus health() {
        return root == null
                ? HealthStatus.down("filesystem source has no root")
                : HealthStatus.up();
    }

    /**
     * Resolve {@code dir} beneath the root, or throw.
     *
     * <p>Resolution before comparison is the whole rule. {@code root.resolve(dir)} alone would accept
     * {@code ../etc}, and a textual {@code startsWith} on the unresolved path would accept it too;
     * only {@code toRealPath}, which normalises AND follows symlinks, answers where the read would
     * actually land. An absolute {@code dir} is refused rather than resolved, because
     * {@code Path.resolve} would silently discard the root entirely.
     *
     * @param dir the scope's {@code dir}, or null when the scope does not carry one (refused)
     */
    private Path confine(final @Nullable String dir) {
        final Path bound = root;
        if (bound == null) {
            throw new IllegalStateException("filesystem source has no root: init did not run");
        }
        if (dir == null || dir.isBlank()) {
            throw new IllegalArgumentException("'" + PARAM_DIR + "' is required");
        }
        final Path requested;
        try {
            requested = Path.of(dir);
        } catch (final InvalidPathException notAPath) {
            throw new IllegalArgumentException("'" + PARAM_DIR + "' is not a path: " + dir, notAPath);
        }
        if (requested.isAbsolute()) {
            throw new IllegalArgumentException(
                    "'" + PARAM_DIR + "' must be relative to the source's root: " + dir);
        }
        final Path resolved;
        try {
            resolved = bound.resolve(requested).toRealPath();
        } catch (final IOException doesNotExist) {
            // §6: "a directory that does not exist is a rejection too", for the same reason a refused
            // one is — "there is nothing there" and "you may not look" are different facts.
            throw new IllegalArgumentException("no such directory under the source's root: " + dir,
                    doesNotExist);
        }
        if (!resolved.startsWith(bound)) {
            // Compared AFTER resolution, so this catches `..`, a symlink pointing outside, and any
            // combination of the two. The message deliberately does not echo where it landed.
            throw new IllegalArgumentException(
                    "'" + PARAM_DIR + "' escapes the source's root: " + dir);
        }
        if (!Files.isDirectory(resolved)) {
            throw new IllegalArgumentException("not a directory: " + dir);
        }
        return resolved;
    }

    /**
     * One entry, carrying the `dir` the CLIENT asked for rather than where it resolved to.
     *
     * <p>Both the column and the key take the requested spelling. The column because the framework
     * joins rows to scopes on it; the key because two spellings that resolve to one directory are two
     * scopes, and deriving the key from the resolution would collide them in the single keyed store
     * §3's disjointness depends on — a directory and a symlink to it would overwrite each other.
     */
    private void row(final String requested, final Path entry, final Map<RecordKey, FieldMap> rows) {
        final BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(entry, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
        } catch (final IOException vanished) {
            // A directory listing is a moving target: an entry can vanish between the listing and the
            // stat. Skipping it is right — the next read simply will not name it — and failing the
            // whole snapshot for one racing file would make an ordinary directory unusable.
            return;
        }
        final String name = Objects.requireNonNull(entry.getFileName(), "a listed entry has a name").toString();
        rows.put(RecordKey.of(requested + "/" + name), FieldMap.builder()
                .string(COL_NAME, name)
                .string(COL_DIR, requested)
                .int64(COL_SIZE, attributes.isRegularFile() ? attributes.size() : 0L)
                .bool(COL_DIRECTORY, attributes.isDirectory())
                .int64(COL_MODIFIED, attributes.lastModifiedTime().toMillis() * 1_000L)
                .build());
    }
}
