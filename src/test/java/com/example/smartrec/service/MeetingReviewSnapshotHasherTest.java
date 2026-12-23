package com.example.smartrec.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.example.smartrec.service.impl.MeetingReviewSnapshotHasher;
import com.example.smartrec.service.impl.MeetingReviewSnapshotHasher.ActionItemValue;

class MeetingReviewSnapshotHasherTest {
    @Test
    void hashIsIndependentOfActionItemOrder() {
        ActionItemValue first = item(new UUID(0, 1), "First", "INCLUDED");
        ActionItemValue second = item(new UUID(0, 2), "Second", "EXCLUDED");
        UUID summaryId = UUID.randomUUID();

        String forward = MeetingReviewSnapshotHasher.sha256(summaryId, "Summary", List.of(first, second));
        String reverse = MeetingReviewSnapshotHasher.sha256(summaryId, "Summary", List.of(second, first));

        assertThat(forward).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(forward).isEqualTo(reverse);
    }

    @Test
    void hashNormalizesNullAndEmptyTextAndDisposition() {
        UUID summaryId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        ActionItemValue nullValues = new ActionItemValue(itemId, "Task", null, null, null, "OPEN", null);
        ActionItemValue emptyValues = new ActionItemValue(itemId, "Task", "", null, "", "OPEN", "INCLUDED");

        String nullHash = MeetingReviewSnapshotHasher.sha256(summaryId, null, List.of(nullValues));
        String emptyHash = MeetingReviewSnapshotHasher.sha256(summaryId, "", List.of(emptyValues));

        assertThat(nullHash).isEqualTo(emptyHash);
    }

    @Test
    void hashIncludesReviewDisposition() {
        UUID summaryId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        ActionItemValue included = item(itemId, "Task", "INCLUDED");
        ActionItemValue excluded = item(itemId, "Task", "EXCLUDED");

        String includedHash = MeetingReviewSnapshotHasher.sha256(summaryId, "Summary", List.of(included));
        String excludedHash = MeetingReviewSnapshotHasher.sha256(summaryId, "Summary", List.of(excluded));

        assertThat(includedHash).isNotEqualTo(excludedHash);
    }

    private static ActionItemValue item(UUID id, String title, String disposition) {
        return new ActionItemValue(id, title, "Owner", Instant.parse("2026-12-01T00:00:00Z"),
                "Friday", "OPEN", disposition);
    }
}
