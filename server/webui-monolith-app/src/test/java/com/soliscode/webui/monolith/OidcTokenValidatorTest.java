package com.soliscode.webui.monolith;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OidcTokenValidatorTest {

    private static final String ISSUER = "https://idp.test/realms/webui";

    private MockOidc idp;
    private OidcTokenValidator validator;

    @BeforeEach
    void setUp() throws Exception {
        idp = new MockOidc(ISSUER);
        validator = new OidcTokenValidator(ISSUER, idp.jwksUri());
    }

    @AfterEach
    void tearDown() {
        idp.close();
    }

    @Test
    void acceptsAValidTokenAndExtractsIdentityAndRoles() throws Exception {
        final String token = idp.mint("u-1", "trader",
                List.of("trader", "viewer"), Instant.now().plus(Duration.ofMinutes(5)));
        final AuthPrincipal principal = validator.validate(token);
        assertEquals("u-1", principal.subject());
        assertEquals("trader", principal.username());
        assertEquals(java.util.Set.of("trader", "viewer"), principal.roles());
    }

    @Test
    void rejectsAnExpiredToken() throws Exception {
        final String token = idp.mint("u-1", "trader",
                List.of("trader"), Instant.now().minus(Duration.ofMinutes(1)));
        assertThrows(TokenValidationException.class, () -> validator.validate(token));
    }

    @Test
    void rejectsAWrongIssuer() throws Exception {
        try (MockOidc other = new MockOidc("https://evil.test/realms/webui")) {
            final OidcTokenValidator strict = new OidcTokenValidator(ISSUER, other.jwksUri());
            final String token = other.mint("u-1", "trader",
                    List.of("trader"), Instant.now().plus(Duration.ofMinutes(5)));
            assertThrows(TokenValidationException.class, () -> strict.validate(token));
        }
    }

    @Test
    void rejectsATokenSignedByAnUnknownKey() throws Exception {
        // Token from a different issuer's keys, but validated against our JWKS → no matching key.
        try (MockOidc forger = new MockOidc(ISSUER)) {
            final String token = forger.mint("u-1", "trader",
                    List.of("trader"), Instant.now().plus(Duration.ofMinutes(5)));
            assertThrows(TokenValidationException.class, () -> validator.validate(token));
        }
    }

    @Test
    void toleratesATokenWithNoRoles() throws Exception {
        final String token = idp.mint("u-2", "viewer", List.of(),
                Instant.now().plus(Duration.ofMinutes(5)));
        final AuthPrincipal principal = validator.validate(token);
        assertEquals("u-2", principal.subject());
        assertTrue(principal.roles().isEmpty());
    }
}
