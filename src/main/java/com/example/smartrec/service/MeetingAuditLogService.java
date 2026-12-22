package com.example.smartrec.service;

import java.util.Set;
import java.util.List;
import java.util.UUID;

import com.example.smartrec.model.dto.MeetingReviewHistoryEntry;

public interface MeetingAuditLogService {
    /**
     * Ghi field diff và marker SHA-256 cho snapshot Review-Save trong cùng transaction.
     * Callback thực hiện thao tác lưu, để thay đổi Review, diff và marker cùng commit
     * hoặc cùng rollback.
     *
     * @param meetingId cuộc họp đang được chỉnh sửa
     * @param jobId job chứa kết quả AI cần review
     * @param actionItemIds các ActionItem hiện có được phép chỉnh sửa
     * @param saveReview thao tác backend dùng để lưu Review
     */
    default void auditReviewSave(UUID meetingId, UUID jobId, Set<UUID> actionItemIds, Runnable saveReview) {
        auditReviewSave(meetingId, jobId, actionItemIds, Set.of(), Set.of(), Set.of(), saveReview);
    }

    /**
     * Saves field diffs and the snapshot marker in the Review-Save transaction.
     *
     * @param meetingId cuộc họp đang được chỉnh sửa
     * @param jobId job chứa kết quả AI cần review
     * @param actionItemIds các ActionItem hiện có được phép chỉnh sửa
     * @param transcriptIds các Transcript hiện có được phép hiệu chỉnh
     * @param createdActionItemIds set callback điền bằng ID thực tế của ActionItem mới đã lưu
     * @param removedActionItemIds các ActionItem hiện có sẽ được đánh dấu loại khỏi snapshot
     * @param saveReview thao tác backend dùng để lưu Review
     */
    void auditReviewSave(
            UUID meetingId,
            UUID jobId,
            Set<UUID> actionItemIds,
            Set<UUID> transcriptIds,
            Set<UUID> createdActionItemIds,
            Set<UUID> removedActionItemIds,
            Runnable saveReview);

    /** Records a speaker rename using the authenticated actor and existing audit table. */
    void auditSpeakerRename(
            UUID meetingId, UUID jobId, UUID speakerId, String oldName, String newName);

    /** Reads only review and speaker-rename events after Meeting ownership is verified. */
    List<MeetingReviewHistoryEntry> getReviewHistory(UUID meetingId);
}
