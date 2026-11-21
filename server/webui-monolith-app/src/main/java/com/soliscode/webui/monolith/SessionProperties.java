/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * What claims a session can supply, as a deployment states them (#197, ADR-0035 §7).
 *
 * <p>Bound rather than read with {@code @Value} because {@link #claims} is a MAP, which
 * {@code @Value} cannot bind at all — and because the subject claim moving into the same record
 * keeps one mechanism instead of two. {@code SessionClaimsBindingTest} exists because this area
 * already shipped a property bound to nothing once; both of these are covered there now.
 *
 * <p>This record is a declaration, not a discovery. The server cannot ask an IdP which claims its
 * tokens will carry, so an operator says so here and the metadata publish gate checks documents
 * against the answer. The two can disagree — a claim declared here that the IdP never emits
 * publishes clean and then refuses every subscribe — which is why a refusal on the inject path logs
 * server-side instead of only telling the client (see {@code ScopeResolver}).
 *
 * @param subjectClaim the claim name the session's subject travels under. Deployment-specific, so
 *                     configurable rather than guessed: a `principal` param that genuinely names the
 *                     subject (`owner`, `userId`) says so instead of having its document refused over
 *                     a spelling.
 * @param devClaims    what DEV-mode's synthetic principal supplies, as claim name → value. Values are
 *                     text here (a properties file has nothing else) and are coerced to the claim's
 *                     declared type, so an `int64` claim is written {@code 42} and arrives as a long.
 *                     Deliberately under {@code webui.session} rather than beside
 *                     {@code webui.oidc.dev-roles}: it has to AGREE with {@link #claims} — a value
 *                     for a claim nobody declared is unusable, and is refused at startup — and
 *                     putting the two keys together is what makes that agreement visible. It also
 *                     binds through the one mechanism that already has a test. Without it a bundled
 *                     document declaring a `principal` param publishes in dev and then refuses every
 *                     subscribe, because the dev principal supplies no claims at all (#197).
 * @param claims       every OTHER claim the session can supply, as claim name → declared type. The
 *                     type vocabulary is the param one (`string`, `int64`, `float64`, `decimal`,
 *                     `bool`, `timestamp`), because this answer is compared against a param's
 *                     declared `type` at publish and used to accept or refuse the token's value at
 *                     subscribe. An unknown type here would make both comparisons meaningless, so
 *                     {@link SessionClaims.Configured} refuses to start on one.
 */
@ConfigurationProperties(prefix = "webui.session")
public record SessionProperties(
        @DefaultValue(SessionClaims.SubjectOnly.DEFAULT_SUBJECT_CLAIM) String subjectClaim,
        @DefaultValue Map<String, String> claims,
        @DefaultValue Map<String, String> devClaims) {
}
