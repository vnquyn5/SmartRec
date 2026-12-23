package com.example.smartrec.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import com.example.smartrec.entity.ActionItem;
import com.example.smartrec.entity.Job;
import com.example.smartrec.entity.MeetingAuditLog;
import com.example.smartrec.entity.Speaker;
import com.example.smartrec.entity.Summary;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.MeetingResponseDTO;
import com.example.smartrec.repository.ActionItemRepository;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.MeetingAuditLogRepository;
import com.example.smartrec.repository.SpeakerRepository;
import com.example.smartrec.repository.SummaryRepository;
import com.example.smartrec.service.impl.MeetingWordDocumentBuilder;
import com.example.smartrec.service.impl.MeetingWordExportServiceImpl;
import com.example.smartrec.service.impl.MeetingReviewSnapshotHasher;
import com.example.smartrec.service.impl.ReviewedMeetingReportReader;

@ExtendWith(MockitoExtension.class)
class MeetingWordExportServiceImplTest {
    private static final UUID MEETING_ID = UUID.randomUUID();
    private static final UUID REVIEWED_JOB_ID = UUID.randomUUID();
    private static final UUID NEWER_AI_JOB_ID = UUID.randomUUID();
    private static final UUID SUMMARY_ID = UUID.randomUUID();
    private static final UUID ACTION_ITEM_ID = UUID.randomUUID();

    @Mock MeetingService meetingService;
    @Mock JobRepository jobRepository;
    @Mock MeetingAuditLogRepository auditLogRepository;
    @Mock SummaryRepository summaryRepository;
    @Mock ActionItemRepository actionItemRepository;
    @Mock SpeakerRepository speakerRepository;
    MeetingWordExportServiceImpl service;

    @BeforeEach
    void setUp() {
        // Chạy logic đọc dữ liệu dùng chung để test hồi quy Word kiểm tra cả quyền và điều kiện review.
        var reportReader = new ReviewedMeetingReportReader(meetingService, jobRepository, auditLogRepository,
                summaryRepository, actionItemRepository, speakerRepository);
        service = new MeetingWordExportServiceImpl(reportReader, new MeetingWordDocumentBuilder());
    }

    @Test
    void exportsFormalMinutesWithReviewedDataAndIgnoresNewerUnreviewedActiveJob() throws IOException {
        setUpAuthorizedMeeting(NEWER_AI_JOB_ID);
        setUpReviewedJob();
        Summary summary = summary("Tóm tắt đã duyệt\nChốt kế hoạch");
        ActionItem actionItem = actionItem("Gửi báo cáo", "Đỗ An");
        setUpReviewChanges(summary, List.of(actionItem), List.of(summaryChange(summary.getExecutiveSummary()),
                audit("ACTION_ITEM", ACTION_ITEM_ID, "title", actionItem.getTaskName()),
                audit("ACTION_ITEM", ACTION_ITEM_ID, "assigneeName", actionItem.getAssigneeName()),
                audit("ACTION_ITEM", ACTION_ITEM_ID, "dueDate", actionItem.getDueDate().toString()),
                summaryChange("Tóm tắt từ lần duyệt trước")));
        when(summaryRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(Optional.of(summary));
        when(actionItemRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(List.of(actionItem));
        when(speakerRepository.findByMeetingId(MEETING_ID)).thenReturn(List.of(
                Speaker.builder().id(UUID.randomUUID()).meetingId(MEETING_ID).aiLabel("SPEAKER_00")
                        .realName("Nguyễn An").build(),
                Speaker.builder().id(UUID.randomUUID()).meetingId(MEETING_ID).aiLabel("SPEAKER_01")
                        .realName(" ").build()));

        var file = service.exportWord(MEETING_ID);

        assertThat(file.fileName()).isEqualTo("meeting-report-" + MEETING_ID + ".docx");
        assertThat(file.mimeType())
                .isEqualTo("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        try (var input = file.inputStream()) {
            assertThat(file.fileSizeBytes()).isEqualTo((long) input.available()).isPositive();
            try (var document = new XWPFDocument(input)) {
                String bodyText = document.getParagraphs().stream().map(paragraph -> paragraph.getText())
                        .collect(java.util.stream.Collectors.joining("\n"));
                assertThat(bodyText)
                        .contains("BIÊN BẢN CUỘC HỌP", "V/v Planning", "Ngày tạo hồ sơ: 25/11/2026",
                                "III. Thành phần:", "- Nguyễn An;", "- SPEAKER_01;", "IV. Nội dung:",
                                summary.getExecutiveSummary(), "V. Phân công công việc (Action Items):")
                        .doesNotContain("I. Thời gian:", "II. Địa điểm:", "VI. Kết luận:");
                assertThat(document.getParagraphArray(0).getRuns().get(0).getFontFamily())
                        .isEqualTo("Times New Roman");
                assertThat(String.valueOf(document.getDocument().getBody().getSectPr().getPgSz().getW()))
                        .isEqualTo("11906");
                assertThat(String.valueOf(document.getDocument().getBody().getSectPr().getPgMar().getLeft()))
                        .isEqualTo("1417");
                assertThat(document.getHeaderList()).anySatisfy(header -> {
                    assertThat(header.getTables()).anySatisfy(table -> {
                        assertThat(table.getRow(0).getTableCells()).hasSize(2);
                        String headerText = table.getRows().stream().flatMap(row -> row.getTableCells().stream())
                                .map(cell -> cell.getText()).collect(java.util.stream.Collectors.joining(" "));
                        assertThat(headerText).contains("CỘNG HÒA XÃ HỘI CHỦ NGHĨA VIỆT NAM",
                                "Độc lập – Tự do – Hạnh phúc", "Số: ........../BBH-SR");
                        assertThat(table.getRow(2).getCell(0).getTables()).anySatisfy(circulationBox ->
                                assertThat(circulationBox.getRow(0).getCell(0).getText())
                                        .isEqualTo("Lưu hành nội bộ"));
                    });
                });
                assertThat(document.getHeaderList().stream()
                        .flatMap(header -> header.getParagraphs().stream())
                        .flatMap(paragraph -> paragraph.getCTP().getFldSimpleList().stream())
                        .anyMatch(field -> "PAGE".equals(field.getInstr()))).isTrue();
                assertThat(document.getFooterList()).anySatisfy(footer -> {
                    assertThat(footer.getTables()).anySatisfy(table -> {
                        assertThat(table.getRow(0).getTableCells()).hasSize(2);
                        assertThat(table.getText()).contains("Nơi nhận:", "- Như trên;", "- Lưu: VT.",
                                "NGƯỜI LẬP BIÊN BẢN");
                    });
                });
                assertThat(document.getTables()).hasSize(1);
                var actionTable = document.getTables().get(0);
                assertThat(actionTable.getRow(0).getTableCells()).hasSize(5);
                assertThat(actionTable.getRow(0).getTableCells().stream().map(cell -> cell.getText()).toList())
                        .containsExactly("STT", "Nội dung công việc", "Người phụ trách", "Hạn hoàn thành", "Trạng thái");
                assertThat(actionTable.getRow(1).getCell(1).getText()).isEqualTo("Gửi báo cáo");
                assertThat(actionTable.getRow(1).getCell(2).getText()).isEqualTo("Đỗ An");
                assertThat(actionTable.getRow(1).getCell(3).getText()).isEqualTo("10/12/2026");
                assertThat(actionTable.getRow(1).getCell(4).getText()).isEqualTo("Chưa thực hiện");
            }
        }
        verify(jobRepository).findById(REVIEWED_JOB_ID);
        verify(jobRepository, never()).findById(NEWER_AI_JOB_ID);
    }

    @Test
    void blocksWhenNoAuditCanConfirmThatReviewSaveSucceeded() {
        setUpAuthorizedMeeting(null);
        when(auditLogRepository
                .findFirstByMeetingIdAndEventTypeAndEntityTypeAndFieldNameAndJobIdIsNotNullOrderByCreatedAtDescIdDesc(
                        MEETING_ID, "HUMAN_REVIEW_SAVE", "REVIEW_SNAPSHOT", "sha256"))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.exportWord(MEETING_ID))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(error.getCode()).isEqualTo("MEETING_WORD_EXPORT_REVIEW_NOT_CONFIRMED");
                });
        verify(summaryRepository, never()).findByProcessingJobId(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void exportsUnchangedActionItemsWhenTheSnapshotMarkerConfirmsThem() {
        setUpAuthorizedMeeting(REVIEWED_JOB_ID);
        setUpReviewedJob();
        Summary summary = summary("Stored reviewed summary");
        ActionItem itemWithoutEvidence = actionItem("AI task", "AI owner");
        setUpReviewChanges(summary, List.of(itemWithoutEvidence), List.of());
        when(summaryRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(Optional.of(summary));
        when(actionItemRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(List.of(itemWithoutEvidence));

        var file = service.exportWord(MEETING_ID);
        try (var document = new XWPFDocument(file.inputStream())) {
            assertThat(document.getTables().get(0).getRow(1).getCell(1).getText()).isEqualTo("AI task");
            assertThat(document.getTables().get(0).getRow(1).getCell(2).getText()).isEqualTo("AI owner");
        } catch (IOException ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    void blocksWhenCurrentSnapshotNoLongerMatchesTheStoredMarker() {
        setUpAuthorizedMeeting(REVIEWED_JOB_ID);
        setUpReviewedJob();
        Summary reviewedSummary = summary("Saved summary");
        ActionItem reviewedItem = actionItem("Saved title", "Saved owner");
        setUpReviewChanges(reviewedSummary, List.of(reviewedItem), List.of());
        when(summaryRepository.findByProcessingJobId(REVIEWED_JOB_ID))
                .thenReturn(Optional.of(summary("Changed after save")));
        when(actionItemRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(List.of(reviewedItem));

        assertExportFailure(HttpStatus.CONFLICT, "MEETING_WORD_EXPORT_REVIEW_DATA_MISMATCH");
    }

    @Test
    void stillRejectsActionItemsWithBlankTitlesAfterSnapshotConfirmation() {
        setUpAuthorizedMeeting(REVIEWED_JOB_ID);
        setUpReviewedJob();
        Summary summary = summary("Reviewed summary");
        ActionItem item = actionItem("  ", "Owner");
        setUpReviewChanges(summary, List.of(item), List.of());
        when(summaryRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(Optional.of(summary));
        when(actionItemRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(List.of(item));

        assertExportFailure(HttpStatus.CONFLICT, "MEETING_WORD_EXPORT_ACTION_ITEMS_NOT_CONFIRMED");
    }

    @Test
    void rejectsUnauthorizedMeetingBeforeReadingAuditOrResults() {
        var denied = new BusinessException(HttpStatus.FORBIDDEN, "MEETING_ACCESS_DENIED", "Access denied");
        when(meetingService.getMeeting(MEETING_ID)).thenThrow(denied);

        assertThatThrownBy(() -> service.exportWord(MEETING_ID)).isSameAs(denied);
        verifyNoInteractions(auditLogRepository, jobRepository, summaryRepository,
                actionItemRepository, speakerRepository);
    }

    @Test
    void rejectsActionItemFromDifferentMeeting() {
        setUpAuthorizedMeeting(REVIEWED_JOB_ID);
        setUpReviewedJob();
        Summary summary = summary("Reviewed summary");
        ActionItem item = actionItem("Task", "Owner");
        item.setMeetingId(UUID.randomUUID());
        setUpReviewChanges(summary, List.of(item), List.of(summaryChange(summary.getExecutiveSummary())));
        when(summaryRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(Optional.of(summary));
        when(actionItemRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(List.of(item));

        assertExportFailure(HttpStatus.CONFLICT, "MEETING_WORD_EXPORT_DATA_SCOPE_MISMATCH");
    }

    @Test
    void rejectsSummaryThatDoesNotMatchLatestAuditValue() {
        setUpAuthorizedMeeting(REVIEWED_JOB_ID);
        setUpReviewedJob();
        setUpReviewChanges(summary("Reviewed version"), List.of(), List.of(summaryChange("Reviewed version")));
        when(summaryRepository.findByProcessingJobId(REVIEWED_JOB_ID))
                .thenReturn(Optional.of(summary("Current unaudited text")));

        assertExportFailure(HttpStatus.CONFLICT, "MEETING_WORD_EXPORT_REVIEW_DATA_MISMATCH");
    }

    @Test
    void rejectsActionItemWhenCurrentOwnerDiffersFromAudit() {
        setUpAuthorizedMeeting(REVIEWED_JOB_ID);
        setUpReviewedJob();
        Summary summary = summary("Reviewed summary");
        ActionItem item = actionItem("Reviewed task", "Unaudited owner");
        setUpReviewChanges(summary, List.of(item), List.of(summaryChange(summary.getExecutiveSummary()),
                audit("ACTION_ITEM", ACTION_ITEM_ID, "assigneeName", "Reviewed owner")));
        when(summaryRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(Optional.of(summary));
        when(actionItemRepository.findByProcessingJobId(REVIEWED_JOB_ID)).thenReturn(List.of(item));

        assertExportFailure(HttpStatus.CONFLICT, "MEETING_WORD_EXPORT_REVIEW_DATA_MISMATCH");
    }

    private void assertExportFailure(HttpStatus status, String code) {
        assertThatThrownBy(() -> service.exportWord(MEETING_ID))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getStatus()).isEqualTo(status);
                    assertThat(error.getCode()).isEqualTo(code);
                });
    }

    private void setUpAuthorizedMeeting(UUID activeJobId) {
        MeetingResponseDTO response = new MeetingResponseDTO(MEETING_ID, "Planning", null,
                null, null, null, null, null, Instant.parse("2026-11-25T09:30:00Z"), null, activeJobId);
        when(meetingService.getMeeting(MEETING_ID)).thenReturn(response);
    }

    private void setUpReviewedJob() {
        Job reviewedJob = Job.builder()
                .id(REVIEWED_JOB_ID)
                .meetingId(MEETING_ID)
                .status(JobStatus.COMPLETED)
                .build();
        when(jobRepository.findById(REVIEWED_JOB_ID)).thenReturn(Optional.of(reviewedJob));
    }

    private Summary summary(String text) {
        Summary summary = new Summary();
        summary.setId(SUMMARY_ID);
        summary.setMeetingId(MEETING_ID);
        summary.setProcessingJobId(REVIEWED_JOB_ID);
        summary.setExecutiveSummary(text);
        return summary;
    }

    private ActionItem actionItem(String title, String owner) {
        ActionItem item = new ActionItem();
        item.setId(ACTION_ITEM_ID);
        item.setMeetingId(MEETING_ID);
        item.setProcessingJobId(REVIEWED_JOB_ID);
        item.setTaskName(title);
        item.setAssigneeName(owner);
        item.setStatus("OPEN");
        item.setDeadlineRaw("unreviewed AI deadline");
        item.setDueDate(Instant.parse("2026-12-10T00:00:00Z"));
        return item;
    }

    private void setUpReviewChanges(Summary summary, List<ActionItem> items, List<MeetingAuditLog> changes) {
        MeetingAuditLog marker = audit("REVIEW_SNAPSHOT", summary.getId(), "sha256", null);
        marker.setNewValue(MeetingReviewSnapshotHasher.sha256(summary.getId(), summary.getExecutiveSummary(),
                items.stream().map(item -> MeetingReviewSnapshotHasher.ActionItemValue.from(item, "INCLUDED"))
                        .toList()));
        List<MeetingAuditLog> all = new java.util.ArrayList<>(changes);
        all.add(marker);
        when(auditLogRepository
                .findFirstByMeetingIdAndEventTypeAndEntityTypeAndFieldNameAndJobIdIsNotNullOrderByCreatedAtDescIdDesc(
                        MEETING_ID, "HUMAN_REVIEW_SAVE", "REVIEW_SNAPSHOT", "sha256"))
                .thenReturn(Optional.of(marker));
        when(auditLogRepository
                .findFirstByMeetingIdAndJobIdAndEventTypeAndEntityTypeAndFieldNameOrderByCreatedAtDescIdDesc(
                        MEETING_ID, REVIEWED_JOB_ID, "HUMAN_REVIEW_SAVE", "REVIEW_SNAPSHOT", "sha256"))
                .thenReturn(Optional.of(marker));
        when(auditLogRepository.findByMeetingIdAndJobIdAndEventTypeOrderByCreatedAtDescIdDesc(
                MEETING_ID, REVIEWED_JOB_ID, "HUMAN_REVIEW_SAVE")).thenReturn(all);
    }

    private MeetingAuditLog summaryChange(String newValue) {
        return audit("SUMMARY", SUMMARY_ID, "executiveSummary", newValue);
    }

    private MeetingAuditLog audit(String entityType, UUID entityId, String fieldName, String newValue) {
        MeetingAuditLog log = new MeetingAuditLog();
        log.setMeetingId(MEETING_ID);
        log.setJobId(REVIEWED_JOB_ID);
        log.setEventType("HUMAN_REVIEW_SAVE");
        log.setEntityType(entityType);
        log.setEntityId(entityId);
        log.setFieldName(fieldName);
        log.setNewValue(newValue);
        log.setCreatedAt(Instant.parse("2026-11-25T10:00:00Z"));
        return log;
    }
}
