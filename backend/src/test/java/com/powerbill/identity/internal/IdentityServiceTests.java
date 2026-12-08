package com.powerbill.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.spec.SecretKeySpec;

import com.powerbill.audit.AuditAction;
import com.powerbill.common.RequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.web.server.ResponseStatusException;

/** Sign-in, session refresh, registration, password and email-verification rules of the identity service. */
@ExtendWith(MockitoExtension.class)
class IdentityServiceTests {
    private static final RequestContext REQUEST = new RequestContext("identity-test", "127.0.0.1", "JUnit");
    private static final String EMAIL = "ananya@example.test";
    private static final String PASSWORD = "correct-horse-battery";

    @Mock IdentityStore store;
    @Mock AuthThrottle throttle;
    @Mock ApplicationEventPublisher events;
    MockEnvironment environment;
    IdentityService identity;

    @BeforeEach
    void setUp() {
        environment = new MockEnvironment();
        var encoder = NimbusJwtEncoder.withSecretKey(new SecretKeySpec(new byte[32], "HmacSHA256"))
                .algorithm(MacAlgorithm.HS256).build();
        identity = new IdentityService(store, new PrefixPasswordEncoder(), encoder, throttle, events, environment);
    }

    @Test
    void demoSeedingIsRefusedUnlessTheDevProfileEnablesIt() {
        assertThatThrownBy(() -> identity.seedDemoCustomer(EMAIL, PASSWORD, "Demo", "9876543210"))
                .isInstanceOf(IllegalStateException.class);
        environment.setActiveProfiles("dev");
        assertThatThrownBy(() -> identity.seedDemoCustomer(EMAIL, PASSWORD, "Demo", "9876543210"))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(store);
    }

    @Test
    void demoSeedingReturnsTheIdOfTheInsertedCustomer() {
        enableDemo();
        var inserted = new AtomicReference<UUID>();
        when(store.insert(any(), eq(EMAIL), eq(hashed(PASSWORD)), eq("Demo"), eq("9876543210"), eq("CUSTOMER"),
                eq(true))).thenAnswer(call -> {
                    inserted.set(call.getArgument(0));
                    return true;
                });
        when(store.byEmail(EMAIL, true)).thenAnswer(call -> Optional.of(customer(inserted.get(), true)));

        assertThat(identity.seedDemoCustomer(EMAIL, PASSWORD, "Demo", "9876543210")).isEqualTo(inserted.get());
    }

    @Test
    void demoSeedingFailsWhenTheEmailAlreadyBelongsToAnotherCustomer() {
        enableDemo();
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.of(customer(UUID.randomUUID(), true)));

        assertThatThrownBy(() -> identity.seedDemoCustomer(EMAIL, PASSWORD, "Demo", "9876543210"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("A demo customer email is already registered.");
    }

    @Test
    void registeringAnExistingEmailCreatesNothingAndWarnsTheOwner() {
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.of(customer(UUID.randomUUID(), true)));

        assertThat(identity.registerCustomer(" Ananya@Example.TEST ", PASSWORD, "Ananya", "9876543210", REQUEST))
                .isEmpty();

        verify(throttle).acquire("register", REQUEST, "", 3);
        verify(store, never()).insert(any(), any(), any(), any(), any(), any(), eq(false));
        assertThat(published()).anySatisfy(event -> assertThat(event).isInstanceOf(IdentityMail.Mail.class));
        assertThat(auditActions()).containsExactly("REGISTRATION_EXISTING_EMAIL");
    }

    @Test
    void registeringANewEmailInsertsAnUnverifiedCustomerAndSendsAVerificationLink() {
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.empty());
        when(store.insert(any(), eq(EMAIL), eq(hashed(PASSWORD)), eq("Ananya"), eq("9876543210"), eq("CUSTOMER"),
                eq(false))).thenReturn(true);

        Optional<UUID> id = identity.registerCustomer(EMAIL, PASSWORD, " Ananya ", "9876543210", REQUEST);

        assertThat(id).isPresent();
        verify(store).createVerification(eq(id.get()), anyString(), notNull());
        assertThat(auditActions()).containsExactly("CUSTOMER_REGISTERED");
    }

    @Test
    void registeringADemoAddressIsRejected() {
        String demo = "someone" + SecurityTokens.DEMO_DOMAIN;
        when(store.byEmail(demo, true)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> identity.registerCustomer(demo, PASSWORD, "Someone", "9876543210", REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void registrationThatLosesTheInsertRaceIsAConflict() {
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.empty());
        when(store.insert(any(), eq(EMAIL), anyString(), eq("Ananya"), eq("9876543210"), eq("CUSTOMER"), eq(false)))
                .thenReturn(false);

        assertThatThrownBy(() -> identity.registerCustomer(EMAIL, PASSWORD, "Ananya", "9876543210", REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(store, never()).createVerification(any(), any(), any());
    }

    @Test
    void staffProvisioningSaysWhenTheEmailIsTaken() {
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.of(customer(UUID.randomUUID(), true)));

        assertThatThrownBy(() -> identity.provisionCustomer(EMAIL, PASSWORD, "Ananya", "9876543210", REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void staffProvisioningCreatesAnUnverifiedCustomer() {
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.empty());
        when(store.insert(any(), eq(EMAIL), eq(hashed(PASSWORD)), eq("Ananya"), eq("9876543210"), eq("CUSTOMER"),
                eq(false))).thenReturn(true);

        UUID id = identity.provisionCustomer(EMAIL, PASSWORD, "Ananya", "9876543210", REQUEST);

        verify(store).createVerification(eq(id), anyString(), notNull());
    }

    @Test
    void signInWithAnUnknownEmailIsRejected() {
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.empty());

        assertThat(identity.login(EMAIL, PASSWORD, REQUEST)).isEmpty();
        verify(throttle).acquire("login", REQUEST, EMAIL, 5);
        assertThat(auditActions()).containsExactly("LOGIN_REJECTED");
    }

    @Test
    void disabledAndLockedAccountsCannotSignInEvenWithTheRightPassword() {
        UUID disabled = UUID.randomUUID();
        when(store.byEmail("disabled@example.test", true)).thenReturn(Optional.of(user(disabled,
                "disabled@example.test", "SUPPORT_AGENT", "DISABLED", true, 0, null)));
        UUID locked = UUID.randomUUID();
        when(store.byEmail("locked@example.test", true)).thenReturn(Optional.of(user(locked, "locked@example.test",
                "CUSTOMER", "ACTIVE", true, 5, now().plusHours(1))));

        assertThat(identity.login("disabled@example.test", PASSWORD, REQUEST)).isEmpty();
        assertThat(identity.login("locked@example.test", PASSWORD, REQUEST)).isEmpty();
        verify(store, never()).loginFailure(any(), anyInt(), any());
    }

    @Test
    void demoAccountsCannotSignInOutsideDemoMode() {
        String demo = "asha" + SecurityTokens.DEMO_DOMAIN;
        when(store.byEmail(demo, true)).thenReturn(Optional.of(user(UUID.randomUUID(), demo, "CUSTOMER", "ACTIVE",
                true, 0, null)));

        assertThat(identity.login(demo, PASSWORD, REQUEST)).isEmpty();
        verify(store, never()).loginFailure(any(), anyInt(), any());
    }

    @Test
    void theFifthWrongPasswordLocksTheAccountForAMinute() {
        UUID id = UUID.randomUUID();
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.of(user(id, EMAIL, "CUSTOMER", "ACTIVE", true, 4, null)));

        assertThat(identity.login(EMAIL, "wrong-password", REQUEST)).isEmpty();
        verify(store).loginFailure(eq(id), eq(5), notNull());
    }

    @Test
    void aWrongPasswordAfterAnExpiredLockStartsCountingAgain() {
        UUID id = UUID.randomUUID();
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.of(user(id, EMAIL, "CUSTOMER", "ACTIVE", true, 5,
                now().minusHours(1))));

        assertThat(identity.login(EMAIL, "wrong-password", REQUEST)).isEmpty();
        verify(store).loginFailure(eq(id), eq(1), isNull());
    }

    @Test
    void anUnverifiedCustomerIsToldToVerifyAndGetsAFreshLinkOncePerCooldown() {
        UUID id = UUID.randomUUID();
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.of(customer(id, false)));
        when(store.verificationSentSince(eq(id), any())).thenReturn(false, true);

        assertThatThrownBy(() -> identity.login(EMAIL, PASSWORD, REQUEST))
                .isInstanceOf(IdentityService.EmailNotVerified.class);
        assertThatThrownBy(() -> identity.login(EMAIL, PASSWORD, REQUEST))
                .isInstanceOf(IdentityService.EmailNotVerified.class);

        verify(store).createVerification(eq(id), anyString(), notNull());
    }

    @Test
    void staffSignInWithoutAVerifiedEmailStartsASession() {
        UUID id = UUID.randomUUID();
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.of(user(id, EMAIL, "BILLING_OFFICER", "ACTIVE", false,
                2, null)));

        var session = identity.login(EMAIL, PASSWORD, REQUEST).orElseThrow();

        assertThat(session.accessToken()).isNotBlank();
        assertThat(session.refreshToken()).matches("[A-Za-z0-9_-]{43}");
        assertThat(session.user().role()).isEqualTo("BILLING_OFFICER");
        verify(store).loginFailure(id, 0, null);
        verify(store).insertRefresh(any(), eq(id), any(), anyString(), any(), eq("JUnit"), eq("127.0.0.1"));
        assertThat(auditActions()).containsExactly("LOGIN_SUCCEEDED");
    }

    @Test
    void refreshIgnoresMissingMalformedAndUnknownTokens() {
        String unknown = SecurityTokens.newOpaqueToken();
        when(store.refresh(SecurityTokens.digest(unknown))).thenReturn(Optional.empty());

        assertThat(identity.refresh(null, REQUEST)).isEmpty();
        assertThat(identity.refresh("too-short", REQUEST)).isEmpty();
        assertThat(identity.refresh(unknown, REQUEST)).isEmpty();
        verify(store, never()).byId(any(), eq(true));
    }

    @Test
    void refreshRefusesDisabledUsersUnverifiedCustomersAndExpiredFamilies() {
        UUID disabled = UUID.randomUUID();
        String disabledToken = refreshToken(user(disabled, EMAIL, "SUPPORT_AGENT", "DISABLED", true, 0, null),
                now().plusDays(1), null, null);
        UUID unverified = UUID.randomUUID();
        String unverifiedToken = refreshToken(customer(unverified, false), now().plusDays(1), null, null);
        String expiredToken = refreshToken(customer(UUID.randomUUID(), true), now().minusMinutes(5), null, null);

        assertThat(identity.refresh(disabledToken, REQUEST)).isEmpty();
        assertThat(identity.refresh(unverifiedToken, REQUEST)).isEmpty();
        assertThat(identity.refresh(expiredToken, REQUEST)).isEmpty();
        verify(store, never()).replaceRefresh(any(), any());
        verify(store, never()).revokeFamily(any());
    }

    @Test
    void reusingARotatedRefreshTokenRevokesTheWholeFamily() {
        var user = customer(UUID.randomUUID(), true);
        UUID family = UUID.randomUUID();
        String token = refreshToken(user, family, now().plusDays(1), now().minusMinutes(1), UUID.randomUUID());

        assertThat(identity.refresh(token, REQUEST)).isEmpty();

        verify(store).revokeFamily(family);
        assertThat(published()).contains(new SessionRevocations.FamilyRevoked(family));
        assertThat(auditActions()).containsExactly("REFRESH_REUSE_REVOKED");
    }

    @Test
    void aRevokedButNeverRotatedTokenIsRefusedWithoutRevokingTheFamily() {
        String token = refreshToken(customer(UUID.randomUUID(), true), now().plusDays(1), now().minusMinutes(1),
                null);

        assertThat(identity.refresh(token, REQUEST)).isEmpty();
        verify(store, never()).revokeFamily(any());
    }

    @Test
    void aValidRefreshRotatesTheTokenWithinTheSameFamily() {
        var user = user(UUID.randomUUID(), "officer@example.test", "BILLING_OFFICER", "ACTIVE", false, 0, null);
        UUID family = UUID.randomUUID();
        OffsetDateTime familyExpiry = now().plusDays(3);
        var old = new IdentityStore.Refresh(UUID.randomUUID(), user.id(), family, familyExpiry, null, null);
        String token = SecurityTokens.newOpaqueToken();
        when(store.refresh(SecurityTokens.digest(token))).thenReturn(Optional.of(old));
        when(store.byId(user.id(), true)).thenReturn(Optional.of(user));

        var session = identity.refresh(token, REQUEST).orElseThrow();

        assertThat(session.expiresAt()).isEqualTo(familyExpiry);
        assertThat(session.refreshToken()).isNotEqualTo(token);
        verify(store).insertRefresh(any(), eq(user.id()), eq(family), anyString(), eq(familyExpiry), any(), any());
        verify(store).replaceRefresh(eq(old.id()), any());
        assertThat(auditActions()).containsExactly("SESSION_REFRESHED");
    }

    @Test
    void logoutRevokesOnlyAKnownWellFormedToken() {
        String unknown = SecurityTokens.newOpaqueToken();
        when(store.refresh(SecurityTokens.digest(unknown))).thenReturn(Optional.empty());
        var user = customer(UUID.randomUUID(), true);
        UUID family = UUID.randomUUID();
        String known = SecurityTokens.newOpaqueToken();
        when(store.refresh(SecurityTokens.digest(known))).thenReturn(Optional.of(
                new IdentityStore.Refresh(UUID.randomUUID(), user.id(), family, now().plusDays(1), null, null)));
        when(store.byId(user.id(), true)).thenReturn(Optional.of(user));

        identity.logout(null, REQUEST);
        identity.logout("not a token", REQUEST);
        identity.logout(unknown, REQUEST);
        identity.logout(known, REQUEST);

        verify(store).revokeFamily(family);
        assertThat(auditActions()).containsExactly("SESSION_LOGGED_OUT");
    }

    @Test
    void forgotPasswordEmailsAResetLinkOnlyToAccountsThatCanSignIn() {
        UUID active = UUID.randomUUID();
        when(store.byEmail(EMAIL, true)).thenReturn(Optional.of(customer(active, true)));
        when(store.byEmail("disabled@example.test", true)).thenReturn(Optional.of(user(UUID.randomUUID(),
                "disabled@example.test", "CUSTOMER", "DISABLED", true, 0, null)));

        identity.forgotPassword(" Ananya@Example.test ", REQUEST);
        identity.forgotPassword("disabled@example.test", REQUEST);

        verify(store).createReset(eq(active), anyString(), notNull());
        assertThat(auditActions()).containsExactly("PASSWORD_RESET_REQUESTED");
    }

    @Test
    void aResetLinkIsInvalidWhenUnknownForADisabledAccountOrAlreadyUsed() {
        when(store.resetUser(SecurityTokens.digest("unknown"))).thenReturn(Optional.empty());
        UUID disabled = UUID.randomUUID();
        when(store.resetUser(SecurityTokens.digest("disabled"))).thenReturn(Optional.of(disabled));
        when(store.byId(disabled, true)).thenReturn(Optional.of(user(disabled, EMAIL, "CUSTOMER", "DISABLED", true, 0,
                null)));
        UUID used = UUID.randomUUID();
        when(store.resetUser(SecurityTokens.digest("used"))).thenReturn(Optional.of(used));
        when(store.byId(used, true)).thenReturn(Optional.of(customer(used, true)));
        when(store.takeReset(SecurityTokens.digest("used"))).thenReturn(false);

        for (String token : List.of("unknown", "disabled", "used")) {
            assertThatThrownBy(() -> identity.resetPassword(token, "new-password-123", REQUEST))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            error -> assertThat(error.getReason()).isEqualTo("This link is invalid or expired."));
        }
        verify(store, never()).changePassword(any(), any());
    }

    @Test
    void aValidResetChangesThePasswordAndVerifiesTheEmail() {
        UUID id = UUID.randomUUID();
        when(store.resetUser(SecurityTokens.digest("fresh"))).thenReturn(Optional.of(id));
        when(store.byId(id, true)).thenReturn(Optional.of(customer(id, false)));
        when(store.takeReset(SecurityTokens.digest("fresh"))).thenReturn(true);

        identity.resetPassword("fresh", "new-password-123", REQUEST);

        verify(store).changePassword(id, hashed("new-password-123"));
        verify(store).markVerified(id);
        assertThat(auditActions()).containsExactly("PASSWORD_RESET");
    }

    @Test
    void emailVerificationNeedsAKnownLinkAndTheAccountPassword() {
        when(store.verificationUser(SecurityTokens.digest("unknown"))).thenReturn(Optional.empty());
        UUID id = UUID.randomUUID();
        when(store.verificationUser(SecurityTokens.digest("link"))).thenReturn(Optional.of(id));
        when(store.byId(id, true)).thenReturn(Optional.of(customer(id, false)));

        assertThatThrownBy(() -> identity.verifyEmail("unknown", PASSWORD, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> identity.verifyEmail("link", "someone-elses-password", REQUEST))
                .isInstanceOf(IdentityService.VerificationPasswordMismatch.class);
        assertThat(auditActions()).containsExactly("EMAIL_VERIFICATION_REJECTED");
        verify(store, never()).markVerified(any());
    }

    @Test
    void anAlreadyUsedVerificationLinkIsInvalid() {
        UUID id = UUID.randomUUID();
        when(store.verificationUser(SecurityTokens.digest("used"))).thenReturn(Optional.of(id));
        when(store.byId(id, true)).thenReturn(Optional.of(customer(id, false)));
        when(store.verifyEmail(SecurityTokens.digest("used"))).thenReturn(Optional.empty());

        assertThatThrownBy(() -> identity.verifyEmail("used", PASSWORD, REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getReason()).isEqualTo("This link is invalid or expired."));
        verify(store, never()).markVerified(any());
    }

    @Test
    void aValidVerificationMarksTheEmailVerified() {
        UUID id = UUID.randomUUID();
        when(store.verificationUser(SecurityTokens.digest("link"))).thenReturn(Optional.of(id));
        when(store.byId(id, true)).thenReturn(Optional.of(customer(id, false)));
        when(store.verifyEmail(SecurityTokens.digest("link"))).thenReturn(Optional.of(id));

        identity.verifyEmail("link", PASSWORD, REQUEST);

        verify(store).markVerified(id);
        assertThat(auditActions()).containsExactly("EMAIL_VERIFIED");
    }

    @Test
    void changingThePasswordNeedsTheCurrentOne() {
        UUID id = UUID.randomUUID();
        when(store.byId(id, true)).thenReturn(Optional.of(customer(id, true)));

        assertThatThrownBy(() -> identity.changePassword(id, "not-the-password", "new-password-123", REQUEST))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getReason()).isEqualTo("Current password is incorrect."));
        identity.changePassword(id, PASSWORD, "new-password-123", REQUEST);

        verify(store).changePassword(id, hashed("new-password-123"));
        assertThat(auditActions()).containsExactly("PASSWORD_CHANGED");
    }

    @Test
    void savingPreferencesReturnsTheUpdatedProfile() {
        UUID id = UUID.randomUUID();
        var user = customer(id, true);
        when(store.byId(id, true)).thenReturn(Optional.of(user));
        when(store.byId(id, false)).thenReturn(Optional.of(user));

        var profile = identity.preferences(id, "DARK", false, REQUEST);

        verify(store).preferences(id, "DARK", false);
        assertThat(profile.email()).isEqualTo(EMAIL);
        assertThat(auditActions()).containsExactly("PREFERENCES_UPDATED");
    }

    private void enableDemo() {
        environment.setActiveProfiles("dev");
        environment.setProperty("gridiq.demo.enabled", "true");
    }

    private String refreshToken(IdentityStore.User user, OffsetDateTime expires, OffsetDateTime revoked,
            UUID replacedBy) {
        return refreshToken(user, UUID.randomUUID(), expires, revoked, replacedBy);
    }

    private String refreshToken(IdentityStore.User user, UUID family, OffsetDateTime expires,
            OffsetDateTime revoked, UUID replacedBy) {
        String token = SecurityTokens.newOpaqueToken();
        when(store.refresh(SecurityTokens.digest(token))).thenReturn(Optional.of(
                new IdentityStore.Refresh(UUID.randomUUID(), user.id(), family, expires, revoked, replacedBy)));
        when(store.byId(user.id(), true)).thenReturn(Optional.of(user));
        return token;
    }

    private List<Object> published() {
        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(events, atLeastOnce()).publishEvent(event.capture());
        return event.getAllValues();
    }

    private List<String> auditActions() {
        return published().stream().filter(AuditAction.class::isInstance).map(AuditAction.class::cast)
                .map(AuditAction::action).toList();
    }

    private static IdentityStore.User customer(UUID id, boolean verified) {
        return user(id, EMAIL, "CUSTOMER", "ACTIVE", verified, 0, null);
    }

    private static IdentityStore.User user(UUID id, String email, String role, String status, boolean verified,
            int failures, OffsetDateTime lockedUntil) {
        return new IdentityStore.User(id, email, hashed(PASSWORD), "Ananya Kulkarni", "9876543210", role, status,
                verified, failures, lockedUntil, 0, "SYSTEM", true);
    }

    private static String hashed(String raw) {
        return "hashed:" + raw;
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    /** A readable stand-in for Argon2, so the tests can say which password matches which hash. */
    private static final class PrefixPasswordEncoder implements PasswordEncoder {
        @Override
        public String encode(CharSequence raw) {
            return hashed(raw.toString());
        }

        @Override
        public boolean matches(CharSequence raw, String encoded) {
            return hashed(raw.toString()).equals(encoded);
        }
    }
}
