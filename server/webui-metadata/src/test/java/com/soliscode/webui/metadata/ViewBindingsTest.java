/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The pack-view refusals {@code metadata/vectors/packs/views.json} leaves untaken (#273): a pack view
 * with no {@code bind} at all, a non-string slot binding, and a {@code config} or {@code settingDefaults}
 * that is not an object. Each pins path and message, over the vectors' own {@code probe.bars} pack.
 */
final class ViewBindingsTest {

    private static final String PACK = """
            { "id": "probe", "version": "1.0.0", "contract": 1, "viewTypes": [ { "name": "bars", "title": "Bars",
              "data": { "mode": "series", "x": "time", "seriesKey": "series", "upsert": "byX", "downsample": "none" },
              "slots": { "time": { "types": ["timestamp", "int64"], "required": true },
                         "value": { "types": ["int64", "float64", "decimal"], "required": true },
                         "series": { "types": ["string"] } },
              "options": [ { "id": "depth", "type": "integer", "default": 500, "minimum": 1, "maximum": 10000 } ],
              "settings": [ { "id": "probe.upColor", "type": "color", "scopes": ["global", "app", "panel"] } ] } ] }
            """;

    /** Each error validating a 1.22 document whose one panel holds {@code view} ({@code probe.bars}). */
    private static List<String> errors(final String viewKeys) {
        final PackDeclaration pack;
        try {
            pack = PackDeclaration.parse(new ObjectMapper().readTree(PACK)).declaration();
        } catch (final JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
        final String doc = """
                { "metadataVersion": "1.22", "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "s1", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "bars", "type": "source", "source": "s1", "key": ["t"],
                    "columns": [ { "id": "t", "type": "timestamp" }, { "id": "v", "type": "float64" } ] } ],
                  "panels": [ { "id": "p", "title": "P", "view": { "type": "probe.bars", "table": "bars"%s } } ] }
                """.formatted(viewKeys);
        return new MetadataValidator().validate(doc, new ValidationInputs(Map.of(), new ViewTypeCatalog(List.of(pack))))
                .stream().map(e -> e.path() + ": " + e.message()).toList();
    }

    @Test
    void aPackViewWithNoBindIsToldEachRequiredSlot() {
        assertEquals(List.of("/panels/0/view/bind: required slot 'time' is not bound",
                "/panels/0/view/bind: required slot 'value' is not bound"), errors(""));
    }

    @Test
    void aSlotBoundToANonStringIsRefused() {
        assertEquals(List.of("/panels/0/view/bind/time: a slot binding must be a column id",
                "/panels/0/view/bind/value: a slot binding must be a column id"),
                errors(", \"bind\": { \"time\": 5, \"value\": \"\" }"));
    }

    @Test
    void aConfigThatIsNotAnObjectIsRefused() {
        assertEquals(List.of("/panels/0/view/config: 'config' must be an object of option → value"),
                errors(", \"bind\": { \"time\": \"t\", \"value\": \"v\" }, \"config\": 5"));
    }

    @Test
    void settingDefaultsThatAreNotAnObjectAreRefused() {
        assertEquals(List.of(
                "/panels/0/view/settingDefaults: 'settingDefaults' must be an object of setting id → value"),
                errors(", \"bind\": { \"time\": \"t\", \"value\": \"v\" }, \"settingDefaults\": [1]"));
    }
}
