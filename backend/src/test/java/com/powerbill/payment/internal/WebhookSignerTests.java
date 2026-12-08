package com.powerbill.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Webhook signing: the secret rules at startup, the signature format, and every way verification can refuse. */
class WebhookSignerTests {
    private static final String SECRET = "unit-test-webhook-signing-value-0123456789";
    private static final Instant NOW = Instant.parse("2026-06-20T05:00:00Z");
    private static final String BODY = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\"}";

    private final WebhookSigner signer = new WebhookSigner(SECRET, environment());

    @Test
    void aSignatureMadeNowVerifiesForTheSameBody() {
        String header = signer.sign(BODY, NOW);

        assertThat(header).matches("t=" + NOW.getEpochSecond() + ",v1=[0-9a-f]{64}");
        assertThat(signer.verify(BODY, header, NOW)).isTrue();
    }

    @Test
    void aChangedBodyOrAnotherSecretFailsVerification() {
        String header = signer.sign(BODY, NOW);
        var other = new WebhookSigner("another-unit-test-signing-value-9876543210", environment());

        assertThat(signer.verify(BODY + " ", header, NOW)).isFalse();
        assertThat(other.verify(BODY, header, NOW)).isFalse();
    }

    @Test
    void timestampsWithinFiveMinutesEitherWayAreAccepted() {
        String header = signer.sign(BODY, NOW);

        assertThat(signer.verify(BODY, header, NOW.plus(WebhookSigner.TOLERANCE))).isTrue();
        assertThat(signer.verify(BODY, header, NOW.minus(WebhookSigner.TOLERANCE))).isTrue();
    }

    @Test
    void staleOrFutureTimestampsAreRefusedToStopReplays() {
        String header = signer.sign(BODY, NOW);

        assertThat(signer.verify(BODY, header, NOW.plus(WebhookSigner.TOLERANCE).plusSeconds(1))).isFalse();
        assertThat(signer.verify(BODY, header, NOW.minus(Duration.ofHours(1)))).isFalse();
    }

    @Test
    void aMissingOrOversizedHeaderIsRefused() {
        assertThat(signer.verify(BODY, null, NOW)).isFalse();
        assertThat(signer.verify(BODY, "t=1,v1=" + "a".repeat(200), NOW)).isFalse();
    }

    @Test
    void malformedHeaderPartsAreRefused() {
        String digest = signer.sign(BODY, NOW).substring(signer.sign(BODY, NOW).indexOf("v1="));

        assertThat(signer.verify(BODY, "t" + NOW.getEpochSecond() + "," + digest, NOW)).isFalse();
        assertThat(signer.verify(BODY, "t=soon," + digest, NOW)).isFalse();
        assertThat(signer.verify(BODY, "t=" + NOW.getEpochSecond() + ",v1=not-hex", NOW)).isFalse();
        assertThat(signer.verify(BODY, "t=" + NOW.getEpochSecond() + ",v1=abc", NOW)).isFalse();
    }

    @Test
    void bothTheTimestampAndTheDigestAreRequired() {
        String header = signer.sign(BODY, NOW);
        String timestamp = header.substring(0, header.indexOf(','));
        String digest = header.substring(header.indexOf(',') + 1);

        assertThat(signer.verify(BODY, timestamp, NOW)).isFalse();
        assertThat(signer.verify(BODY, digest, NOW)).isFalse();
    }

    @Test
    void unknownSchemesInTheHeaderAreIgnored() {
        String header = signer.sign(BODY, NOW);
        String timestamp = header.substring(0, header.indexOf(','));
        String digest = header.substring(header.indexOf(',') + 1);

        assertThat(signer.verify(BODY, timestamp + ", v0=deadbeef , " + digest, NOW)).isTrue();
    }

    @Test
    void sha256MatchesTheStandardTestVector() {
        assertThat(WebhookSigner.sha256("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void aBlankSecretGetsAPerProcessSecretInDevelopmentAndTests() {
        var dev = new WebhookSigner("", environment("dev"));
        var test = new WebhookSigner("  ", environment("test"));

        assertThat(dev.verify(BODY, dev.sign(BODY, NOW), NOW)).isTrue();
        assertThat(test.verify(BODY, dev.sign(BODY, NOW), NOW)).isFalse();
    }

    @Test
    void aBlankSecretIsRefusedOutsideDevelopmentAndTests() {
        assertThatThrownBy(() -> new WebhookSigner("", environment()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Set PAYMENT_WEBHOOK_SECRET to at least 32 characters.");
        assertThatThrownBy(() -> new WebhookSigner("", environment("dev", "prod")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aShortSecretIsRefused() {
        assertThatThrownBy(() -> new WebhookSigner("x".repeat(31), environment("dev")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("PAYMENT_WEBHOOK_SECRET must contain at least 32 characters.");
    }

    private static MockEnvironment environment(String... profiles) {
        var environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return environment;
    }
}
