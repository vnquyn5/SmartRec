package com.example.smartrec.controller;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.smartrec.model.dto.MeetingFilterRequest;
import com.example.smartrec.model.dto.MeetingResponseDTO;
import com.example.smartrec.model.dto.MeetingPlaybackResponse;
import com.example.smartrec.model.dto.MeetingReviewHistoryEntry;
import com.example.smartrec.model.dto.MeetingReviewSaveRequest;
import com.example.smartrec.model.dto.JobResponse;
import com.example.smartrec.model.dto.PageResponse;
import com.example.smartrec.model.dto.PresignedAccessTokenResponse;
import com.example.smartrec.model.dto.RenameFileRequest;
import com.example.smartrec.model.dto.RenameSpeakerRequest;
import com.example.smartrec.model.dto.SpeakerSegmentResponse;
import com.example.smartrec.service.MeetingProcessingService;
import com.example.smartrec.service.MeetingReviewService;
import com.example.smartrec.service.MeetingAuditLogService;
import com.example.smartrec.service.MeetingService;
import com.example.smartrec.service.MeetingService.MeetingAccessFile;
import com.example.smartrec.service.MeetingService.MeetingDownloadFile;
import com.example.smartrec.service.MeetingSpeakerService;
import com.example.smartrec.service.MeetingWordExportService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.AllArgsConstructor;


@RestController
@RequestMapping("/meetings")
@AllArgsConstructor
@Tag(name = "Meetings", description = "Meeting file management APIs")
public class MeetingController {
    private final MeetingService meetingService;
    private final MeetingSpeakerService meetingSpeakerService;
    private final MeetingProcessingService meetingProcessingService;
    private final MeetingReviewService meetingReviewService;
    private final MeetingAuditLogService meetingAuditLogService;
    private final MeetingWordExportService meetingWordExportService;

    @GetMapping
    @Operation(summary = "List meeting files", description = "Returns the authenticated user's meeting files with pagination, status filtering and keyword search.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Meetings returned"),
            @ApiResponse(responseCode = "401", description = "Authentication required", content = @Content),
            @ApiResponse(responseCode = "400", description = "Invalid filter or pagination", content = @Content(schema = @Schema(hidden = true)))
    })
    public ResponseEntity<PageResponse<MeetingResponseDTO>> findMeetings(
            @ModelAttribute MeetingFilterRequest request) {
        return ResponseEntity.ok(meetingService.findMeetings(request));
    }

    @GetMapping("/{id}")
    public ResponseEntity<MeetingResponseDTO> getMeeting(@PathVariable UUID id) {
        return ResponseEntity.ok(meetingService.getMeeting(id));
    }

    @GetMapping("/{id}/playback-url")
    @Operation(summary = "Create a short-lived playback URL for a meeting media file")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Playback URL created"),
            @ApiResponse(responseCode = "401", description = "Authentication required", content = @Content),
            @ApiResponse(responseCode = "403", description = "Meeting access denied", content = @Content),
            @ApiResponse(responseCode = "404", description = "Meeting or playable media not found", content = @Content),
            @ApiResponse(responseCode = "503", description = "MinIO operation failed", content = @Content)
    })
    public ResponseEntity<MeetingPlaybackResponse> getMeetingPlaybackUrl(@PathVariable UUID id) {
        return ResponseEntity.ok(meetingService.getPlaybackUrl(id));
    }

    @GetMapping("/{id}/download-url")
    @Operation(summary = "Create a short-lived presigned download URL for a meeting media file")
    public ResponseEntity<MeetingPlaybackResponse> getMeetingDownloadUrl(
            @PathVariable UUID id,
            @RequestParam(value = "ttlSeconds", required = false) Integer ttlSeconds) {
        return ResponseEntity.ok(meetingService.getDownloadUrl(id, ttlSeconds));
    }

    @PostMapping("/{id}/access-token")
    @Operation(summary = "Issue a short-lived signed access token for a meeting media file")
    public ResponseEntity<PresignedAccessTokenResponse> createMeetingAccessToken(
            @PathVariable UUID id,
            @RequestParam(value = "ttlSeconds", required = false) Integer ttlSeconds,
            @RequestParam(value = "purpose", required = false, defaultValue = "DOWNLOAD") String purpose) {
        return ResponseEntity.ok(meetingService.createAccessToken(id, ttlSeconds, purpose));
    }

    @GetMapping("/files/access")
    @Operation(summary = "Access or download a meeting media file using a temporary signed token")
    public ResponseEntity<InputStreamResource> accessMeetingFileByToken(
            @RequestParam("token") String token) {
        MeetingAccessFile file = meetingService.accessFileByToken(token);
        ResponseEntity.BodyBuilder responseBuilder = ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(
                        file.mimeType() == null || file.mimeType().isBlank()
                                ? MediaType.APPLICATION_OCTET_STREAM_VALUE
                                : file.mimeType()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store, private");
        if (file.fileSizeBytes() != null) {
            responseBuilder.contentLength(file.fileSizeBytes());
        }
        ContentDisposition disposition = (file.inline()
                ? ContentDisposition.inline()
                : ContentDisposition.attachment())
                .filename(file.fileName() == null ? "meeting-file" : file.fileName())
                .build();
        return responseBuilder
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .body(new InputStreamResource(file.inputStream()));
    }

    @PostMapping("/{id}/process")
    public ResponseEntity<JobResponse> processMeeting(@PathVariable UUID id) {
        return ResponseEntity.ok(meetingProcessingService.processMeeting(id));
    }

    /** Trả 204 sau khi service lưu dữ liệu và Audit Log trong transaction thành công. */
    @PostMapping(value = "/{id}/review-save", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Save reviewed summary and action items for the active meeting job")
    @ApiResponse(responseCode = "204", description = "Review processed successfully")
    public ResponseEntity<Void> saveReview(
            @PathVariable UUID id, @Valid @RequestBody MeetingReviewSaveRequest request) {
        meetingReviewService.saveReview(id, request);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/review-history")
    @Operation(summary = "Get owner-scoped human review and speaker rename history")
    public ResponseEntity<List<MeetingReviewHistoryEntry>> getReviewHistory(@PathVariable UUID id) {
        return ResponseEntity.ok(meetingAuditLogService.getReviewHistory(id));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Delete a meeting file", description = "Deletes the MinIO object first, then deletes the meeting and media records from PostgreSQL.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Meeting file deleted"),
            @ApiResponse(responseCode = "404", description = "Meeting or media file not found", content = @Content),
            @ApiResponse(responseCode = "503", description = "MinIO operation failed", content = @Content)
    })
    public ResponseEntity<Void> deleteMeeting(
            @Parameter(name = "id", in = ParameterIn.PATH, required = true, description = "Meeting ID")
            @PathVariable UUID id) {
        meetingService.deleteMeeting(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/download")
    public ResponseEntity<InputStreamResource> downloadMeeting(@PathVariable UUID id) {
        MeetingDownloadFile file = meetingService.getDownloadFile(id);
        ResponseEntity.BodyBuilder responseBuilder = ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(
                        file.mimeType() == null || file.mimeType().isBlank()
                                ? MediaType.APPLICATION_OCTET_STREAM_VALUE
                                : file.mimeType()));
        if (file.fileSizeBytes() != null) {
            responseBuilder.contentLength(file.fileSizeBytes());
        }
        return responseBuilder
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(file.fileName() == null ? "meeting-file" : file.fileName())
                                .build()
                                .toString())
                .body(new InputStreamResource(file.inputStream()));
    }

    @GetMapping("/{id}/export-word")
    @Operation(summary = "Export the reviewed meeting report as a Word document")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Reviewed meeting report returned", content = @Content(
                    mediaType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    schema = @Schema(type = "string", format = "binary"))),
            @ApiResponse(responseCode = "400", description = "Invalid Meeting ID", content = @Content),
            @ApiResponse(responseCode = "401", description = "Invalid authentication", content = @Content),
            @ApiResponse(responseCode = "403", description = "Authentication required or Meeting access denied", content = @Content),
            @ApiResponse(responseCode = "404", description = "Meeting or reviewed summary not found", content = @Content),
            @ApiResponse(responseCode = "409", description = "Review evidence or reviewed data is incomplete", content = @Content),
            @ApiResponse(responseCode = "500", description = "Word template is missing or invalid", content = @Content)
    })
    public ResponseEntity<InputStreamResource> exportWord(@PathVariable UUID id) {
        MeetingDownloadFile file = meetingWordExportService.exportWord(id);
        ResponseEntity.BodyBuilder responseBuilder = ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.mimeType()));
        if (file.fileSizeBytes() != null) {
            responseBuilder.contentLength(file.fileSizeBytes());
        }
        return responseBuilder
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(file.fileName())
                                .build()
                                .toString())
                .body(new InputStreamResource(file.inputStream()));
    }

    @PostMapping("/download")
    public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> downloadMeetingsZip(
            @RequestBody List<UUID> ids) {
        String zipFileName = "smartrec-files.zip";
        org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody stream =
                outputStream -> meetingService.writeMeetingsZip(ids, outputStream);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(zipFileName).build().toString())
                .body(stream);
    }

    @PatchMapping("/{id}/name")
    public ResponseEntity<MeetingResponseDTO> renameMeeting(
            @PathVariable UUID id,
            @RequestBody RenameFileRequest request) {
        return ResponseEntity.ok(meetingService.renameMeeting(id, request));
    }
    @GetMapping("/{id}/speakers") 
    public ResponseEntity<List<SpeakerSegmentResponse>> getSpeakers( @PathVariable UUID id) { 
        return ResponseEntity.ok( meetingSpeakerService.getSpeakers(id) ); 
    }
    

    @PutMapping("/{id}/speakers/rename") 
    public ResponseEntity<Map<String, String>> renameSpeaker( @PathVariable UUID id, @Valid @RequestBody RenameSpeakerRequest request) { 
        meetingSpeakerService.renameSpeaker(id, request); 
        return ResponseEntity.ok( Map.of("message", "Speaker đổi tên thành công") ); 
    }



}
