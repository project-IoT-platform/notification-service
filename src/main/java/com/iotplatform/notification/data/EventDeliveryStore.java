package com.iotplatform.notification.data;

import com.iotplatform.notification.model.Notification;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Core owns the lease, completion and atomic event buffer write. */
public interface EventDeliveryStore {
    enum State { ACQUIRED, COMPLETED, BUSY }
    enum Outcome { DELIVERED, BUFFERED, SKIPPED }
    record Claim(State state, UUID token, Instant leaseUntil) {}
    record ResetMail(String email, String resetLink, Instant expiresAt) {
        @Override
        public String toString() {
            return "ResetMail[redacted]";
        }
    }

    Claim claim(UUID event, String channel);

    void complete(UUID event, String channel, UUID token, Outcome outcome);

    void release(UUID event, String channel, UUID token);

    void buffer(UUID event, String channel, UUID token, Notification notification);
    Optional<ResetMail> passwordReset(UUID requestId);

    void erasePasswordReset(UUID requestId);
}
