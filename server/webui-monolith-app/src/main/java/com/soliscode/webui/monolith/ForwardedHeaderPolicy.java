/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.apache.catalina.Valve;
import org.apache.catalina.valves.RemoteIpValve;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.ForwardedHeaderFilter;

/**
 * Checks, before the connector starts, how this server would trust {@code X-Forwarded-For}
 * (ADR-0053 D2). The audit's source address is {@code getRemoteAddr()}, so whatever rewrites it decides
 * what a row records. The check is on what is INSTALLED, not on {@code server.forward-headers-strategy}:
 * Spring Boot installs Tomcat's {@code RemoteIpValve} under any strategy once a
 * {@code server.tomcat.remoteip.*-header} property is set.
 *
 * <ul>
 *   <li>A {@link ForwardedHeaderFilter} (the {@code framework} strategy, or one registered by hand) takes
 *       the LEFTMOST {@code X-Forwarded-For} value with no trusted-proxy list, so any client could write
 *       the address it is recorded under: boot is refused.
 *   <li>A {@code RemoteIpValve} while {@code server.tomcat.remoteip.internal-proxies} was never set trusts
 *       every private, loopback, link-local and CGNAT peer, which in a pod network is every peer: boot
 *       continues with a WARN. Whether the property was SET is the test, not a comparison with the
 *       default: Spring Boot always installs its own default list, and a CIDR list reads back in
 *       another form.
 * </ul>
 *
 * <p>Ordered last, so Spring Boot's own customizer (order 0) has already added the valve.
 */
@Component
final class ForwardedHeaderPolicy implements WebServerFactoryCustomizer<TomcatServletWebServerFactory>, Ordered {

    static final String INTERNAL_PROXIES = "server.tomcat.remoteip.internal-proxies";

    private static final Logger LOG = LoggerFactory.getLogger(ForwardedHeaderPolicy.class);

    private final ListableBeanFactory beans;
    private final Environment env;

    ForwardedHeaderPolicy(final ListableBeanFactory beanFactory, final Environment environment) {
        this.beans = beanFactory;
        this.env = environment;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void customize(final TomcatServletWebServerFactory factory) {
        if (forwardedHeaderFilterRegistered()) {
            throw new IllegalStateException("a ForwardedHeaderFilter is registered (server.forward-headers-strategy="
                    + "framework?): it trusts the leftmost X-Forwarded-For from any client, so audit source "
                    + "addresses could be forged. Use 'native' behind a proxy (doc 11, ADR-0053 D2)");
        }
        if (hasRemoteIpValve(factory) && !env.containsProperty(INTERNAL_PROXIES)) {
            LOG.warn("X-Forwarded-For is trusted from every private-range peer: a RemoteIpValve is installed and "
                    + "{} is not set. Narrow it to the proxy's addresses (doc 11, ADR-0053 D2)", INTERNAL_PROXIES);
        }
    }

    private boolean forwardedHeaderFilterRegistered() {
        if (!beans.getBeansOfType(ForwardedHeaderFilter.class, false, false).isEmpty()) {
            return true;
        }
        for (final FilterRegistrationBean<?> registration
                : beans.getBeansOfType(FilterRegistrationBean.class, false, false).values()) {
            if (registration.getFilter() instanceof ForwardedHeaderFilter) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasRemoteIpValve(final TomcatServletWebServerFactory factory) {
        for (final Valve valve : factory.getEngineValves()) {
            if (valve instanceof RemoteIpValve) {
                return true;
            }
        }
        return false;
    }
}
