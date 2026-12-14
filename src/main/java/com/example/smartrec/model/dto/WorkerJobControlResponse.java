package com.example.smartrec.model.dto;

import java.util.List;
import java.util.UUID;

import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.enums.PipelineStage;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;
import lombok.ToString;

@Data
@Builder
public class WorkerJobControlResponse {
    private UUID jobId;
    private UUID meetingId;
    private String objectKey;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String storageLocation;
    @ToString.Exclude
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String mediaDownloadUrl;
    private JobStatus status;
    private PipelineStage currentStage;
    private List<PipelineStage> successfulStages;
    private boolean executionAllowed;
}
