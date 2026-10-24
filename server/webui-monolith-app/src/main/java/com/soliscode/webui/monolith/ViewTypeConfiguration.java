package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.metadata.ViewTypeCatalog;

/**
 * The deployment's view types (ADR-0045 D1/D6, ADR-0046 D1/D5): the core types plus every pack installed
 * in {@code webui.packs.dir} (#275), which the client loads from {@code /packs}. No pack is on the
 * classpath: finance is installed like any other.
 *
 * <p>A declaration that does not parse fails the boot, naming the file ({@link OperatorPacks} reads them;
 * {@link ViewTypeCatalog#fromDeclarations} parses them): it is an install error, and the boot publish
 * could not validate a view of its types anyway. Two packs cannot share an id: {@link OperatorPacks}
 * keys them by their directory, which must be named by the id.
 */
@Configuration
public class ViewTypeConfiguration {

    @Bean
    public OperatorPacks operatorPacks(@Value("${webui.packs.dir:}") final String dir) {
        return OperatorPacks.read(dir);
    }

    @Bean
    public ViewTypeCatalog viewTypeCatalog(final OperatorPacks operatorPacks) {
        return load(operatorPacks);
    }

    static ViewTypeCatalog load(final OperatorPacks operatorPacks) {
        final Map<String, JsonNode> declarations = new LinkedHashMap<>();
        operatorPacks.packs().values().forEach(p -> declarations.put(p.origin(), p.declaration()));
        return ViewTypeCatalog.fromDeclarations(declarations);
    }
}
