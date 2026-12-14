package com.example.smartrec.repository;

import com.example.smartrec.entity.MediaMigrationEntry;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MediaMigrationEntryRepository extends JpaRepository<MediaMigrationEntry, UUID> {
    Optional<MediaMigrationEntry> findByRunIdAndMediaId(UUID runId, UUID mediaId);
    Slice<MediaMigrationEntry> findByRunIdOrderByIdAsc(UUID runId, Pageable pageable);
    Slice<MediaMigrationEntry> findByRunIdAndIdGreaterThanOrderByIdAsc(UUID runId, UUID afterId, Pageable pageable);
}
