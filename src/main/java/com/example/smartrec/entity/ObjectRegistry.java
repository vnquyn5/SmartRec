package com.example.smartrec.entity;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import com.example.smartrec.enums.ArtifactType;
import com.example.smartrec.enums.ObjectState;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Canonical storage reference; state changes here do not delete storage bytes. */
@Entity
@Table(name = "object_registry", indexes = {
        @Index(name = "idx_object_registry_owner_state", columnList = "owner_id,state"),
        @Index(name = "idx_object_registry_meeting_job", columnList = "meeting_id,job_id"),
        @Index(name = "idx_object_registry_parent", columnList = "parent_object_id"),
        @Index(name = "idx_object_registry_pending_stale", columnList = "created_at"),
        @Index(name = "idx_object_registry_marked_for_deletion", columnList = "updated_at"),
        @Index(name = "uq_object_registry_artifact_intent_key", columnList = "artifact_intent_key", unique = true)
}, uniqueConstraints = @UniqueConstraint(
        name = "uq_object_registry_bucket_key", columnNames = {"bucket", "object_key"}))
@Getter
@Setter
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ObjectRegistry {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "bucket", nullable = false, length = 100)
    private String bucket;

    @Column(name = "object_key", nullable = false, length = 1000)
    private String objectKey;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @Column(name = "checksum", length = 128)
    private String checksum;

    @Column(name = "mime_type", length = 100)
    private String mimeType;

    @Enumerated(EnumType.STRING)
    @Column(name = "artifact_type", nullable = false, length = 50)
    private ArtifactType artifactType;

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false, length = 30)
    @Builder.Default
    private ObjectState state = ObjectState.PENDING;

    @Column(name = "owner_id", nullable = false)
    private UUID ownerId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "owner_id", insertable = false, updatable = false,
            foreignKey = @ForeignKey(name = "fk_object_registry_owner"))
    private User owner;

    @Column(name = "meeting_id")
    private UUID meetingId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "meeting_id", insertable = false, updatable = false,
            foreignKey = @ForeignKey(name = "fk_object_registry_meeting"))
    private Meeting meeting;

    @Column(name = "job_id")
    private UUID jobId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "job_id", insertable = false, updatable = false,
            foreignKey = @ForeignKey(name = "fk_object_registry_job"))
    private Job job;

    @Column(name = "parent_object_id")
    private UUID parentObjectId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "parent_object_id", insertable = false, updatable = false,
            foreignKey = @ForeignKey(name = "fk_object_registry_parent"))
    private ObjectRegistry parentObject;

    /** Stable intent identity supplied by the AI adapter and recomputed by Backend. */
    @Column(name = "artifact_intent_key", length = 96)
    private String artifactIntentKey;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata")
    private String metadata;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;
}
