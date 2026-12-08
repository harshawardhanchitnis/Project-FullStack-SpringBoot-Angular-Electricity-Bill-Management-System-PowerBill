package com.powerbill.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.crypto.SecretKey;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtValidationException;

/** Signing-key selection, access-token claims and the session checks the JWT decoder runs on every request. */
@ExtendWith(MockitoExtension.class)
class SecurityTokensTests {
    private static final String CONFIGURED = "ab".repeat(32);
    private static final String LOCAL = "cd".repeat(32);

    @Mock IdentityStore identities;
    @Mock SessionRevocations revocations;
    @Mock AuthStateCache states;
    final SecurityTokens tokens = new SecurityTokens();
    MockEnvironment environment;
    JwtEncoder encoder;
    JwtDecoder decoder;

    @BeforeEach
    void setUp() {
        environment = new MockEnvironment();
        SecretKey key = tokens.gridiqSigningKey(environment, CONFIGURED, LOCAL);
        encoder = tokens.jwtEncoder(key);
        decoder = tokens.jwtDecoder(key, identities, revocations, states, environment);
    }

    @Test
    void theConfiguredSecretWinsAndTheLocalOneOnlyFillsInForDevAndTest() {
        assertThat(tokens.gridiqSigningKey(environment, CONFIGURED, LOCAL).getEncoded())
                .isEqualTo(java.util.HexFormat.of().parseHex(CONFIGURED));
        environment.setActiveProfiles("test");
        assertThat(tokens.gridiqSigningKey(environment, "", LOCAL).getEncoded())
                .isEqualTo(java.util.HexFormat.of().parseHex(LOCAL));
    }

    @Test
    void aMissingOrMalformedSecretStopsStartup() {
        assertThatThrownBy(() -> tokens.gridiqSigningKey(environment, "", LOCAL))
                .isInstanceOf(IllegalStateException.class);
        environment.setActiveProfiles("dev", "prod");
        assertThatThrownBy(() -> tokens.gridiqSigningKey(environment, "", LOCAL))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> tokens.gridiqSigningKey(environment, "not-hex", LOCAL))
                .hasMessageContaining("64 hex digits");
    }

    @Test
    void accessTokensNeverOutliveTheirSessionFamily() {
        var user = user(UUID.randomUUID(), "ananya@example.test", "ACTIVE", "CUSTOMER", 2);
        UUID family = UUID.randomUUID();
        Instant familyExpiry = Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.SECONDS);
        expectActiveSession(user, family);

        Jwt jwt = decoder.decode(SecurityTokens.accessToken(encoder, user, family, familyExpiry));

        assertThat(jwt.getExpiresAt()).isEqualTo(familyExpiry);
        assertThat(jwt.getSubject()).isEqualTo(user.id().toString());
        assertThat(jwt.getClaimAsString("sid")).isEqualTo(family.toString());
        assertThat(jwt.getAudience()).containsExactly(SecurityTokens.AUDIENCE);
    }

    @Test
    void aLongSessionStillGetsAFifteenMinuteAccessToken() {
        var user = user(UUID.randomUUID(), "agent@example.test", "ACTIVE", "SUPPORT_AGENT", 0);
        UUID family = UUID.randomUUID();
        expectActiveSession(user, family);

        Jwt jwt = decoder.decode(SecurityTokens.accessToken(encoder, user, family, Instant.now().plusSeconds(86_400)));

        assertThat(jwt.getExpiresAt()).isBefore(Instant.now().plusSeconds(SecurityTokens.ACCESS_SECONDS + 5));
    }

    @Test
    void tokensWithoutExpiryOrForAnotherAudienceAreRejected() {
        UUID user = UUID.randomUUID();
        UUID family = UUID.randomUUID();

        assertRejected(claims(user, family, builder -> builder.claims(all -> all.remove("exp"))));
        assertRejected(claims(user, family, builder -> builder.audience(List.of("another-api"))));
        assertRejected(claims(user, family, builder -> builder.claims(all -> all.remove("aud"))));
    }

    @Test
    void tokensWithoutAUserOrSessionIdAreRejected() {
        UUID family = UUID.randomUUID();

        assertRejected(claims(UUID.randomUUID(), family, builder -> builder.subject("not-a-uuid")));
        assertRejected(claims(UUID.randomUUID(), family, builder -> builder.claims(all -> all.remove("sid"))));
    }

    @Test
    void tokensWithoutANumericSessionVersionOrFromARevokedFamilyAreRejected() {
        UUID user = UUID.randomUUID();
        UUID revoked = UUID.randomUUID();
        when(revocations.contains(revoked)).thenReturn(true);

        assertRejected(claims(user, UUID.randomUUID(), builder -> builder.claim("sv", "one")));
        assertRejected(claims(user, revoked, builder -> {}));
    }

    @Test
    void tokensForDisabledUsersStaleVersionsChangedRolesOrEndedSessionsAreRejected() {
        UUID family = UUID.randomUUID();
        var disabled = user(UUID.randomUUID(), "off@example.test", "DISABLED", "CUSTOMER", 0);
        loadsUser(disabled);
        var stale = user(UUID.randomUUID(), "stale@example.test", "ACTIVE", "CUSTOMER", 3);
        loadsUser(stale);
        var promoted = user(UUID.randomUUID(), "promoted@example.test", "ACTIVE", "SUPER_ADMIN", 0);
        loadsUser(promoted);
        var loggedOut = user(UUID.randomUUID(), "out@example.test", "ACTIVE", "CUSTOMER", 0);
        loadsUser(loggedOut);
        when(states.familyActive(eq(family), any())).thenAnswer(call -> call.<BooleanSupplier>getArgument(1)
                .getAsBoolean());
        when(identities.activeFamily(loggedOut.id(), family)).thenReturn(false);
        UUID missing = UUID.randomUUID();
        when(states.user(eq(missing), any())).thenAnswer(call -> call.<Supplier<Optional<AuthStateCache.State>>>
                getArgument(1).get());
        when(identities.byId(missing, false)).thenReturn(Optional.empty());

        assertRejected(claims(disabled.id(), family, builder -> {}));
        assertRejected(claims(stale.id(), family, builder -> builder.claim("sv", 2)));
        assertRejected(claims(promoted.id(), family, builder -> builder.claim("role", "CUSTOMER")));
        assertRejected(claims(loggedOut.id(), family, builder -> {}));
        assertRejected(claims(missing, family, builder -> {}));
    }

    @Test
    void demoAccountsAuthenticateOnlyInDemoMode() {
        var demo = user(UUID.randomUUID(), "asha" + SecurityTokens.DEMO_DOMAIN, "ACTIVE", "CUSTOMER", 0);
        var regular = user(UUID.randomUUID(), "asha@example.test", "ACTIVE", "CUSTOMER", 0);

        assertThat(SecurityTokens.canAuthenticate(demo, environment)).isFalse();
        environment.setActiveProfiles("dev");
        assertThat(SecurityTokens.canAuthenticate(demo, environment)).isFalse();
        environment.setProperty("gridiq.demo.enabled", "true");
        assertThat(SecurityTokens.canAuthenticate(demo, environment)).isTrue();
        assertThat(SecurityTokens.canAuthenticate(regular, environment)).isTrue();
        environment.setActiveProfiles("dev", "prod");
        assertThat(SecurityTokens.canAuthenticate(demo, environment)).isFalse();
        assertThat(SecurityTokens.canAuthenticate(regular, environment)).isTrue();
    }

    @Test
    void opaqueTokensAreUrlSafeAndDigestsAreStable() {
        assertThat(SecurityTokens.newOpaqueToken()).matches("[A-Za-z0-9_-]{43}")
                .isNotEqualTo(SecurityTokens.newOpaqueToken());
        assertThat(SecurityTokens.digest("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    private void expectActiveSession(IdentityStore.User user, UUID family) {
        loadsUser(user);
        when(states.familyActive(eq(family), any())).thenAnswer(call -> call.<BooleanSupplier>getArgument(1)
                .getAsBoolean());
        when(identities.activeFamily(user.id(), family)).thenReturn(true);
    }

    private void loadsUser(IdentityStore.User user) {
        when(states.user(eq(user.id()), any())).thenAnswer(call -> call.<Supplier<Optional<AuthStateCache.State>>>
                getArgument(1).get());
        when(identities.byId(user.id(), false)).thenReturn(Optional.of(user));
    }

    private String claims(UUID user, UUID family, Consumer<JwtClaimsSet.Builder> change) {
        Instant now = Instant.now();
        var builder = JwtClaimsSet.builder().issuer(SecurityTokens.ISSUER).audience(List.of(SecurityTokens.AUDIENCE))
                .subject(user.toString()).issuedAt(now).expiresAt(now.plusSeconds(300))
                .claim("role", "CUSTOMER").claim("sid", family.toString()).claim("sv", 0);
        change.accept(builder);
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), builder.build()))
                .getTokenValue();
    }

    private void assertRejected(String token) {
        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtValidationException.class);
    }

    private static IdentityStore.User user(UUID id, String email, String status, String role, int sessionVersion) {
        return new IdentityStore.User(id, email, "hash", "Some User", "9876543210", role, status, true, 0, null,
                sessionVersion, "SYSTEM", true);
    }
}
