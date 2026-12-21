package com.example.smartrec.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** One immutable published prompt version or an editable draft in the existing registry table. */
@Entity
@Table(name = "prompt_registry", uniqueConstraints = @UniqueConstraint(
        name = "uq_prompt_registry_identifier_version",
        columnNames = {"prompt_identifier", "prompt_version"}))
@Getter
@Setter
@NoArgsConstructor
public class PromptRegistryEntry {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "prompt_identifier", nullable = false, length = 160)
    private String promptIdentifier;

    @Column(name = "prompt_version", nullable = false, length = 80)
    private String promptVersion;

    @Column(name = "prompt_content", nullable = false, columnDefinition = "TEXT")
    private String promptContent;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "variables_json", nullable = false, columnDefinition = "TEXT")
    private String variablesJson = "{}";

    @Column(name = "output_schema_version", nullable = false, length = 120)
    private String outputSchemaVersion;

    @Column(name = "lifecycle_status", nullable = false, length = 16)
    private String lifecycleStatus = "DRAFT";

    @Column(name = "is_active", nullable = false)
    private boolean active;

    @Column(name = "published_at")
    private Instant publishedAt;
}
