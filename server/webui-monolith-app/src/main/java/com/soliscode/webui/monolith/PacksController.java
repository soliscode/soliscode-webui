package com.soliscode.webui.monolith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.ViewTypeCatalog;

/**
 * The panel packs the client loads at startup (ADR-0045 D10, #275).
 *
 * <p>{@code GET /packs/index.json} lists every OPERATOR pack with its full declaration (the one publish
 * validated against, so the client's slot check, options and settings read exactly it) and the URL of its
 * bundle, or the reason there is none. It also lists every FIRST-PARTY pack's id and version: those are
 * compiled into the shell, and the shell compares versions, because the server validated documents against
 * one declaration and the client would render against another.
 *
 * <p>{@code GET /packs/<id>/<file>} serves one file of an operator pack. The file name is one path segment
 * with no leading dot, and its real path must stay under the pack's real directory, so neither {@code ..}
 * nor a symlink can reach anything else. Only modules, JSON and source maps are served, each with its own
 * type and {@code nosniff}: a browser must never guess a pack file's type.
 */
@RestController
public final class PacksController {

    private static final String NOSNIFF = "nosniff";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ViewTypeCatalog catalog;
    private final OperatorPacks operatorPacks;

    public PacksController(final ViewTypeCatalog viewTypes, final OperatorPacks installed) {
        this.catalog = viewTypes;
        this.operatorPacks = installed;
    }

    @GetMapping("/packs/index.json")
    public ResponseEntity<String> index() throws JsonProcessingException {
        final Map<String, OperatorPacks.Pack> operator = operatorPacks.packs();
        final List<Map<String, Object>> firstParty = new ArrayList<>();
        for (final String id : catalog.packIds()) {
            if (!operator.containsKey(id)) {
                firstParty.add(Map.of("id", id, "version", catalog.pack(id).version()));
            }
        }
        final List<Map<String, Object>> installed = new ArrayList<>();
        for (final OperatorPacks.Pack pack : operator.values()) {
            final Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("declaration", pack.declaration());
            entry.put("bundle", pack.bundle() == null ? null : "/packs/" + pack.id() + "/" + pack.bundle());
            entry.put("problem", pack.problem());
            installed.add(entry);
        }
        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("firstParty", firstParty);
        body.put("operator", installed);
        // Written with OUR (Jackson 2) mapper: the declarations are its JsonNodes, which the web layer's
        // own Jackson would serialise as beans.
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noCache())
                .header("X-Content-Type-Options", NOSNIFF)
                .body(MAPPER.writeValueAsString(body));
    }

    @GetMapping("/packs/{id}/{file}")
    public ResponseEntity<byte[]> file(@PathVariable("id") final String id, @PathVariable("file") final String file)
            throws IOException {
        final OperatorPacks.Pack pack = operatorPacks.packs().get(id);
        final MediaType type = typeOf(file);
        if (pack == null || type == null || !OperatorPacks.FILE_NAME.matcher(file).matches()) {
            return ResponseEntity.notFound().build();
        }
        final Path candidate = pack.root().resolve(file);
        if (!Files.isRegularFile(candidate)) {
            return ResponseEntity.notFound().build();
        }
        // The REAL path, so a symlink inside the pack directory cannot point outside it.
        final Path real = candidate.toRealPath();
        if (!real.startsWith(pack.root())) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(type)
                .header("X-Content-Type-Options", NOSNIFF)
                // Revalidated on every load, conservatively. Bundle names are content-hashed, so a proxy or
                // CDN in front may cache them hard; the no-cache index is what changes when a pack does.
                .header(HttpHeaders.CACHE_CONTROL, CacheControl.noCache().getHeaderValue())
                .body(Files.readAllBytes(real));
    }

    /** The served type by extension, or null for a file a pack does not serve. */
    static MediaType typeOf(final String file) {
        if (file.endsWith(".js") || file.endsWith(".mjs")) {
            return new MediaType("text", "javascript");
        }
        if (file.endsWith(".json") || file.endsWith(".map")) {
            return MediaType.APPLICATION_JSON;
        }
        return null;
    }
}
