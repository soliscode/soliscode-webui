package com.soliscode.webui.adapter;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.soliscode.webui.adapter.AdapterProperties.Source;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Binding contract for the source {@code singleton} flag (issue #44 slice 4): it is off by default (a
 * source runs on every member) and binds {@code true} when set, so an operator can declare a
 * singleton-by-nature source that the host elects a single active instance for.
 */
class AdapterPropertiesBindingTest {

    private static Source bindSource(final String singletonProperty) {
        final MapConfigurationPropertySource source = new MapConfigurationPropertySource();
        source.put("webui.adapter.sources[0].id", "src.orders");
        source.put("webui.adapter.sources[0].plugin-id", "soliscode.market-simulator");
        source.put("webui.adapter.sources[0].tables[0].id", "orders");
        source.put("webui.adapter.sources[0].tables[0].key-columns[0]", "orderId");
        if (singletonProperty != null) {
            source.put("webui.adapter.sources[0].singleton", singletonProperty);
        }
        final AdapterProperties bound = new Binder(source).bind("webui", AdapterProperties.class).get();
        return bound.adapter().sources().get(0);
    }

    @Test
    void singletonDefaultsToFalseWhenUnset() {
        final Source source = bindSource(null);
        assertThat(source.singleton()).isFalse();
        assertThat(source.toDefinition().singleton()).isFalse();
    }

    @Test
    void singletonBindsTrueWhenSet() {
        final Source source = bindSource("true");
        assertThat(source.singleton()).isTrue();
        assertThat(source.toDefinition().singleton()).isTrue();
    }
}
