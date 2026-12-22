package com.example.smartrec.service.impl;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import com.example.smartrec.entity.ActionItem;

/** Builds a deterministic hash for the Summary and complete Action Item snapshot used by export. */
public final class MeetingReviewSnapshotHasher {
    private static final String SNAPSHOT_VERSION = "smartrec-review-snapshot-v1";
    private static final String INCLUDED = "INCLUDED";
    private static final String EXCLUDED = "EXCLUDED";

    private MeetingReviewSnapshotHasher() {}

    public static String sha256(UUID summaryId, String executiveSummary, Collection<ActionItemValue> actionItems) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            update(digest, SNAPSHOT_VERSION);
            update(digest, string(summaryId));
            update(digest, executiveSummary);

            List<ActionItemValue> sorted = actionItems.stream()
                    .sorted(Comparator.comparing(ActionItemValue::id))
                    .toList();
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(sorted.size()).array());
            for (ActionItemValue item : sorted) {
                update(digest, string(item.id()));
                update(digest, item.title());
                update(digest, item.assigneeName());
                update(digest, string(item.dueDate()));
                update(digest, item.deadlineRaw());
                update(digest, item.status());
                update(digest, normalizedDisposition(item.reviewDisposition()));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }

    static String normalizedDisposition(String value) {
        return EXCLUDED.equals(value) ? EXCLUDED : INCLUDED;
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = (value == null || value.isEmpty() ? "" : value).getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static String string(Object value) {
        return value == null ? null : value.toString();
    }

    public record ActionItemValue(UUID id, String title, String assigneeName, Instant dueDate,
            String deadlineRaw, String status, String reviewDisposition) {
        public static ActionItemValue from(ActionItem item, String reviewDisposition) {
            return new ActionItemValue(item.getId(), item.getTaskName(), item.getAssigneeName(),
                    item.getDueDate(), item.getDeadlineRaw(), item.getStatus(),
                    normalizedDisposition(reviewDisposition));
        }
    }
}
