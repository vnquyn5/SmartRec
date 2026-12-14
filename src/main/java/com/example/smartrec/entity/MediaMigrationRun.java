package com.example.smartrec.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "media_migration_runs")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
public class MediaMigrationRun {
    @Id private UUID id;
    @Version private Long version;
    private UUID workspaceId;
    @Column(length = 64) private String scopeDigest;
    private String sourceProvider;
    private String sourceBucket;
    @Column(length = 64) private String targetAlias;
    private String targetProvider;
    private String targetBucket;
    private Instant startedAt;
    private boolean inventoryComplete;
    private boolean rollbackRequested;

    public void completeInventory() {
        inventoryComplete = true;
    }

    public void requestRollback() {
        rollbackRequested = true;
    }
}
