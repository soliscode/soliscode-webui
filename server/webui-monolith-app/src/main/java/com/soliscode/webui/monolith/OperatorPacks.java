/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The installed panel packs in {@code webui.packs.dir} (ADR-0045 D10, #275): every pack, finance included
 * (ADR-0046: nothing is on the classpath).
 *
 * <p>Each subdirectory {@code <dir>/<id>/} holds the pack's {@code pack.json} (the declaration publish
 * validates against) and the bundle its build produced, named by {@code pack-index.json}. The declaration
 * is read at boot and a bad one fails the boot: the boot publish could not validate a document using its
 * types anyway. The BUNDLE is never a boot failure (D1): a missing or
 * mismatched one is reported in {@code /packs/index.json}, and the client shows it in the pack's panels.
 *
 * <p>Blank or unset {@code webui.packs.dir} means no operator packs, which is the default.
 */
public final class OperatorPacks {

    /** A file name a pack may serve: one path segment, no leading dot. */
    static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]*");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, Pack> packs;

    private OperatorPacks(final Map<String, Pack> byId) {
        this.packs = Collections.unmodifiableMap(byId);
    }

    /**
     * One installed pack.
     *
     * @param id          the directory name, which must equal the declaration's id
     * @param root        the pack directory's REAL path (files are served only from under it)
     * @param origin      where the declaration came from, for error messages
     * @param declaration the raw declaration, as the catalog parsed it
     * @param bundle      the bundle file name, or null when it cannot be served
     * @param problem     why the bundle cannot be served, or null
     */
    public record Pack(String id, Path root, String origin, JsonNode declaration, @Nullable String bundle,
            @Nullable String problem) {
    }

    /** No operator packs. */
    static OperatorPacks none() {
        return new OperatorPacks(Map.of());
    }

    /** The packs under {@code dir}; blank means none. A declaration that cannot be read fails the boot. */
    static OperatorPacks read(final String dir) {
        if (dir == null || dir.isBlank()) {
            return none();
        }
        final Path base = Path.of(dir);
        if (!Files.isDirectory(base)) {
            throw new IllegalStateException("webui.packs.dir is not a directory: " + base.toAbsolutePath());
        }
        final Map<String, Pack> byId = new LinkedHashMap<>();
        final List<Path> dirs = new ArrayList<>();
        try (Stream<Path> children = Files.list(base)) {
            // Dot directories (.git, an editor's scratch) are not packs.
            children.filter(Files::isDirectory)
                    .filter(d -> !directoryName(d).startsWith("."))
                    .sorted()
                    .forEach(dirs::add);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot list webui.packs.dir " + base, e);
        }
        for (final Path packDir : dirs) {
            final Pack pack = readPack(packDir);
            byId.put(pack.id(), pack);
        }
        return new OperatorPacks(byId);
    }

    /** The name of a directory listed in {@code webui.packs.dir}; only a root has none, and no listing holds one. */
    private static String directoryName(final Path listed) {
        return Objects.requireNonNull(listed.getFileName(), "a listed directory has a name").toString();
    }

    private static Pack readPack(final Path packDir) {
        final Path declarationFile = packDir.resolve("pack.json");
        final String origin = declarationFile.toString();
        final JsonNode declaration;
        final Path root;
        try {
            declaration = MAPPER.readTree(declarationFile.toFile());
            root = packDir.toRealPath();
        } catch (final IOException e) {
            throw new IllegalStateException("cannot read the panel pack declaration " + origin, e);
        }
        final String id = directoryName(packDir);
        final String declared = declaration.path("id").asText("");
        if (!id.equals(declared)) {
            throw new IllegalStateException("the panel pack in " + packDir + " declares the id '" + declared
                    + "': an operator pack's directory must be named by its id");
        }
        final String version = declaration.path("version").asText("");
        String bundle = null;
        String problem;
        final Path index = packDir.resolve("pack-index.json");
        try {
            final JsonNode built = MAPPER.readTree(index.toFile());
            final String file = built.path("bundle").asText("");
            final String builtFrom = built.path("version").asText("");
            // The same containment the controller applies when serving: a symlinked bundle pointing out of
            // the pack would be advertised here and refused there, reading as "did not load" in the shell.
            if (!FILE_NAME.matcher(file).matches() || !Files.isRegularFile(packDir.resolve(file))
                    || !packDir.resolve(file).toRealPath().startsWith(root)) {
                problem = "pack-index.json names no bundle file in the pack directory: '" + file + "'";
            } else if (!builtFrom.equals(version)) {
                problem = "the bundle was built from version " + builtFrom + ", the declaration is " + version;
            } else {
                bundle = file;
                problem = null;
            }
        } catch (final IOException e) {
            problem = "the pack has no readable pack-index.json (was it built with @soliscode/panel-sdk/vite?)";
        }
        return new Pack(id, root, origin, declaration, bundle, problem);
    }

    /**
     * The installed packs by id, in directory order.
     *
     * @return an unmodifiable map from pack id to pack, ordered by directory name; empty when none
     */
    public Map<String, Pack> packs() {
        return packs;
    }
}
