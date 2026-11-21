/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.simulator;

import java.util.Locale;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Symbols are identities (keys, links): they must not depend on the JVM's default locale. */
class MarketSimulatorSymbolLocaleTest {

    @Test
    void symbolsUseLatinDigitsUnderEveryDefaultLocale() {
        final Locale previous = Locale.getDefault();
        try {
            for (final Locale locale : new Locale[] {Locale.forLanguageTag("ar-EG"),
                    Locale.forLanguageTag("hi-IN-u-nu-deva"), Locale.forLanguageTag("th-TH-u-nu-thai")}) {
                Locale.setDefault(locale);
                assertEquals("SIM00012", MarketSimulatorPlugin.symbol(12), locale.toLanguageTag());
            }
        } finally {
            Locale.setDefault(previous);
        }
    }
}
