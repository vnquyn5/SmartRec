package com.example.smartrec.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "media_migration_entries", uniqueConstraints = @UniqueConstraint(
        name = "uq_media_migration_run_media", columnNames = {"run_id", "media_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MediaMigrationEntry {
    public enum State { DISCOVERED, INVENTORIED, COPYING, COPIED, VERIFIED, ACTIVATED, FAILED, ROLLED_BACK }

    @Id @GeneratedValue(strategy = GenerationType.UUID) private UUID id;
    @Setter @Version private Long version;
    @Column(name = "run_id", nullable = false) private UUID runId;
    @Column(name = "media_id", nullable = false) private UUID mediaId;
    @Column(length = 1000) private String objectKey;
    private Long expectedSize;
    private String expectedMime;
    @Column(length = 64) private String expectedSha256;
    private UUID uploader;
    private Instant mediaCreatedAt;
    private Long mediaVersion;
    @Setter private Long activatedVersion;
    @Setter @Column(length = 64) private String sourceSha256;
    @Setter @Column(columnDefinition = "text") private String targetRevision;
    @Setter @Column(length = 64) private String errorCode;
    @Setter private int retryCount;
    @Setter private boolean checksumMismatch;
    @Setter @Enumerated(EnumType.STRING) @Column(length = 32) private State state = State.DISCOVERED;
    @Setter @Enumerated(EnumType.STRING) @Column(length = 32) private State retryState;

    public MediaMigrationEntry(UUID runId, UUID mediaId, MediaFile media) {
        this.runId = runId;
        this.mediaId = mediaId;
        if (media != null) {
            objectKey = media.getObject_key();
            expectedSize = media.getFile_size_bytes();
            expectedMime = media.getMime_type();
            expectedSha256 = media.getChecksumSha256();
            uploader = media.getUploaded_by();
            mediaCreatedAt = media.getCreated_at();
            mediaVersion = media.getRowVersion();
        }
    }
}
