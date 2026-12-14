package com.example.smartrec.service.storage;

import static com.example.smartrec.entity.MediaMigrationEntry.State.ACTIVATED;
import static com.example.smartrec.entity.MediaMigrationEntry.State.COPIED;
import static com.example.smartrec.entity.MediaMigrationEntry.State.COPYING;
import static com.example.smartrec.entity.MediaMigrationEntry.State.DISCOVERED;
import static com.example.smartrec.entity.MediaMigrationEntry.State.INVENTORIED;
import static com.example.smartrec.entity.MediaMigrationEntry.State.ROLLED_BACK;
import static com.example.smartrec.entity.MediaMigrationEntry.State.VERIFIED;

import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.entity.MediaMigrationEntry;
import com.example.smartrec.entity.MediaMigrationRun;
import com.example.smartrec.enums.JobStatus;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MediaMigrationEntryRepository;
import com.example.smartrec.repository.MediaMigrationRunRepository;
import com.example.smartrec.service.FileChecksumService;
import com.example.smartrec.service.FileChecksumService.Digest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class MediaMigration {
    private static final PageRequest PAGE = PageRequest.of(0, 100);
    private static final int MAX_ATTEMPTS = 3;
    private static final List<JobStatus> ACTIVE_JOBS = List.of(JobStatus.PENDING, JobStatus.QUEUED,
            JobStatus.RETRYING, JobStatus.RUNNING, JobStatus.PROCESSING, JobStatus.PAUSE_REQUESTED,
            JobStatus.CANCEL_REQUESTED);

    public enum Operation { INVENTORY, COPY, VERIFY, ACTIVATE, ROLLBACK, REPORT }

    /** Empty mediaIds means the operator explicitly selected the whole workspace. */
    public record Scope(UUID runId, UUID workspaceId, Set<UUID> mediaIds, String targetAlias) {
        public Scope {
            Objects.requireNonNull(runId);
            Objects.requireNonNull(workspaceId);
            mediaIds = Set.copyOf(mediaIds);
            if (targetAlias == null || MinioSourceStorage.ALIAS.equals(targetAlias)) {
                throw new IllegalArgumentException("Select a configured target distinct from the source");
            }
        }
    }

    public record Report(UUID runId, UUID workspaceId, String sourceAlias, String sourceProvider, String sourceBucket,
            String targetAlias, String targetProvider, String targetBucket,
            Instant startedAt, long elapsedMs, long total, long inventoried, long copied, long verified,
            long activated, long rolledBack, long errors, long unprocessed, long retries,
            long checksumMismatches, Map<String, Long> errorsByCode) {}

    private final MediaFileRepository media;
    private final JobRepository jobs;
    private final MediaMigrationRunRepository runs;
    private final MediaMigrationEntryRepository entries;
    private final StorageLocations locations;
    private final TransactionTemplate transaction;

    public MediaMigration(MediaFileRepository media, JobRepository jobs, MediaMigrationRunRepository runs,
            MediaMigrationEntryRepository entries, StorageLocations locations, TransactionTemplate transaction) {
        this.media = media;
        this.jobs = jobs;
        this.runs = runs;
        this.entries = entries;
        this.locations = locations;
        this.transaction = transaction;
    }

    public Report execute(Operation operation, Scope scope, boolean sandboxReady) {
        Instant startedAt = Instant.now();
        ObjectStorage source = locations.require(MinioSourceStorage.ALIAS);
        ObjectStorage target = locations.require(scope.targetAlias());
        if ((operation == Operation.ACTIVATE || operation == Operation.ROLLBACK)
                && (!sandboxReady || !target.supportsCutover())) {
            throw new IllegalArgumentException("Cutover requires a confirmed sandbox and a cutover-capable target");
        }
        String scopeDigest = scopeDigest(scope);
        MediaMigrationRun run = runs.findById(scope.runId()).orElseGet(() -> {
            if (operation != Operation.INVENTORY) {
                throw new IllegalArgumentException("Inventory must create the migration run");
            }
            return runs.saveAndFlush(new MediaMigrationRun(scope.runId(), null, scope.workspaceId(), scopeDigest,
                    source.location().provider(), source.location().bucket(), target.location().alias(),
                    target.location().provider(), target.location().bucket(), startedAt, false, false));
        });
        validateRun(scope, scopeDigest, run, source, target);
        if (operation == Operation.INVENTORY && !run.isInventoryComplete()) {
            inventory(scope, source);
            run.completeInventory();
            runs.save(run);
        } else if (operation == Operation.INVENTORY) {
            retryFailedInventory(run, scope, source);
        } else if (operation != Operation.REPORT && operation != Operation.INVENTORY) {
            if (!run.isInventoryComplete()) {
                throw new IllegalArgumentException("Finish inventory before running this operation");
            }
            if (operation == Operation.ROLLBACK) {
                transaction.executeWithoutResult(status -> runs.findOneById(run.getId()).orElseThrow().requestRollback());
            } else if (run.isRollbackRequested()) {
                throw new IllegalArgumentException("This migration is reserved for rollback");
            }
            scanEntries(run.getId(), entry -> process(operation, run, entry, source, target));
        }
        return report(run, startedAt);
    }

    private void retryFailedInventory(MediaMigrationRun run, Scope scope, ObjectStorage source) {
        scanEntries(run.getId(), entry -> {
            if (entry.getState() == MediaMigrationEntry.State.FAILED && entry.getRetryState() == DISCOVERED) {
                MediaFile row = media.findById(entry.getMediaId())
                        .filter(candidate -> scope.workspaceId().equals(candidate.getWorkspace_id())).orElse(null);
                inventoryRow(scope, entry.getMediaId(), row, source);
            }
        });
    }

    private static String scopeDigest(Scope scope) {
        String selection = scope.mediaIds().isEmpty() ? "*" : scope.mediaIds().stream()
                .sorted().map(UUID::toString).collect(Collectors.joining(","));
        try {
            return FileChecksumService.digest(new ByteArrayInputStream(selection.getBytes(StandardCharsets.UTF_8))).sha256();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot fingerprint migration scope", e);
        }
    }

    private static void validateRun(Scope scope, String digest, MediaMigrationRun run,
            ObjectStorage source, ObjectStorage target) {
        if (!run.getWorkspaceId().equals(scope.workspaceId()) || !run.getScopeDigest().equals(digest)
                || !run.getTargetAlias().equals(target.location().alias())
                || !run.getSourceProvider().equals(source.location().provider())
                || !run.getSourceBucket().equals(source.location().bucket())
                || !run.getTargetProvider().equals(target.location().provider())
                || !run.getTargetBucket().equals(target.location().bucket())) {
            throw new IllegalArgumentException("Run scope or storage binding differs from the inventory");
        }
    }

    private void inventory(Scope scope, ObjectStorage source) {
        if (!scope.mediaIds().isEmpty()) {
            for (UUID id : scope.mediaIds()) {
                MediaFile row = media.findById(id)
                        .filter(candidate -> scope.workspaceId().equals(candidate.getWorkspace_id())).orElse(null);
                inventoryRow(scope, id, row, source);
            }
            return;
        }
        var page = media.scanWorkspace(scope.workspaceId(), PAGE);
        while (true) {
            for (MediaFile row : page) {
                inventoryRow(scope, row.getId(), row, source);
            }
            if (!page.hasNext()) {
                return;
            }
            page = media.scanWorkspaceAfter(scope.workspaceId(),
                    page.getContent().get(page.getNumberOfElements() - 1).getId(), PAGE);
        }
    }

    private void inventoryRow(Scope scope, UUID id, MediaFile row, ObjectStorage source) {
        MediaMigrationEntry entry = entries.findByRunIdAndMediaId(scope.runId(), id)
                .orElseGet(() -> entries.save(new MediaMigrationEntry(scope.runId(), id, row)));
        if (effectiveState(entry) == DISCOVERED) {
            attempt(entry, () -> {
                requireEligible(row, scope.workspaceId(), entry, null, entry.getMediaVersion());
                requireUniqueKey(entry);
                sourceMetadata(source, entry);
                saveState(entry, INVENTORIED);
            });
        }
    }

    private void process(Operation operation, MediaMigrationRun run, MediaMigrationEntry entry,
            ObjectStorage source, ObjectStorage target) {
        var state = effectiveState(entry);
        switch (operation) {
            case COPY -> {
                if (state == DISCOVERED || state == INVENTORIED || state == COPYING || state == COPIED || state == VERIFIED) {
                    attempt(entry, () -> copy(run, entry, source, target));
                }
            }
            case VERIFY -> {
                if (state == COPIED || state == VERIFIED) {
                    attempt(entry, () -> {
                        requireSourceRow(run, entry);
                        confirmTarget(run, entry, validateSource(source, entry), target);
                    });
                }
            }
            case ACTIVATE -> {
                if (state == VERIFIED) {
                    attempt(entry, () -> activate(run, entry, source, target));
                }
            }
            case ROLLBACK -> {
                if (state == ACTIVATED) {
                    attempt(entry, () -> rollback(run, entry, source));
                }
            }
            default -> throw new IllegalArgumentException("Unsupported migration operation");
        }
    }

    private void copy(MediaMigrationRun run, MediaMigrationEntry entry, ObjectStorage source,
            ObjectStorage target) throws IOException {
        requireSourceRow(run, entry);
        if (entry.getState() == DISCOVERED) {
            sourceMetadata(source, entry);
            saveState(entry, INVENTORIED);
        }
        ObjectStorage.Metadata sourceMetadata = validateSource(source, entry);
        var existing = target.stat(entry.getObjectKey());
        if (existing.isEmpty()) {
            saveState(entry, COPYING);
            try (var input = source.open(entry.getObjectKey(), sourceMetadata.revision())) {
                target.create(entry.getObjectKey(), input, sourceMetadata.size(),
                        contentType(sourceMetadata.contentType(), entry.getExpectedMime()), run.getId());
            }
        } else {
            requireOwnership(run, existing.get());
            if (entry.getState() == INVENTORIED) {
                throw failure("TARGET_CONFLICT");
            }
        }
        if (entry.getState() != VERIFIED) {
            saveState(entry, COPIED);
        }
        confirmTarget(run, entry, sourceMetadata, target);
    }

    private ObjectStorage.Metadata validateSource(ObjectStorage source, MediaMigrationEntry entry) throws IOException {
        var metadata = sourceMetadata(source, entry);
        Digest digest = hash(source, entry.getObjectKey(), metadata.revision());
        if (digest.size() != entry.getExpectedSize()) {
            throw failure("SOURCE_SIZE_MISMATCH");
        }
        if ((entry.getExpectedSha256() != null && !digest.sha256().equalsIgnoreCase(entry.getExpectedSha256()))
                || (entry.getSourceSha256() != null && !digest.sha256().equals(entry.getSourceSha256()))) {
            throw failure("SOURCE_CHECKSUM_MISMATCH");
        }
        if (entry.getSourceSha256() == null) {
            entry.setSourceSha256(digest.sha256());
            persist(entry);
        }
        return metadata;
    }

    private ObjectStorage.Metadata sourceMetadata(ObjectStorage source, MediaMigrationEntry entry) throws IOException {
        var metadata = source.stat(entry.getObjectKey()).orElseThrow(() -> failure("SOURCE_MISSING"));
        if (metadata.size() != entry.getExpectedSize()) {
            throw failure("SOURCE_SIZE_MISMATCH");
        }
        if (metadata.revision() == null || metadata.revision().isBlank()) {
            throw failure("SOURCE_REVISION_MISSING");
        }
        String databaseMime = mediaType(entry.getExpectedMime());
        String sourceMime = mediaType(metadata.contentType());
        if (!databaseMime.equalsIgnoreCase(sourceMime) && !"application/octet-stream".equalsIgnoreCase(databaseMime)
                && !"application/octet-stream".equalsIgnoreCase(sourceMime)) {
            throw failure("SOURCE_MIME_MISMATCH");
        }
        return metadata;
    }

    private void confirmTarget(MediaMigrationRun run, MediaMigrationEntry entry, ObjectStorage.Metadata sourceMetadata,
            ObjectStorage target) throws IOException {
        var metadata = target.stat(entry.getObjectKey()).orElseThrow(() -> failure("TARGET_MISSING"));
        requireOwnership(run, metadata);
        if (metadata.revision() == null || metadata.revision().isBlank()) {
            throw failure("TARGET_REVISION_MISSING");
        }
        Digest digest = hash(target, entry.getObjectKey(), metadata.revision());
        if (metadata.size() != entry.getExpectedSize() || digest.size() != entry.getExpectedSize()) {
            throw failure("TARGET_SIZE_MISMATCH");
        }
        if (!digest.sha256().equals(entry.getSourceSha256())) {
            throw failure("TARGET_CHECKSUM_MISMATCH");
        }
        if (!mediaType(contentType(sourceMetadata.contentType(), entry.getExpectedMime()))
                .equalsIgnoreCase(mediaType(metadata.contentType()))) {
            throw failure("TARGET_MIME_MISMATCH");
        }
        entry.setTargetRevision(metadata.revision());
        saveState(entry, VERIFIED);
    }

    private void activate(MediaMigrationRun run, MediaMigrationEntry entry, ObjectStorage source,
            ObjectStorage target) throws IOException {
        requireSourceRow(run, entry);
        var sourceVersion = validateSource(source, entry);
        confirmTarget(run, entry, sourceVersion, target);
        var targetVersion = target.stat(entry.getObjectKey()).orElseThrow(() -> failure("TARGET_MISSING"));
        requireOwnership(run, targetVersion);
        if (!entry.getTargetRevision().equals(targetVersion.revision())
                || !sourceVersion.revision().equals(sourceMetadata(source, entry).revision())) {
            throw failure("OBJECT_CHANGED");
        }
        moveReference(run, entry, null, entry.getMediaVersion(), run.getTargetAlias(), ACTIVATED);
    }

    private void rollback(MediaMigrationRun run, MediaMigrationEntry entry, ObjectStorage source) throws IOException {
        if (entry.getSourceSha256() == null) {
            throw failure("SOURCE_VERIFICATION_MISSING");
        }
        var sourceVersion = validateSource(source, entry);
        if (!sourceVersion.revision().equals(sourceMetadata(source, entry).revision())) {
            throw failure("SOURCE_CHANGED");
        }
        moveReference(run, entry, run.getTargetAlias(), entry.getActivatedVersion(), null, ROLLED_BACK);
    }

    private void moveReference(MediaMigrationRun run, MediaMigrationEntry entry, String expectedAlias, Long expectedVersion,
            String newAlias, MediaMigrationEntry.State next) throws IOException {
        String error = transaction.execute(status -> {
            var lockedRun = runs.findOneById(run.getId()).orElseThrow();
            if (lockedRun.isRollbackRequested() != (next == ROLLED_BACK)) {
                return "RUN_STATE_CHANGED";
            }
            MediaFile row = media.findOneById(entry.getMediaId()).orElse(null);
            try {
                requireEligible(row, run.getWorkspaceId(), entry, expectedAlias, expectedVersion);
                requireUniqueKey(entry);
            } catch (ObjectStorage.Failure e) {
                return e.code();
            }
            if (jobs.existsByMediaFileIdAndStatusIn(entry.getMediaId(), ACTIVE_JOBS)) {
                return "ACTIVE_MEDIA_JOB";
            }
            row.setStorageLocation(newAlias);
            media.flush();
            if (next == ACTIVATED) {
                entry.setActivatedVersion(row.getRowVersion());
            }
            entry.setState(next);
            entry.setErrorCode(null);
            entries.saveAndFlush(entry);
            return null;
        });
        if (error != null) {
            throw failure(error);
        }
    }

    private void requireSourceRow(MediaMigrationRun run, MediaMigrationEntry entry) throws ObjectStorage.Failure {
        requireEligible(media.findById(entry.getMediaId()).orElse(null), run.getWorkspaceId(),
                entry, null, entry.getMediaVersion());
        requireUniqueKey(entry);
    }

    private void requireUniqueKey(MediaMigrationEntry entry) throws ObjectStorage.Failure {
        if (media.countObjectKeyReferences(entry.getObjectKey()) != 1) {
            throw failure("SHARED_OR_CHANGED_KEY");
        }
    }

    private static void requireEligible(MediaFile row, UUID workspace, MediaMigrationEntry entry,
            String alias, Long rowVersion) throws ObjectStorage.Failure {
        if (row == null || !workspace.equals(row.getWorkspace_id())) {
            throw failure("MISSING_OR_OUT_OF_SCOPE");
        }
        if (!MediaFileStatus.UPLOADED.equals(row.getStatus()) || row.getDeleted_at() != null
                || entry.getObjectKey() == null || entry.getObjectKey().isBlank()
                || entry.getExpectedSize() == null || entry.getExpectedSize() < 0
                || !Objects.equals(row.getObject_key(), entry.getObjectKey())
                || !Objects.equals(row.getFile_size_bytes(), entry.getExpectedSize())
                || !Objects.equals(row.getMime_type(), entry.getExpectedMime())
                || !Objects.equals(row.getChecksumSha256(), entry.getExpectedSha256())
                || !Objects.equals(row.getUploaded_by(), entry.getUploader())
                || !Objects.equals(row.getCreated_at(), entry.getMediaCreatedAt())
                || !Objects.equals(row.getStorageLocation(), alias)
                || !Objects.equals(row.getRowVersion(), rowVersion)) {
            throw failure("MEDIA_STATE_CHANGED_OR_INELIGIBLE");
        }
    }

    private static Digest hash(ObjectStorage storage, String key, String revision) throws IOException {
        try (var input = storage.open(key, revision)) {
            return FileChecksumService.digest(input);
        }
    }

    private static void requireOwnership(MediaMigrationRun run, ObjectStorage.Metadata metadata) throws ObjectStorage.Failure {
        if (!run.getId().equals(metadata.migrationRunId())) {
            throw failure("TARGET_CONFLICT");
        }
    }

    private static String contentType(String value, String fallback) {
        if (value != null && !value.isBlank()) {
            return value;
        }
        return fallback == null || fallback.isBlank() ? "application/octet-stream" : fallback;
    }

    private static String mediaType(String contentType) {
        String value = contentType(contentType, null);
        int parameters = value.indexOf(';');
        return (parameters == -1 ? value : value.substring(0, parameters)).trim();
    }

    private void saveState(MediaMigrationEntry entry, MediaMigrationEntry.State state) {
        entry.setState(state);
        entry.setErrorCode(null);
        persist(entry);
    }

    private void persist(MediaMigrationEntry entry) {
        // Spring Data merges detached journal rows on each short transaction.
        entry.setVersion(entries.saveAndFlush(entry).getVersion());
    }

    private void attempt(MediaMigrationEntry entry, Work work) {
        if (entry.getState() == MediaMigrationEntry.State.FAILED) {
            entry.setState(entry.getRetryState());
            entry.setRetryState(null);
            persist(entry);
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                work.run();
                return;
            } catch (IOException e) {
                var storageFailure = e instanceof ObjectStorage.Failure classified ? classified : null;
                String code = storageFailure == null ? "STORAGE_IO" : storageFailure.code();
                entry.setErrorCode(code != null && code.matches("[A-Z0-9_]{1,64}") ? code : "STORAGE_FAILURE");
                if (entry.getErrorCode().endsWith("_CHECKSUM_MISMATCH")) {
                    entry.setChecksumMismatch(true);
                }
                if (entry.getState() == VERIFIED && (entry.getErrorCode().startsWith("TARGET_")
                        || entry.getErrorCode().startsWith("SOURCE_") || entry.getErrorCode().equals("OBJECT_CHANGED"))) {
                    entry.setState(COPIED);
                }
                if (attempt == MAX_ATTEMPTS || (storageFailure != null && !storageFailure.retryable())) {
                    entry.setRetryState(entry.getState());
                    entry.setState(MediaMigrationEntry.State.FAILED);
                    persist(entry);
                    return;
                }
                entry.setRetryCount(entry.getRetryCount() + 1);
                persist(entry);
                try {
                    Thread.sleep(100L << (attempt - 1));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Migration interrupted");
                }
            }
        }
    }

    private void scanEntries(UUID runId, Consumer<MediaMigrationEntry> visitor) {
        var page = entries.findByRunIdOrderByIdAsc(runId, PAGE);
        while (true) {
            page.forEach(visitor);
            if (!page.hasNext()) {
                return;
            }
            page = entries.findByRunIdAndIdGreaterThanOrderByIdAsc(runId,
                    page.getContent().get(page.getNumberOfElements() - 1).getId(), PAGE);
        }
    }

    private Report report(MediaMigrationRun run, Instant startedAt) {
        var counts = new ReportCounts();
        scanEntries(run.getId(), counts::accept);
        return new Report(run.getId(), run.getWorkspaceId(), MinioSourceStorage.ALIAS,
                run.getSourceProvider(), run.getSourceBucket(), run.getTargetAlias(),
                run.getTargetProvider(), run.getTargetBucket(),
                run.getStartedAt(), Duration.between(startedAt, Instant.now()).toMillis(), counts.total,
                counts.inventoried, counts.copied, counts.verified, counts.activated, counts.rolledBack,
                counts.errors, counts.unprocessed, counts.retries, counts.mismatches, Map.copyOf(counts.codes));
    }

    private static final class ReportCounts {
        long total, inventoried, copied, verified, activated, rolledBack, errors, unprocessed, retries, mismatches;
        final Map<String, Long> codes = new TreeMap<>();

        void accept(MediaMigrationEntry entry) {
            var state = effectiveState(entry);
            total++;
            if (state.ordinal() >= INVENTORIED.ordinal()) inventoried++;
            if (state.ordinal() >= COPIED.ordinal()) copied++;
            if (state.ordinal() >= VERIFIED.ordinal()) verified++;
            if (state == ACTIVATED) activated++;
            if (state == ROLLED_BACK) rolledBack++;
            if (entry.getErrorCode() != null) {
                errors++;
                codes.merge(entry.getErrorCode(), 1L, Long::sum);
            }
            if (state.ordinal() < VERIFIED.ordinal() && entry.getErrorCode() == null) unprocessed++;
            retries += entry.getRetryCount();
            if (entry.isChecksumMismatch()) mismatches++;
        }
    }

    private static MediaMigrationEntry.State effectiveState(MediaMigrationEntry entry) {
        return entry.getState() == MediaMigrationEntry.State.FAILED ? entry.getRetryState() : entry.getState();
    }

    private static ObjectStorage.Failure failure(String code) {
        return new ObjectStorage.Failure(code, false);
    }

    @FunctionalInterface
    private interface Work {
        void run() throws IOException;
    }
}
