package com.example.smartrec.service.impl;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import jakarta.persistence.EntityManager;

import com.example.smartrec.entity.ActionItem;
import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.MeetingAuditLog;
import com.example.smartrec.entity.Summary;
import com.example.smartrec.entity.Transcript;
import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.exception.ResourceNotFoundException;
import com.example.smartrec.model.dto.MeetingReviewHistoryEntry;
import com.example.smartrec.repository.ActionItemRepository;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.MeetingAuditLogRepository;
import com.example.smartrec.repository.SummaryRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.MeetingAuditLogService;
import com.example.smartrec.service.MeetingService;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MeetingAuditLogServiceImpl implements MeetingAuditLogService {
    private static final String REVIEW_SAVE = "HUMAN_REVIEW_SAVE";
    private static final String REVIEW_SNAPSHOT = "REVIEW_SNAPSHOT";
    private static final String SNAPSHOT_HASH_FIELD = "sha256";
    private static final String SPEAKER_RENAME = "HUMAN_SPEAKER_RENAME";
    private static final String INCLUDED = "INCLUDED";
    private static final String EXCLUDED = "EXCLUDED";

    private final MeetingService meetingService;
    private final UserRepository userRepository;
    private final JobRepository jobRepository;
    private final SummaryRepository summaryRepository;
    private final ActionItemRepository actionItemRepository;
    private final MeetingAuditLogRepository auditRepository;
    private final EntityManager entityManager;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void auditReviewSave(
            UUID meetingId,
            UUID jobId,
            Set<UUID> actionItemIds,
            Set<UUID> transcriptIds,
            Set<UUID> createdActionItemIds,
            Set<UUID> removedActionItemIds,
            Runnable saveReview) {
        if (meetingId == null || jobId == null || actionItemIds == null || transcriptIds == null
                || createdActionItemIds == null || removedActionItemIds == null || saveReview == null
                || actionItemIds.stream().anyMatch(Objects::isNull)
                || transcriptIds.stream().anyMatch(Objects::isNull)
                || createdActionItemIds.stream().anyMatch(Objects::isNull)
                || removedActionItemIds.stream().anyMatch(Objects::isNull)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Dữ liệu không hợp lệ");
        }
        // Fail before repository access if this method is called outside the transaction proxy.
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("Review audit requires an existing transaction");
        }
        // Audit must participate in the write transaction so review data and audit roll back together.
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Review audit requires a write transaction");
        }
        Set<UUID> updatedIds = Set.copyOf(actionItemIds);
        Set<UUID> transcriptIdSet = Set.copyOf(transcriptIds);
        Set<UUID> declaredCreatedIds = Set.copyOf(createdActionItemIds);
        Set<UUID> removedIds = Set.copyOf(removedActionItemIds);
        if (!java.util.Collections.disjoint(updatedIds, removedIds)
                || !java.util.Collections.disjoint(declaredCreatedIds, updatedIds)
                || !java.util.Collections.disjoint(declaredCreatedIds, removedIds)) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    "Không thể cập nhật, tạo và loại bỏ cùng một Action Item trong một request");
        }

        // Lấy actor từ Security Context, không nhận danh tính người dùng từ request.
        UUID actorId = currentActorId();

        // Kiểm tra quyền với Meeting trước khi đọc Summary hoặc ActionItem.
        meetingService.getMeeting(meetingId);

        // Dùng khóa của AIResultService và xác minh job thuộc đúng Meeting.
        Job job = jobRepository.findByIdForUpdate(jobId)
                .filter(candidate -> meetingId.equals(candidate.getMeetingId()))
                .orElseThrow(() -> new ResourceNotFoundException("MEETING_JOB_NOT_FOUND",
                        "Không tìm thấy Job thuộc cuộc họp"));

        // Lưu snapshot bất biến trước callback vì repository trả lại entity đang được JPA quản lý.
        SummarySnapshot summaryBefore = SummarySnapshot.from(loadSummary(meetingId, jobId));
        Map<UUID, ActionItemSnapshot> itemsBefore = loadAllActionItems(meetingId, jobId, false);
        if (!itemsBefore.keySet().containsAll(updatedIds) || !itemsBefore.keySet().containsAll(removedIds)
                || itemsBefore.keySet().stream().anyMatch(declaredCreatedIds::contains)) {
            throw scopeMismatch();
        }
        Map<UUID, String> currentDispositions = latestDispositions(meetingId, jobId);
        Map<UUID, String> currentTranscriptTexts = loadTranscripts(meetingId, jobId, transcriptIdSet, false);

        // Chỉ chạy thao tác lưu sau khi actor, quyền và phạm vi dữ liệu đã được xác minh.
        saveReview.run();

        // New Action Items receive generated IDs during persistence, so read the callback's saved IDs now.
        if (createdActionItemIds.stream().anyMatch(Objects::isNull)) {
            throw scopeMismatch();
        }
        Set<UUID> createdIds = Set.copyOf(createdActionItemIds);
        if (!java.util.Collections.disjoint(createdIds, updatedIds)
                || !java.util.Collections.disjoint(createdIds, removedIds)
                || itemsBefore.keySet().stream().anyMatch(createdIds::contains)) {
            throw scopeMismatch();
        }

        // Flush và refresh để so sánh với giá trị PostgreSQL thực sự lưu, kể cả độ chính xác timestamp.
        auditRepository.flush();
        Summary savedSummary = loadSummary(meetingId, jobId);
        entityManager.refresh(savedSummary);
        SummarySnapshot summaryAfter = SummarySnapshot.from(savedSummary);
        Map<UUID, ActionItemSnapshot> itemsAfter = loadAllActionItems(meetingId, jobId, true);
        if (!itemsAfter.keySet().containsAll(createdIds)
                || !itemsAfter.keySet().containsAll(itemsBefore.keySet())) {
            throw scopeMismatch();
        }
        Map<UUID, String> transcriptTextsAfter = loadTranscripts(meetingId, jobId, transcriptIdSet, true);
        if (!summaryBefore.id().equals(summaryAfter.id())) {
            throw scopeMismatch();
        }

        // Giữ field diff chỉ cho giá trị thực sự thay đổi.
        List<MeetingAuditLog> changes = new ArrayList<>();
        addChange(changes, job, actorId, "SUMMARY", summaryBefore.id(),
                "executiveSummary", summaryBefore.executiveSummary(), summaryAfter.executiveSummary());
        itemsBefore.forEach((id, before) -> {
            ActionItemSnapshot after = itemsAfter.get(id);
            String previousDisposition = currentDispositions.getOrDefault(id, INCLUDED);
            if (removedIds.contains(id)) {
                if (!EXCLUDED.equals(previousDisposition)) {
                    addChange(changes, job, actorId, "ACTION_ITEM", id, "reviewDisposition",
                            previousDisposition, EXCLUDED);
                }
                return;
            }
            if (EXCLUDED.equals(previousDisposition) && updatedIds.contains(id)) {
                addChange(changes, job, actorId, "ACTION_ITEM", id, "reviewDisposition", EXCLUDED, INCLUDED);
            }
            addChange(changes, job, actorId, "ACTION_ITEM", id, "title", before.title(), after.title());
            addChange(changes, job, actorId, "ACTION_ITEM", id, "assigneeName",
                    before.assigneeName(), after.assigneeName());
            addChange(changes, job, actorId, "ACTION_ITEM", id, "dueDate", before.dueDate(), after.dueDate());
            addChange(changes, job, actorId, "ACTION_ITEM", id, "deadlineRaw",
                    before.deadlineRaw(), after.deadlineRaw());
        });
        createdIds.forEach(id -> {
            ActionItemSnapshot item = itemsAfter.get(id);
            addChange(changes, job, actorId, "ACTION_ITEM", id, "reviewOrigin", null, "HUMAN_REVIEW");
            addChange(changes, job, actorId, "ACTION_ITEM", id, "reviewDisposition", null, INCLUDED);
            addChange(changes, job, actorId, "ACTION_ITEM", id, "title", null, item.title());
            addChange(changes, job, actorId, "ACTION_ITEM", id, "assigneeName", null, item.assigneeName());
            addChange(changes, job, actorId, "ACTION_ITEM", id, "dueDate", null, item.dueDate());
            addChange(changes, job, actorId, "ACTION_ITEM", id, "deadlineRaw", null, item.deadlineRaw());
        });
        currentTranscriptTexts.forEach((id, before) -> addChange(
                changes, job, actorId, "TRANSCRIPT", id, "textContent", before, transcriptTextsAfter.get(id)));
        if (!changes.isEmpty()) {
            // Lưu trong cùng transaction với thao tác Review ở trên.
            auditRepository.saveAll(changes);
        }

        Map<UUID, String> snapshotDispositions = new HashMap<>(currentDispositions);
        removedIds.forEach(id -> snapshotDispositions.put(id, EXCLUDED));
        updatedIds.forEach(id -> snapshotDispositions.put(id, INCLUDED));
        createdIds.forEach(id -> snapshotDispositions.put(id, INCLUDED));
        List<MeetingReviewSnapshotHasher.ActionItemValue> snapshotItems = itemsAfter.entrySet().stream()
                .map(entry -> {
                    UUID id = entry.getKey();
                    ActionItemSnapshot item = entry.getValue();
                    return new MeetingReviewSnapshotHasher.ActionItemValue(id, item.title(), item.assigneeName(),
                            item.dueDate(), item.deadlineRaw(), item.status(),
                            MeetingReviewSnapshotHasher.normalizedDisposition(snapshotDispositions.get(id)));
                })
                .toList();
        MeetingAuditLog marker = new MeetingAuditLog();
        marker.setMeetingId(meetingId);
        marker.setJobId(job.getId());
        marker.setEventType(REVIEW_SAVE);
        marker.setEntityType(REVIEW_SNAPSHOT);
        marker.setEntityId(summaryAfter.id());
        marker.setFieldName(SNAPSHOT_HASH_FIELD);
        marker.setNewValue(MeetingReviewSnapshotHasher.sha256(
                summaryAfter.id(), summaryAfter.executiveSummary(), snapshotItems));
        marker.setActorId(actorId);
        auditRepository.save(marker);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void auditSpeakerRename(UUID meetingId, UUID jobId, UUID speakerId, String oldName, String newName) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Speaker audit requires a write transaction");
        }
        if (meetingId == null || speakerId == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Dữ liệu không hợp lệ");
        }
        UUID actorId = currentActorId();
        meetingService.getMeeting(meetingId);
        if (jobId != null) {
            jobRepository.findById(jobId).filter(job -> meetingId.equals(job.getMeetingId()))
                    .orElseThrow(() -> new ResourceNotFoundException("MEETING_JOB_NOT_FOUND",
                            "Không tìm thấy Job thuộc cuộc họp"));
        }
        if (Objects.equals(oldName, newName)) return;
        MeetingAuditLog audit = new MeetingAuditLog();
        audit.setMeetingId(meetingId);
        audit.setJobId(jobId);
        audit.setEventType(SPEAKER_RENAME);
        audit.setEntityType("SPEAKER");
        audit.setEntityId(speakerId);
        audit.setFieldName("realName");
        audit.setOldValue(oldName);
        audit.setNewValue(newName);
        audit.setActorId(actorId);
        auditRepository.save(audit);
    }

    @Override
    @Transactional(readOnly = true)
    public List<MeetingReviewHistoryEntry> getReviewHistory(UUID meetingId) {
        if (meetingId == null) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Meeting ID không được để trống");
        }
        meetingService.getMeeting(meetingId);
        return auditRepository.findByMeetingIdOrderByCreatedAtDescIdDesc(meetingId).stream()
                .filter(item -> (REVIEW_SAVE.equals(item.getEventType()) && !REVIEW_SNAPSHOT.equals(item.getEntityType()))
                        || SPEAKER_RENAME.equals(item.getEventType()))
                .map(item -> new MeetingReviewHistoryEntry(item.getId(), item.getJobId(), item.getEventType(),
                        item.getEntityType(), item.getEntityId(), item.getFieldName(), item.getOldValue(),
                        item.getNewValue(), item.getActorId(), item.getCreatedAt()))
                .toList();
    }

    private Summary loadSummary(UUID meetingId, UUID jobId) {
        return summaryRepository.findByProcessingJobId(jobId)
                .filter(summary -> meetingId.equals(summary.getMeetingId()))
                .orElseThrow(() -> new ResourceNotFoundException("MEETING_SUMMARY_NOT_FOUND",
                        "Không tìm thấy bản tóm tắt thuộc Meeting/Job"));
    }

    private Map<UUID, ActionItemSnapshot> loadActionItems(
            UUID meetingId, UUID jobId, Set<UUID> ids, boolean refreshFromDatabase) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<ActionItem> items = new ArrayList<>();
        actionItemRepository.findAllById(ids).forEach(items::add);
        if (items.size() != ids.size()) {
            throw scopeMismatch();
        }
        if (items.stream().anyMatch(item -> !meetingId.equals(item.getMeetingId())
                || !jobId.equals(item.getProcessingJobId()))) {
            throw scopeMismatch();
        }
        if (refreshFromDatabase) {
            items.forEach(entityManager::refresh);
        }
        return items.stream().collect(Collectors.toMap(ActionItem::getId, ActionItemSnapshot::from));
    }

    private Map<UUID, ActionItemSnapshot> loadAllActionItems(
            UUID meetingId, UUID jobId, boolean refreshFromDatabase) {
        List<ActionItem> items = actionItemRepository.findByProcessingJobId(jobId);
        if (items.stream().anyMatch(item -> !meetingId.equals(item.getMeetingId())
                || !jobId.equals(item.getProcessingJobId()))) {
            throw scopeMismatch();
        }
        if (refreshFromDatabase) items.forEach(entityManager::refresh);
        return items.stream().collect(Collectors.toMap(ActionItem::getId, ActionItemSnapshot::from));
    }

    private Map<UUID, String> latestDispositions(UUID meetingId, UUID jobId) {
        Map<UUID, String> dispositions = new HashMap<>();
        auditRepository.findByMeetingIdAndJobIdAndEventTypeOrderByCreatedAtDescIdDesc(
                meetingId, jobId, REVIEW_SAVE).stream()
                .filter(item -> "ACTION_ITEM".equals(item.getEntityType())
                        && item.getEntityId() != null && "reviewDisposition".equals(item.getFieldName()))
                .forEach(item -> dispositions.putIfAbsent(item.getEntityId(), item.getNewValue()));
        return dispositions;
    }

    private Map<UUID, String> loadTranscripts(
            UUID meetingId, UUID jobId, Set<UUID> ids, boolean refreshFromDatabase) {
        if (ids.isEmpty()) return Map.of();
        Map<UUID, String> texts = new HashMap<>();
        for (UUID id : ids) {
            Transcript transcript = entityManager.find(Transcript.class, id);
            if (transcript == null || !meetingId.equals(transcript.getMeetingId())
                    || !jobId.equals(transcript.getProcessingJobId())) {
                throw scopeMismatch();
            }
            if (refreshFromDatabase) entityManager.refresh(transcript);
            texts.put(id, transcript.getTextContent());
        }
        return texts;
    }

    private record SummarySnapshot(UUID id, String executiveSummary) {
        private static SummarySnapshot from(Summary summary) {
            return new SummarySnapshot(summary.getId(), summary.getExecutiveSummary());
        }
    }

    private record ActionItemSnapshot(
            String title, String assigneeName, Instant dueDate, String deadlineRaw, String status) {
        private static ActionItemSnapshot from(ActionItem item) {
            return new ActionItemSnapshot(item.getTaskName(), item.getAssigneeName(),
                    item.getDueDate(), item.getDeadlineRaw(), item.getStatus());
        }
    }

    private BusinessException scopeMismatch() {
        return new BusinessException(HttpStatus.CONFLICT, "MEETING_RESULT_SCOPE_MISMATCH",
                "Dữ liệu kết quả không thuộc Meeting/Job được yêu cầu");
    }

    private UUID currentActorId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken || authentication.getName() == null) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Yêu cầu đăng nhập");
        }
        if (authentication.getAuthorities().stream().anyMatch(role -> "ROLE_GUEST".equals(role.getAuthority()))) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "MEETING_ACCESS_DENIED",
                    "Bạn không có quyền truy cập cuộc họp này");
        }
        String identifier = authentication.getName();
        return userRepository.findByEmail(identifier).or(() -> userRepository.findByPhone(identifier))
                .map(User::getId)
                .orElseThrow(() -> new BusinessException(HttpStatus.UNAUTHORIZED, "USER_NOT_FOUND",
                        "Không tìm thấy người dùng đăng nhập"));
    }

    private void addChange(List<MeetingAuditLog> changes, Job job, UUID actorId, String entityType,
            UUID entityId, String field, Object oldValue, Object newValue) {
        if (!Objects.equals(oldValue, newValue)) {
            addSnapshot(changes, job, actorId, entityType, entityId, field, oldValue, newValue);
        }
    }

    private void addSnapshot(List<MeetingAuditLog> changes, Job job, UUID actorId, String entityType,
            UUID entityId, String field, Object oldValue, Object newValue) {
        MeetingAuditLog audit = new MeetingAuditLog();
        audit.setMeetingId(job.getMeetingId());
        audit.setJobId(job.getId());
        audit.setEventType(REVIEW_SAVE);
        audit.setEntityType(entityType);
        audit.setEntityId(entityId);
        audit.setFieldName(field);
        audit.setOldValue(Objects.toString(oldValue, null));
        audit.setNewValue(Objects.toString(newValue, null));
        audit.setActorId(actorId);
        changes.add(audit);
    }
}
