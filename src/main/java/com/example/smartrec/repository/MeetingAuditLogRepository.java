package com.example.smartrec.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.example.smartrec.entity.MeetingAuditLog;

public interface MeetingAuditLogRepository extends JpaRepository<MeetingAuditLog, UUID> {

    /** Lấy thay đổi review gần nhất đã lưu để chọn đúng phiên bản dữ liệu. */
    Optional<MeetingAuditLog> findFirstByMeetingIdAndEventTypeAndJobIdIsNotNullOrderByCreatedAtDesc(
            UUID meetingId, String eventType);

    /** Latest snapshot marker for a meeting, excluding ordinary field-diff audit rows. */
    Optional<MeetingAuditLog> findFirstByMeetingIdAndEventTypeAndEntityTypeAndFieldNameAndJobIdIsNotNullOrderByCreatedAtDescIdDesc(
            UUID meetingId, String eventType, String entityType, String fieldName);

    /** Latest snapshot marker for one exact meeting/job pair. */
    Optional<MeetingAuditLog> findFirstByMeetingIdAndJobIdAndEventTypeAndEntityTypeAndFieldNameOrderByCreatedAtDescIdDesc(
            UUID meetingId, UUID jobId, String eventType, String entityType, String fieldName);

    /** Lấy các field change thuộc chính xác Meeting và Processing Job đã review. */
    List<MeetingAuditLog> findByMeetingIdAndJobIdAndEventTypeOrderByCreatedAtDesc(
            UUID meetingId, UUID jobId, String eventType);

    List<MeetingAuditLog> findByMeetingIdAndJobIdAndEventTypeOrderByCreatedAtDescIdDesc(
            UUID meetingId, UUID jobId, String eventType);

    List<MeetingAuditLog> findByMeetingIdOrderByCreatedAtDescIdDesc(UUID meetingId);
}
