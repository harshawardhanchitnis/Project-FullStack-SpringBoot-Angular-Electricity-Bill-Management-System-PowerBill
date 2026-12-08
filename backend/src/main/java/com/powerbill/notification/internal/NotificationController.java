package com.powerbill.notification.internal;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1/notifications")
class NotificationController {
    private final NotificationInbox inbox;
    private final NotificationStream stream;

    NotificationController(NotificationInbox inbox, NotificationStream stream) {
        this.inbox = inbox;
        this.stream = stream;
    }

    @GetMapping
    NotificationInbox.Inbox list(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "false") boolean unreadOnly, @RequestParam(defaultValue = "30") int limit) {
        return inbox.inbox(user(jwt), unreadOnly, Math.min(Math.max(limit, 1), 100));
    }

    @PatchMapping("/{id}/read")
    Map<String, Integer> read(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        int unread = inbox.markRead(user(jwt), id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Notification was not found."));
        return Map.of("unread", unread);
    }

    @PatchMapping("/read-all")
    Map<String, Integer> readAll(@AuthenticationPrincipal Jwt jwt) {
        inbox.markAllRead(user(jwt));
        return Map.of("unread", 0);
    }

    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> stream(@AuthenticationPrincipal Jwt jwt) {
        UUID user = user(jwt);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no")
                .body(stream.open(user, inbox.unread(user)));
    }

    private static UUID user(Jwt jwt) {
        return UUID.fromString(jwt.getSubject());
    }
}
