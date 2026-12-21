package com.example.smartrec.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.example.smartrec.entity.PromptRegistryEntry;

public interface PromptRegistryRepository extends JpaRepository<PromptRegistryEntry, UUID> {
    boolean existsByPromptIdentifierAndPromptVersion(String promptIdentifier, String promptVersion);

    Optional<PromptRegistryEntry> findByPromptIdentifierAndPromptVersion(
            String promptIdentifier, String promptVersion);

    Optional<PromptRegistryEntry> findFirstByPromptIdentifierAndActiveTrue(String promptIdentifier);

    List<PromptRegistryEntry> findAllByOrderByPromptIdentifierAscCreatedAtDesc();

    @Modifying
    @Query("update PromptRegistryEntry p set p.active = false "
            + "where p.promptIdentifier = :identifier and p.active = true")
    int clearActiveForIdentifier(@Param("identifier") String identifier);
}
