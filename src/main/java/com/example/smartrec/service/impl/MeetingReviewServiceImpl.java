package com.example.smartrec.service.impl;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.smartrec.entity.ActionItem;
import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.Meeting;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.MeetingReviewSaveRequest;
import com.example.smartrec.model.dto.MeetingReviewSaveRequest.NewTaskDraft;
import com.example.smartrec.model.dto.MeetingReviewSaveRequest.TaskDraft;
import com.example.smartrec.model.dto.MeetingReviewSaveRequest.TranscriptCorrection;
import com.example.smartrec.repository.ActionItemRepository;
import com.example.smartrec.repository.SummaryRepository;
import com.example.smartrec.repository.TranscriptRepository;
import com.example.smartrec.service.MeetingAuditLogService;
import com.example.smartrec.service.MeetingReviewService;
import com.fasterxml.jackson.databind.JsonNode;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class MeetingReviewServiceImpl implements MeetingReviewService {
    private final MeetingAuditLogService auditService;
    private final SummaryRepository summaries;
    private final ActionItemRepository actionItems;
    private final TranscriptRepository transcripts;
    private final EntityManager entityManager;

    @Override
    @Transactional
    public void saveReview(UUID meetingId, MeetingReviewSaveRequest request) {
        UUID jobId = request.getJobId();
        // Chuẩn hóa field và phát hiện ID lặp trước khi mở callback lưu cùng audit.
        Map<UUID, TaskUpdate> tasks = indexTasks(request.getActionItems());
        List<CreatedTask> newTasks = indexNewTasks(request.getNewActionItems());
        Set<UUID> removedIds = uniqueIds(request.getRemovedActionItemIds(), "removedActionItemIds");
        Map<UUID, String> transcriptUpdates = indexTranscriptCorrections(request.getTranscriptCorrections());
        if (!java.util.Collections.disjoint(tasks.keySet(), removedIds)) {
            throw invalidTask("actionItems: không thể vừa cập nhật vừa loại bỏ cùng một ID");
        }
        // The persistence provider owns generated IDs. Collect the saved IDs in the audit callback.
        Set<UUID> createdIds = new LinkedHashSet<>();

        // Audit xác minh actor, quyền Meeting và phạm vi record, rồi chụp giá trị cũ trước callback.
        // Nếu lưu hoặc ghi audit lỗi, transaction hiện tại rollback cả hai phần.
        auditService.auditReviewSave(meetingId, jobId, tasks.keySet(), transcriptUpdates.keySet(),
                createdIds, removedIds, () -> {
            requireCompletedActiveJob(meetingId, jobId);
            summaries.findByProcessingJobId(jobId).orElseThrow()
                    .setExecutiveSummary(request.getSummary().getExecutiveSummary());
            // Chỉ tải và cập nhật các task được gửi. Những task vắng mặt được giữ nguyên.
            actionItems.findAllById(tasks.keySet()).forEach(item -> applyTask(item, tasks.get(item.getId())));
            if (!newTasks.isEmpty()) {
                List<ActionItem> createdItems = newTasks.stream().map(task -> {
                    ActionItem item = new ActionItem();
                    item.setMeetingId(meetingId);
                    item.setProcessingJobId(jobId);
                    item.setTaskName(task.title());
                    item.setAssigneeName(task.assigneeName());
                    item.setDueDate(task.dueDate());
                    item.setDeadlineRaw(task.deadlineRaw());
                    item.setStatus("OPEN");
                    item.setVerified(false);
                    // Human-created items have no AI transcript/source evidence or confidence.
                    item.setSourceTranscriptId(null);
                    item.setSourceRefs(null);
                    return item;
                }).toList();
                List<ActionItem> savedItems = actionItems.saveAll(createdItems);
                if (savedItems.size() != createdItems.size()
                        || savedItems.stream().anyMatch(item -> item.getId() == null)) {
                    throw new BusinessException(HttpStatus.CONFLICT, "MEETING_RESULT_SCOPE_MISMATCH",
                            "Không thể xác định Action Item mới đã lưu");
                }
                savedItems.stream().map(ActionItem::getId).forEach(createdIds::add);
            }
            if (!transcriptUpdates.isEmpty()) {
                List<com.example.smartrec.entity.Transcript> corrected = transcripts.findAllById(transcriptUpdates.keySet());
                if (corrected.size() != transcriptUpdates.size()) {
                    throw new BusinessException(HttpStatus.CONFLICT, "MEETING_RESULT_SCOPE_MISMATCH",
                            "Một hoặc nhiều Transcript không còn tồn tại");
                }
                corrected.forEach(item -> item.setTextContent(transcriptUpdates.get(item.getId())));
            }
        });
    }

    private List<CreatedTask> indexNewTasks(List<NewTaskDraft> drafts) {
        if (drafts == null || drafts.isEmpty()) return List.of();
        return drafts.stream().map(this::parseNewTask).toList();
    }

    private CreatedTask parseNewTask(NewTaskDraft draft) {
        String title = draft.getTitle() == null ? null : draft.getTitle().trim();
        if (title == null || title.isBlank()) throw invalidTask("newActionItems.title: không được để trống");
        String assignee = blankToNull(optionalText(draft.getAssigneeName(), "newActionItems.assigneeName"));
        if (assignee != null && assignee.length() > 255) {
            throw invalidTask("newActionItems.assigneeName: tối đa 255 ký tự");
        }
        String dueDateText = optionalText(draft.getDueDate(), "newActionItems.dueDate");
        Instant dueDate;
        try {
            dueDate = dueDateText == null ? null : OffsetDateTime.parse(dueDateText).toInstant();
        } catch (DateTimeParseException ex) {
            throw invalidTask("newActionItems.dueDate: ngày giờ phải theo ISO-8601 và có offset");
        }
        String deadlineRaw = blankToNull(optionalText(draft.getDeadlineRaw(), "newActionItems.deadlineRaw"));
        return new CreatedTask(title, assignee, dueDate, deadlineRaw);
    }

    private Map<UUID, String> indexTranscriptCorrections(List<TranscriptCorrection> corrections) {
        Map<UUID, String> indexed = new LinkedHashMap<>();
        if (corrections == null) return indexed;
        for (TranscriptCorrection correction : corrections) {
            if (correction == null || correction.getId() == null) {
                throw invalidTask("transcriptCorrections.id: không được để trống");
            }
            String text = correction.getTextContent() == null ? null : correction.getTextContent().trim();
            if (text == null || text.isBlank()) throw invalidTask("transcriptCorrections.textContent: không được để trống");
            if (indexed.putIfAbsent(correction.getId(), text) != null) {
                throw invalidTask("transcriptCorrections: ID Transcript bị lặp");
            }
        }
        return indexed;
    }

    private Set<UUID> uniqueIds(List<UUID> ids, String field) {
        if (ids == null || ids.isEmpty()) return Set.of();
        Set<UUID> unique = new LinkedHashSet<>(ids);
        if (unique.size() != ids.size()) throw invalidTask(field + ": ID bị lặp");
        return unique;
    }

    private Map<UUID, TaskUpdate> indexTasks(List<TaskDraft> drafts) {
        Map<UUID, TaskUpdate> tasks = new LinkedHashMap<>();
        if (drafts == null) return tasks;
        for (TaskDraft draft : drafts) {
            if (draft == null || draft.getId() == null) {
                throw invalidTask("actionItems.id: không được để trống");
            }
            TaskUpdate task = parseTask(draft);
            // Không cho cùng một bản ghi nhận hai bộ giá trị khác nhau trong một request.
            if (tasks.putIfAbsent(draft.getId(), task) != null) {
                throw invalidTask("actionItems: ID công việc bị lặp");
            }
        }
        return tasks;
    }

    private TaskUpdate parseTask(TaskDraft draft) {
        // Kiểm kiểu JsonNode tại service vì DTO cần giữ trạng thái bỏ qua và null tường minh.
        String assigneeName = blankToNull(optionalText(draft.getAssigneeName(), "assigneeName"));
        if (assigneeName != null && assigneeName.length() > 255) {
            throw invalidTask("actionItems.assigneeName: tối đa 255 ký tự");
        }
        String deadlineRaw = optionalText(draft.getDeadlineRaw(), "deadlineRaw");
        String date = optionalText(draft.getDueDate(), "dueDate");
        Instant dueDate;
        try {
            // Lưu thời điểm tuyệt đối để offset từ các múi giờ khác nhau cho cùng một giá trị.
            dueDate = date == null ? null : OffsetDateTime.parse(date).toInstant();
        } catch (DateTimeParseException ex) {
            throw invalidTask("actionItems.dueDate: ngày giờ phải theo ISO-8601 và có offset");
        }
        return new TaskUpdate(draft, assigneeName, dueDate, blankToNull(deadlineRaw));
    }

    private String optionalText(JsonNode value, String field) {
        // Field vắng mặt và JSON null có cùng giá trị Java null sau khi đọc.
        // applyTask kiểm tra JsonNode gốc để chỉ xóa khi client gửi null tường minh.
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw invalidTask("actionItems." + field + ": phải là chuỗi hoặc null");
        }
        return value.textValue();
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private BusinessException invalidTask(String detail) {
        return new BusinessException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Dữ liệu không hợp lệ",
                List.of(detail));
    }

    private void requireCompletedActiveJob(UUID meetingId, UUID jobId) {
        Job job = entityManager.find(Job.class, jobId);
        Meeting meeting = entityManager.find(Meeting.class, meetingId);
        // Meeting và quyền owner đã được kiểm tra trong audit service. Refresh dưới khóa ghi để xác nhận
        // Job vẫn active và ngăn đổi active_job_id cho tới khi transaction lưu review kết thúc.
        entityManager.refresh(meeting, LockModeType.PESSIMISTIC_WRITE);
        if (!jobId.equals(meeting.getActive_job_id()) || job.getStatus() != JobStatus.COMPLETED) {
            throw new BusinessException(HttpStatus.CONFLICT, "MEETING_REVIEW_JOB_NOT_READY",
                    "Chỉ có thể lưu review cho Job hiện hành đã hoàn thành");
        }
    }

    private void applyTask(ActionItem item, TaskUpdate task) {
        TaskDraft draft = task.draft();
        // Chỉ cho đổi assigneeName thủ công khi task chưa liên kết danh tính Speaker hoặc User.
        if (draft.getAssigneeName() != null && !Objects.equals(item.getAssigneeName(), task.assigneeName())) {
            if (item.getAssigneeSpeakerId() != null || item.getAssigneeUserId() != null) {
                throw new BusinessException(HttpStatus.CONFLICT, "MEETING_REVIEW_ASSIGNEE_LINKED",
                        "Không thể đổi tên người phụ trách đã liên kết với Speaker hoặc User");
            }
            item.setAssigneeName(task.assigneeName());
        }
        item.setTaskName(draft.getTitle());
        // JsonNode null là thao tác xóa, JsonNode Java null là field bị bỏ qua.
        if (draft.getDueDate() != null) {
            item.setDueDate(task.dueDate());
        }
        if (draft.getDeadlineRaw() != null) {
            item.setDeadlineRaw(task.deadlineRaw());
        }
    }

    private record TaskUpdate(TaskDraft draft, String assigneeName, Instant dueDate, String deadlineRaw) {}

    private record CreatedTask(String title, String assigneeName, Instant dueDate, String deadlineRaw) {}
}
