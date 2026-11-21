/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.filesystem;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.SubscriptionRequest;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The confinement, which is this plugin's entire security contract (ADR-0035 §6).
 *
 * <p>§6 puts the bound here and not in the framework, because "only the source knows" that {@code dir}
 * is a path. So these tests are the proof of that boundary rather than a check on a listing: each one
 * names a way out of the root, and the escape tests matter more than the happy path.
 */
final class FilesystemPluginTest {

    @TempDir
    private Path sandbox;

    private Path root;
    private Path outside;
    private FilesystemPlugin plugin;

    @BeforeEach
    void setUp() throws IOException {
        root = Files.createDirectory(sandbox.resolve("root"));
        outside = Files.createDirectory(sandbox.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "not yours");
        Files.createDirectory(root.resolve("sub"));
        Files.writeString(root.resolve("a.txt"), "aaa");

        plugin = new FilesystemPlugin();
        plugin.init(contextWithRoot(root.toString()));
    }

    /** A context carrying just the one config key this plugin reads. */
    private static PluginContext contextWithRoot(final String rootValue) {
        final Map<String, String> config = rootValue == null
                ? Map.of() : Map.of(FilesystemPlugin.CONFIG_ROOT, rootValue);
        return new SimplePluginContext("fs", config, new VirtualThreadScheduler());
    }

    private List<Map.Entry<RecordKey, FieldMap>> list(final String dir) {
        final TableSpec table = TableSpec.of("files", List.of("path"));
        final SnapshotRequest request =
                SnapshotRequest.of(FieldMap.builder().string("dir", dir).build(),
                        SubscriptionRequest.UNBOUNDED);
        final List<Map.Entry<RecordKey, FieldMap>> rows = new ArrayList<>();
        try (SnapshotResult result = plugin.snapshot(table, request)) {
            result.rows().forEachRemaining(rows::add);
            assertFalse(result.truncated(), "a directory is read whole or refused, never partially");
        }
        return rows;
    }

    private void refuses(final String dir, final String because) {
        assertThrows(IllegalArgumentException.class, () -> list(dir), because);
    }

    private Optional<String> refusal(final String dir) {
        final TableSpec table = TableSpec.of("files", List.of("dir", "name"));
        final FieldMap params = dir == null
                ? FieldMap.builder().build() : FieldMap.builder().string("dir", dir).build();
        return plugin.refuseScope(table, params);
    }

    /** The ordinary case, so the refusals below are not passing for the wrong reason. */
    @Test
    void listsADirectoryBeneathTheRoot() {
        final List<Map.Entry<RecordKey, FieldMap>> rows = list(".");

        assertEquals(2, rows.size(), "one file and one subdirectory");
        assertTrue(rows.stream().anyMatch(r -> "a.txt".equals(r.getValue().getString("name"))));
        assertTrue(rows.stream().anyMatch(r -> Boolean.TRUE.equals(r.getValue().getBool("directory"))));
    }

    @Test
    void listsANestedDirectory() {
        assertEquals(0, list("sub").size(), "an empty subdirectory lists empty, and is not a refusal");
    }

    /** `..` is normalised away before the comparison, so a textual prefix check would not catch it. */
    @Test
    void refusesATraversalOutOfTheRoot() {
        refuses("../outside", "`..` escapes the root");
        refuses("sub/../../outside", "…including one that only escapes after normalisation");
    }

    /**
     * An absolute path is refused rather than resolved.
     *
     * <p>{@code Path.resolve} discards the base entirely when given an absolute path, so treating this
     * as ordinary input would hand the caller the whole filesystem with no traversal at all.
     */
    @Test
    void refusesAnAbsolutePath() {
        refuses(outside.toString(), "an absolute dir would discard the root");
    }

    /**
     * A symlink pointing out of the root is refused — the test that proves resolution over text.
     *
     * <p>The link's own path is entirely beneath the root, so every textual check passes it. Only
     * resolving where the read would land refuses it, which is why the confinement uses
     * {@code toRealPath} and compares afterwards.
     */
    @Test
    void refusesASymlinkThatLeavesTheRoot() throws IOException {
        Files.createSymbolicLink(root.resolve("escape"), outside);

        refuses("escape", "the link is inside the root; where it points is not");
    }

    /** A symlink that stays inside is fine — the rule is about where it lands, not that it is a link. */
    @Test
    void allowsASymlinkThatStaysInsideTheRoot() throws IOException {
        Files.createSymbolicLink(root.resolve("inner"), root.resolve("sub"));

        assertEquals(0, list("inner").size(), "resolves to an empty directory under the root");
    }

    /** §6: "a directory that does not exist is a rejection too", for the same reason a refused one is. */
    @Test
    void refusesADirectoryThatDoesNotExist() {
        refuses("nope", "there is nothing there, which is a different fact from an empty listing");
    }

    @Test
    void refusesAFileAndAMissingParam() {
        refuses("a.txt", "a file is not a directory");
        refuses("", "a blank dir names nothing");
    }

    /**
     * No root means the source does not start.
     *
     * <p>The absence of a bound is a startup failure rather than a fallback, because a filesystem
     * source reading somewhere nobody named is the failure §6 exists to prevent — and because a throw
     * from a read would be contained by the host, leaving a misconfigured source running and silent.
     */
    @Test
    void refusesToStartWithoutARoot() {
        assertThrows(IllegalStateException.class,
                () -> new FilesystemPlugin().init(contextWithRoot(null)),
                "there is no default root");
        assertThrows(IllegalStateException.class,
                () -> new FilesystemPlugin().init(contextWithRoot("   ")),
                "and a blank one is not a root");
        assertThrows(IllegalStateException.class,
                () -> new FilesystemPlugin().init(contextWithRoot(root.resolve("a.txt").toString())),
                "nor is a file");
    }

    /**
     * The descriptor is a contract the host enforces, not documentation.
     *
     * <p>`supportedParams` is what makes the host refuse to start a source whose table uses a param
     * this plugin does not declare — so a typo here is a source that serves the whole table unscoped,
     * which is the silent failure ADR-0035 §2's refusal exists to prevent. And `dir` is deliberately
     * NOT entitlement-bearing: it selects which directory, not whose data. What a session may reach is
     * the root's job, and the root is the operator's.
     */
    @Test
    void theDescriptorDeclaresWhatTheHostEnforces() {
        final PluginDescriptor descriptor = plugin.descriptor();

        assertEquals(Set.of("dir"), descriptor.supportedParams(), "the host checks this against metadata");
        assertEquals(Set.of(), descriptor.entitlementParams(), "`dir` selects which, not whose");
        assertEquals(Set.of(Capability.SNAPSHOT), descriptor.capabilities(),
                "pull only — a directory has a current state, not a stream of events");
    }

    /** Healthy once bound; the absence of a root is a startup failure rather than a degraded state. */
    @Test
    void healthReflectsWhetherARootIsBound() {
        assertEquals(HealthStatus.State.UP, plugin.health().state());
        assertEquals(HealthStatus.State.DOWN, new FilesystemPlugin().health().state(),
                "un-inited: no root, nothing servable");
    }

    /** Lifecycle is a no-op by design — a pull source holds nothing between reads (ADR-0035 §4). */
    @Test
    void startAndStopHoldNothing() {
        plugin.start();
        plugin.stop();

        assertEquals(0, list("sub").size(), "still serving after a stop/start cycle: nothing was held");
    }

    /**
     * Every row carries the `dir` THE CLIENT SENT, for every spelling of it.
     *
     * <p>This is the join, and it is the test this slice most needed. The framework decides which rows
     * belong to which scope by comparing this COLUMN against the PARAM value, so emitting the resolved
     * path instead makes them two spellings of one thing and the ingest bridge drops every row —
     * before the cache, before publish, with one log line and an empty panel.
     *
     * <p>`.` is the sharpest case and was the broken one: it relativises to the EMPTY path, so the one
     * spelling that names the source root matched nothing at all. A symlinked directory is the second:
     * it resolves to its target's name, which is never what the client typed.
     */
    @Test
    void everyRowCarriesTheDirTheClientSent() throws IOException {
        Files.createSymbolicLink(root.resolve("inner"), root.resolve("sub"));
        Files.writeString(root.resolve("sub").resolve("b.txt"), "bbb");

        for (final String spelling : new String[] {".", "sub", "./sub", "inner"}) {
            final List<Map.Entry<RecordKey, FieldMap>> rows = list(spelling);

            // Asserted before the loop: a per-row assertion over an empty list passes vacuously, which
            // is the shape of the very defect this test exists for — the old code emitted rows nobody
            // could join, and an empty result is what that looked like downstream.
            assertFalse(rows.isEmpty(), spelling + " must list something for the assertion to mean anything");
            for (final Map.Entry<RecordKey, FieldMap> row : rows) {
                assertEquals(spelling, row.getValue().getString("dir"),
                        "the dir column is what the framework joins on, so it must be the param");
            }
        }
    }

    /**
     * Two spellings of one directory are two scopes, and their keys must not collide.
     *
     * <p>Every scope of this table shares one keyed store, so a key derived from the RESOLVED path
     * would make `sub` and a symlink to it overwrite each other — breaking the disjointness §3
     * requires of a scoped table.
     */
    @Test
    void twoSpellingsOfOneDirectoryDoNotShareKeys() throws IOException {
        Files.createSymbolicLink(root.resolve("inner"), root.resolve("sub"));
        Files.writeString(root.resolve("sub").resolve("b.txt"), "bbb");

        final RecordKey viaName = list("sub").get(0).getKey();
        final RecordKey viaLink = list("inner").get(0).getKey();

        assertNotEquals(viaName, viaLink, "one keyed store, two scopes: the keys must stay apart");
    }

    /**
     * A row bound is honoured and reported, because `dir` is client-supplied.
     *
     * <p>The host asks for UNBOUNDED, so "how many entries" is not something this source may assume —
     * an earlier version read the whole directory and hard-coded `truncated() == false`, justified by
     * a claim that the host bounds the rows. It does not.
     */
    @Test
    void aRowBoundIsHonouredAndReported() {
        final TableSpec table = TableSpec.of("files", List.of("dir", "name"));
        final SnapshotRequest bounded =
                new SnapshotRequest(FieldMap.builder().string("dir", ".").build(), Optional.empty(), 1);

        final List<Map.Entry<RecordKey, FieldMap>> rows = new ArrayList<>();
        try (SnapshotResult result = plugin.snapshot(table, bounded)) {
            result.rows().forEachRemaining(rows::add);
            assertTrue(result.truncated(), "stopping short is reported, not silent");
        }
        assertEquals(1, rows.size(), "the bound is obeyed rather than noted");
    }

    /**
     * <strong>The refusal reason must not say WHICH refusal it is.</strong>
     *
     * <p>This is the one test in this class that is about the wire rather than the filesystem, and it
     * is the reason {@code refuseScope} returns a constant. {@code confine} can tell "that resolved,
     * and it is outside your root" from "that did not resolve at all" — and those two differ ONLY by
     * whether a path outside the root exists. Putting the difference on the wire would give any
     * session entitled to this table a filesystem-existence oracle for the whole machine.
     *
     * <p>Asserted as an EQUALITY between two reasons, deliberately, rather than by matching either
     * against a pattern: the leak is a <em>difference</em>, so only a comparison can see one. It also
     * survives someone adding a sixth outcome to {@code confine}, which a pattern match would not.
     */
    @Test
    void noRefusalSaysWhetherAPathOutsideTheRootExists() {
        final Optional<String> escapes = refusal("../outside");        // resolves; outside the root
        final Optional<String> absent = refusal("../nowhere-at-all");  // does not resolve at all

        assertTrue(escapes.isPresent(), "a path outside the root is refused");
        assertTrue(absent.isPresent(), "so is one that is not there");
        assertEquals(escapes.get(), absent.get(),
                "the two reasons must be indistinguishable, or the reason IS the oracle");
    }

    /**
     * Nor may it leak where the root is — including through an exception nobody meant to render.
     *
     * <p>{@code toRealPath} throws {@link java.nio.file.NoSuchFileException}, whose {@code getMessage}
     * IS the absolute path it failed on, and it arrives as the CAUSE of what {@code confine} throws.
     * A top-level string that keeps the root out of sight is not the same as an exception that does,
     * which is why the implementation renders neither.
     */
    @Test
    void noRefusalCarriesTheConfiguredRoot() {
        for (final String dir : List.of("../outside", "../nowhere", "/etc", "sub/../../outside", "")) {
            final String reason = refusal(dir).orElseThrow(() -> new AssertionError("refused: " + dir));
            assertFalse(reason.contains(root.toString()),
                    "the root's path must not reach the client, via '" + dir + "'");
            assertFalse(reason.contains(outside.toString()),
                    "nor must where it landed, via '" + dir + "'");
        }
    }

    /**
     * The ACCEPT direction, without which every assertion above passes against a plugin that refuses
     * everything — including one where {@code refuseScope} returns the constant unconditionally.
     */
    @Test
    void aDirectoryBeneathTheRootIsNotRefused() {
        assertEquals(Optional.empty(), refusal("."), "the root itself is readable");
        assertEquals(Optional.empty(), refusal("sub"), "and so is a directory beneath it");
    }

    /**
     * A blank or absent {@code dir} is refused, which makes it consistent with the framework's own
     * answer rather than kinder than it: {@code ScopeResolver} already rejects a SUBSCRIBE that omits
     * a required param, so blank being a spinner was the anomaly.
     */
    @Test
    void aBlankOrAbsentDirIsRefusedLikeAnyOtherUnreadableOne() {
        assertEquals(refusal("../outside"), refusal(""),
                "blank is refused, and says no more than any other refusal does");
        assertEquals(refusal("../outside"), refusal(null));
    }

    /**
     * No root bound yet is a HOST condition, not the client's mistake, so it is not an answer at all.
     *
     * <p>Refusing here would reject a legitimate subscription because this source failed to start —
     * and the host's fail-open rule already covers a source that is not running.
     */
    @Test
    void anUnconfiguredSourceRefusesNothingBecauseItAnswersNothing() {
        final FilesystemPlugin unbound = new FilesystemPlugin();

        assertEquals(Optional.empty(),
                unbound.refuseScope(TableSpec.of("files", List.of("dir", "name")),
                        FieldMap.builder().string("dir", "../outside").build()),
                "a source with no root says nothing, rather than refusing everything");
    }

    /**
     * The confinement is on the READ path; the refusal is a message, and the two are not the same
     * check with two names.
     *
     * <p>Proved on the one input where they deliberately DISAGREE. An unconfigured source answers
     * nothing — a host condition is not a client's mistake — and yet its {@code snapshot} still
     * refuses. If {@code refuseScope} were the boundary, this read would go through.
     */
    @Test
    void theReadIsConfinedEvenWhereTheAskDeliberatelySaysNothing() {
        final FilesystemPlugin unbound = new FilesystemPlugin();
        final TableSpec table = TableSpec.of("files", List.of("dir", "name"));
        final FieldMap params = FieldMap.builder().string("dir", "sub").build();

        assertEquals(Optional.empty(), unbound.refuseScope(table, params),
                "no root bound: the ask has nothing to say");
        assertThrows(IllegalStateException.class,
                () -> unbound.snapshot(table, SnapshotRequest.of(params, SubscriptionRequest.UNBOUNDED)),
                "...and the read refuses anyway, which is what makes the ask advisory");
    }
}
