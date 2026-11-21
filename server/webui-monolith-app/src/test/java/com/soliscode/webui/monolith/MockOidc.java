/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

/**
 * An in-process OIDC issuer for tests: an RSA key pair, a JWKS endpoint served on a loopback port,
 * and signed-JWT minting with controllable claims/expiry. Exercises the same validation code path
 * as a real IdP (RS256 + JWKS) with no container or network — Docker-free and fast.
 */
final class MockOidc implements AutoCloseable {

    private final String issuer;
    private volatile RSAKey signingKey;
    private volatile byte[] jwks;
    private final AtomicInteger fetches = new AtomicInteger();
    private final HttpServer server;

    MockOidc(final String issuerUri) throws Exception {
        this(issuerUri, "mock-key");
    }

    /** With its own key id — a {@code kid} another issuer's JWKS does not have (ADR-0044 key_not_found). */
    MockOidc(final String issuerUri, final String keyId) throws Exception {
        this.issuer = issuerUri;
        this.signingKey = new RSAKeyGenerator(2048)
                .keyID(keyId)
                .algorithm(JWSAlgorithm.RS256)
                .generate();
        this.jwks = new JWKSet(signingKey.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/jwks", exchange -> {
            fetches.incrementAndGet();
            final byte[] served = this.jwks;
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, served.length);
            try (var body = exchange.getResponseBody()) {
                body.write(served);
            }
        });
        this.server.start();
    }

    /** How many times the JWKS endpoint has been fetched (#269). */
    int jwksFetches() {
        return fetches.get();
    }

    /**
     * Rotates to a new signing key with id {@code keyId}, as an IdP does: the JWKS publishes the new
     * key beside the old one, and tokens minted from now on carry the new {@code kid} (#269).
     */
    void rotate(final String keyId) throws Exception {
        final RSAKey next = new RSAKeyGenerator(2048).keyID(keyId).algorithm(JWSAlgorithm.RS256).generate();
        this.jwks = new JWKSet(List.of(next.toPublicJWK(), signingKey.toPublicJWK()))
                .toString().getBytes(StandardCharsets.UTF_8);
        this.signingKey = next;
    }

    URL jwksUri() throws Exception {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/jwks").toURL();
    }

    String mint(final String subject, final String username, final List<String> roles,
            final String audience, final Instant expiry) throws Exception {
        return mint(subject, username, roles, audience, expiry, Map.of());
    }

    /**
     * As {@link #mint}, plus arbitrary extra claims — for #197, where the point is that a claim's
     * JSON SHAPE decides whether it can scope a subscription. Values go in as given, so a test can
     * mint the shapes an IdP really produces: a string, a number, a boolean, a list for a group
     * claim, a nested object.
     */
    String mint(final String subject, final String username, final List<String> roles,
            final String audience, final Instant expiry, final Map<String, Object> extra)
            throws Exception {
        final JWTClaimsSet.Builder builder = claims(subject, audience, expiry)
                .claim("preferred_username", username)
                .claim("realm_access", Map.of("roles", roles));
        extra.forEach(builder::claim);
        final SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.getKeyID()).build(),
                builder.build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    /** A validly signed token whose header carries {@code typ} — for a disallowed type (ADR-0044). */
    String mintWithType(final String subject, final String audience, final Instant expiry, final String typ)
            throws Exception {
        final SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID(signingKey.getKeyID()).type(new com.nimbusds.jose.JOSEObjectType(typ)).build(),
                claims(subject, audience, expiry).build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }

    /** An unsigned (alg:none) token — an attack the validator must reject. */
    String mintUnsigned(final String subject, final String audience, final Instant expiry) {
        return new PlainJWT(claims(subject, audience, expiry).build()).serialize();
    }

    /** An HS256 (symmetric) token — an algorithm-confusion attack the validator must reject. */
    String mintHs256(final String subject, final String audience, final Instant expiry,
            final byte[] secret) throws Exception {
        final SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).build(),
                claims(subject, audience, expiry).build());
        jwt.sign(new MACSigner(secret));
        return jwt.serialize();
    }

    private JWTClaimsSet.Builder claims(final String subject, final String audience,
            final Instant expiry) {
        return new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(subject)
                .audience(audience)
                .expirationTime(Date.from(expiry));
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
