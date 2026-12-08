package com.powerbill.notification.internal;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A notification as the inbox endpoint, the SSE stream and the Redis fan-out send it. */
record NotificationView(UUID id, String category, String title, String message, String link, boolean isRead,
        OffsetDateTime createdAt) {}
