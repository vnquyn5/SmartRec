package com.example.smartrec.repository;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.query.Param;

import com.example.smartrec.entity.ObjectRegistry;

import jakarta.persistence.LockModeType;

public interface ObjectRegistryRepository extends JpaRepository<ObjectRegistry, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ObjectRegistry> findByArtifactIntentKey(@Param("artifactIntentKey") String artifactIntentKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ObjectRegistry> findByBucketAndObjectKey(
            @Param("bucket") String bucket, @Param("objectKey") String objectKey);
}
