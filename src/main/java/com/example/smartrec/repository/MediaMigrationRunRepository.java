package com.example.smartrec.repository;

import com.example.smartrec.entity.MediaMigrationRun;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface MediaMigrationRunRepository extends JpaRepository<MediaMigrationRun, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<MediaMigrationRun> findOneById(UUID id);
}
