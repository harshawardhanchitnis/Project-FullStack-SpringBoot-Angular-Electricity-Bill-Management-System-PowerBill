package com.powerbill.billing.internal;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Opaque positions in the operations bill list. A cursor carries the last row's sort key and is signed together
 * with the filters it was made for, so an edited cursor, or one reused with other filters, is rejected rather than
 * silently returning a different slice. The key is derived from the token signing key, so cursors survive restarts
 * and work across instances.
 */
@Component
class BillCursors {

    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final int TAG_BYTES = 16;

    private final SecretKeySpec key;

    BillCursors(@Qualifier("gridiqSigningKey") SecretKey signingKey) {
        this.key = new SecretKeySpec(hmac(signingKey.getEncoded(), "gridiq-bill-cursor-v1"), "HmacSHA256");
    }

    /** Where the previous page ended, in the list order: billing period, then issue time, then id, all descending. */
    record Position(int year, int month, Instant issuedAt, UUID id) {}

    String encode(Position position, String filters) {
        String payload = position.year() + ":" + position.month() + ":" + position.issuedAt().getEpochSecond() + ":"
                + position.issuedAt().getNano() + ":" + position.id();
        return ENCODER.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "."
                + ENCODER.encodeToString(tag(payload, filters));
    }

    Position decode(String cursor, String filters) {
        try {
            int dot = cursor.indexOf('.');
            if (cursor.length() > 200 || dot < 1) {
                throw invalid();
            }
            String payload = new String(DECODER.decode(cursor.substring(0, dot)), StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(tag(payload, filters), DECODER.decode(cursor.substring(dot + 1)))) {
                throw invalid();
            }
            String[] parts = payload.split(":", -1);
            if (parts.length != 5) {
                throw invalid();
            }
            return new Position(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                    Instant.ofEpochSecond(Long.parseLong(parts[2]), Integer.parseInt(parts[3])), UUID.fromString(parts[4]));
        } catch (IllegalArgumentException | java.time.DateTimeException error) {
            throw invalid();
        }
    }

    private byte[] tag(String payload, String filters) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return Arrays.copyOf(mac.doFinal((payload + "\n" + filters).getBytes(StandardCharsets.UTF_8)), TAG_BYTES);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", error);
        }
    }

    private static byte[] hmac(byte[] key, String label) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(label.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", error);
        }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "The page cursor is not valid for these filters. Start again from the first page.");
    }
}
