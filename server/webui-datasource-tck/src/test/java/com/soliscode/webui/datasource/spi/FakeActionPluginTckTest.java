package com.soliscode.webui.datasource.spi;

import java.util.List;

import com.soliscode.webui.datasource.spi.tck.AbstractActionPluginTck;
import com.soliscode.webui.plugin.spi.ActionPlugin;

/**
 * Proves the ACTION kit passes against a conformant reference plugin — the counterpart to
 * {@link FakeSubscribePluginTckTest}, and new in #214.
 *
 * <p>Before this, `AbstractActionPluginTck`'s only subclass anywhere was in `webui-datasource-simulator`.
 * A conformance kit with no self-test can fail a good plugin and nobody finds out until an author does.
 */
class FakeActionPluginTckTest extends AbstractActionPluginTck {

    @Override
    protected ActionPlugin createPlugin() {
        return new FakeActionPlugin();
    }

    @Override
    protected ActionPlugin.ActionParamsRequest paramsRequest() {
        return new ActionPlugin.ActionParamsRequest("act", "venues", List.of("row-1"));
    }
}
