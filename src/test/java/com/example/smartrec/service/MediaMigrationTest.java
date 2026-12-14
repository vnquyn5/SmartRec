package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaMigrationEntry;
import com.example.smartrec.entity.MediaMigrationRun;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MediaMigrationEntryRepository;
import com.example.smartrec.repository.MediaMigrationRunRepository;
import com.example.smartrec.service.storage.MediaMigration;
import com.example.smartrec.service.storage.MediaMigration.Operation;
import com.example.smartrec.service.storage.ObjectStorage;
import com.example.smartrec.service.storage.StorageLocations;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class MediaMigrationTest {
    private static final byte[] CONTENT = "migration test".getBytes(StandardCharsets.UTF_8);
    private static final String KEY = "original/key";
    private final MediaFileRepository media = mock(MediaFileRepository.class);
    private final JobRepository jobs = mock(JobRepository.class);
    private final MediaMigrationRunRepository runs = mock(MediaMigrationRunRepository.class);
    private final MediaMigrationEntryRepository entries = mock(MediaMigrationEntryRepository.class);
    private final TransactionTemplate transaction = mock(TransactionTemplate.class);
    private final Map<UUID, MediaMigrationEntry> journal = new HashMap<>();
    private final MemoryStorage source = new MemoryStorage("source");
    private final MemoryStorage target = new MemoryStorage("target");
    private final UUID runId = UUID.randomUUID();
    private final UUID workspace = UUID.randomUUID();
    private final UUID mediaId = UUID.randomUUID();
    private final MediaMigration.Scope scope = new MediaMigration.Scope(runId, workspace, Set.of(mediaId), "target");
    private final MediaFile row = MediaFile.builder().id(mediaId).workspace_id(workspace).object_key(KEY)
            .file_size_bytes((long) CONTENT.length).mime_type("audio/mpeg").status("UPLOADED").rowVersion(0L).build();
    private MediaMigrationRun run;
    private MediaMigration service;

    @BeforeEach
    void setUp() {
        service = new MediaMigration(media, jobs, runs, entries, new StorageLocations(List.of(source, target)), transaction);
        source.store(CONTENT, null);
        when(media.findById(mediaId)).thenReturn(Optional.of(row));
        when(media.findOneById(mediaId)).thenReturn(Optional.of(row));
        doAnswer(call -> {
            row.setRowVersion(row.getRowVersion() + 1);
            return null;
        }).when(media).flush();
        when(media.countObjectKeyReferences(KEY)).thenReturn(1L);
        when(runs.findById(runId)).thenAnswer(call -> Optional.ofNullable(run));
        when(runs.findOneById(runId)).thenAnswer(call -> Optional.ofNullable(run));
        when(runs.saveAndFlush(any())).thenAnswer(call -> {
            run = call.getArgument(0);
            return run;
        });
        when(entries.findByRunIdAndMediaId(eq(runId), any()))
                .thenAnswer(call -> Optional.ofNullable(journal.get(call.getArgument(1))));
        when(entries.findByRunIdOrderByIdAsc(eq(runId), any()))
                .thenAnswer(call -> new SliceImpl<>(List.copyOf(journal.values())));
        when(entries.save(any())).thenAnswer(call -> {
            MediaMigrationEntry entry = call.getArgument(0);
            journal.put(entry.getMediaId(), entry);
            return entry;
        });
        when(entries.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));
        when(transaction.execute(any())).thenAnswer(call -> {
            TransactionCallback<?> callback = call.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });
        doAnswer(call -> {
            Consumer<TransactionStatus> callback = call.getArgument(0);
            callback.accept(new SimpleTransactionStatus());
            return null;
        }).when(transaction).executeWithoutResult(any());
    }

    @Test
    void copiesAndVerifiesBeforeActivationThenRollsBackWithoutChangingIdentity() {
        assertEquals(1, execute(Operation.INVENTORY).inventoried());
        assertEquals(1, execute(Operation.COPY).verified());
        assertEquals(1, execute(Operation.VERIFY).verified());
        assertEquals(runId, target.metadata.migrationRunId());
        assertEquals((long) CONTENT.length, journal.get(mediaId).getExpectedSize());
        assertEquals("ecc64ba5d7a198af0b4894caeeb43f7578af4caa44a69b71dc4b0f2b35a9448c",
                journal.get(mediaId).getSourceSha256());
        assertNull(row.getChecksumSha256());
        assertNull(row.getStorageLocation());
        assertEquals(1, execute(Operation.ACTIVATE).activated());
        assertEquals("target", row.getStorageLocation());
        assertEquals(row.getRowVersion(), journal.get(mediaId).getActivatedVersion());
        assertEquals(mediaId, row.getId());
        assertEquals(KEY, row.getObject_key());
        assertEquals(1, execute(Operation.ROLLBACK).rolledBack());
        assertEquals(1, execute(Operation.ROLLBACK).rolledBack());
        assertNull(row.getStorageLocation());
        assertEquals(0, source.deletes + target.deletes);
    }

    @Test
    void rejectsSharedKeysAndOutOfScopeRowsBeforeTouchingStorage() {
        when(media.countObjectKeyReferences(KEY)).thenReturn(2L);
        assertEquals(Map.of("SHARED_OR_CHANGED_KEY", 1L), execute(Operation.INVENTORY).errorsByCode());
        assertEquals(0, target.creates);
        row.setWorkspace_id(UUID.randomUUID());
        assertEquals(Map.of("MISSING_OR_OUT_OF_SCOPE", 1L), execute(Operation.COPY).errorsByCode());
        assertEquals(0, source.reads);
        assertNull(row.getStorageLocation());
    }

    @Test
    void workspaceInventoryContinuesFromTheLastIdOfThePreviousSlice() {
        var wholeWorkspace = new MediaMigration.Scope(runId, workspace, Set.of(), "target");
        var firstPage = new SliceImpl<>(List.of(row), PageRequest.of(0, 100), true);
        when(media.scanWorkspace(eq(workspace), any())).thenReturn(firstPage);
        when(media.scanWorkspaceAfter(eq(workspace), eq(mediaId), any())).thenReturn(new SliceImpl<>(List.of()));
        assertEquals(1, service.execute(Operation.INVENTORY, wholeWorkspace, false).inventoried());
        assertThrows(IllegalArgumentException.class, () -> service.execute(Operation.REPORT, scope, false));
    }

    @Test
    void handlesUncertainWriteThenResumesWithoutUploadingAgain() {
        target.timeoutAfterCreate = true;
        execute(Operation.INVENTORY);
        var report = execute(Operation.COPY);
        assertEquals(1, report.retries());
        assertEquals(1, report.verified());
        assertEquals(1, target.creates);
        var resumed = new MediaMigration(media, jobs, runs, entries,
                new StorageLocations(List.of(source, target)), transaction);
        assertEquals(1, resumed.execute(Operation.COPY, scope, false).verified());
        assertEquals(1, target.creates);
    }

    @Test
    void reconcilesAnObjectPublishedBeforeTheProcessStopped() {
        target.stopAfterCreate = true;
        execute(Operation.INVENTORY);
        assertThrows(IllegalStateException.class, () -> execute(Operation.COPY));
        assertEquals(MediaMigrationEntry.State.COPYING, journal.get(mediaId).getState());
        var resumed = new MediaMigration(media, jobs, runs, entries,
                new StorageLocations(List.of(source, target)), transaction);
        assertEquals(1, resumed.execute(Operation.COPY, scope, false).verified());
        assertEquals(1, target.creates);
    }

    @Test
    void retryAfterPartialTransferPublishesOnlyACompleteObject() {
        target.interruptFirstCopy = true;
        execute(Operation.INVENTORY);
        var report = execute(Operation.COPY);
        assertEquals(1, report.retries());
        assertEquals(1, report.verified());
        assertEquals(2, target.creates);
        assertEquals(CONTENT.length, target.metadata.size());
    }

    @Test
    void refusesForeignTargetEvenIfItsBytesMatch() {
        target.store(CONTENT, UUID.randomUUID());
        execute(Operation.INVENTORY);
        assertEquals(Map.of("TARGET_CONFLICT", 1L), execute(Operation.COPY).errorsByCode());
        assertEquals(0, execute(Operation.ACTIVATE).activated());
        assertEquals(0, target.creates + target.deletes);
    }

    @Test
    void detectsDatabaseChecksumMismatchWithoutCopy() {
        row.setChecksumSha256("0".repeat(64));
        execute(Operation.INVENTORY);
        assertEquals(Map.of("SOURCE_CHECKSUM_MISMATCH", 1L), execute(Operation.COPY).errorsByCode());
        assertEquals(0, target.creates);
        assertEquals(1, execute(Operation.REPORT).checksumMismatches());
    }

    @Test
    void blocksActivationIfVerifiedTargetWasReplaced() {
        execute(Operation.INVENTORY);
        execute(Operation.COPY);
        target.store(new byte[CONTENT.length], runId);
        var report = execute(Operation.ACTIVATE);
        assertEquals(Map.of("TARGET_CHECKSUM_MISMATCH", 1L), report.errorsByCode());
        assertEquals(0, report.verified());
        assertNull(row.getStorageLocation());
    }

    @Test
    void blocksRollbackIfSourceWasReplacedOrRunNoLongerOwnsTheRow() {
        execute(Operation.INVENTORY);
        execute(Operation.COPY);
        execute(Operation.ACTIVATE);
        source.store(new byte[CONTENT.length], null);
        assertEquals(Map.of("SOURCE_CHECKSUM_MISMATCH", 1L), execute(Operation.ROLLBACK).errorsByCode());
        source.store(CONTENT, null);
        row.setRowVersion(row.getRowVersion() + 1);
        assertEquals(Map.of("MEDIA_STATE_CHANGED_OR_INELIGIBLE", 1L), execute(Operation.ROLLBACK).errorsByCode());
        assertEquals("target", row.getStorageLocation());
    }

    @Test
    void verifiesEmptyObjectAndRejectsActivationWithoutSandboxConfirmationOrOnChangedRow() {
        row.setFile_size_bytes(0L);
        source.store(new byte[0], null);
        execute(Operation.INVENTORY);
        assertEquals(1, execute(Operation.COPY).verified());
        assertThrows(IllegalArgumentException.class, () -> service.execute(Operation.ACTIVATE, scope, false));
        MediaFile changed = MediaFile.builder().id(mediaId).workspace_id(workspace).status("TRASHED")
                .object_key(KEY).build();
        when(media.findOneById(mediaId)).thenReturn(Optional.of(changed));
        assertEquals(Map.of("MEDIA_STATE_CHANGED_OR_INELIGIBLE", 1L), execute(Operation.ACTIVATE).errorsByCode());
        assertNull(row.getStorageLocation());
    }

    @Test
    void reportsMissingSourceAndExhaustsTransientRetries() {
        org.junit.jupiter.api.Assertions.assertTrue(source.available());
        assertFalse(target.unavailable);
        source.metadata = null;
        assertEquals(Map.of("SOURCE_MISSING", 1L), execute(Operation.INVENTORY).errorsByCode());
        assertEquals(MediaMigrationEntry.State.FAILED, journal.get(mediaId).getState());
        assertEquals(MediaMigrationEntry.State.DISCOVERED, journal.get(mediaId).getRetryState());
        source.store(CONTENT, null);
        assertEquals(1, execute(Operation.INVENTORY).inventoried());
        target.unavailable = true;
        assertFalse(target.available());
        var report = execute(Operation.COPY);
        assertEquals(Map.of("STORAGE_IO", 1L), report.errorsByCode());
        assertEquals(MediaMigrationEntry.State.FAILED, journal.get(mediaId).getState());
        assertEquals(MediaMigrationEntry.State.INVENTORIED, journal.get(mediaId).getRetryState());
        assertEquals(2, report.retries());
        assertFalse(run.isRollbackRequested());
    }

    @Test
    void leavesTheVerifiedObjectRecoverableWhenActivationCannotOpenATransaction() {
        execute(Operation.INVENTORY);
        execute(Operation.COPY);
        doThrow(new DataAccessResourceFailureException("synthetic database outage")).when(transaction).execute(any());
        assertThrows(DataAccessResourceFailureException.class, () -> execute(Operation.ACTIVATE));
        assertNull(row.getStorageLocation());
        assertEquals(1, execute(Operation.REPORT).verified());
        assertEquals(0, target.deletes);
    }

    private MediaMigration.Report execute(Operation operation) {
        return service.execute(operation, scope, true);
    }

    private static final class MemoryStorage implements ObjectStorage {
        private final Location location;
        private byte[] content;
        private Metadata metadata;
        private boolean timeoutAfterCreate;
        private boolean stopAfterCreate;
        private boolean interruptFirstCopy;
        private boolean unavailable;
        private int reads;
        private int creates;
        private int deletes;

        MemoryStorage(String alias) {
            location = new Location(alias, "test-double", alias);
        }

        void store(byte[] bytes, UUID owner) {
            content = bytes.clone();
            metadata = new Metadata(content.length, "audio/mpeg", UUID.randomUUID().toString(), owner);
        }

        @Override public Location location() { return location; }
        @Override public boolean available() { return !unavailable; }
        @Override public boolean supportsCutover() { return true; }

        @Override
        public Optional<Metadata> stat(String key) throws IOException {
            if (unavailable) {
                throw new IOException("test outage");
            }
            return Optional.ofNullable(metadata);
        }

        @Override
        public InputStream open(String key, String revision) throws IOException {
            reads++;
            if (!metadata.revision().equals(revision)) {
                throw new Failure("OBJECT_CHANGED", false);
            }
            return new ByteArrayInputStream(content);
        }

        @Override
        public void create(String key, InputStream stream, long size, String mime, UUID owner) throws IOException {
            creates++;
            if (metadata != null) {
                throw new Failure("TARGET_CONFLICT", false);
            }
            if (interruptFirstCopy) {
                interruptFirstCopy = false;
                stream.read();
                throw new IOException("test connection lost before commit");
            }
            store(stream.readAllBytes(), owner);
            if (stopAfterCreate) {
                throw new IllegalStateException("synthetic process stop after commit");
            }
            if (timeoutAfterCreate) {
                throw new IOException("test connection lost after commit");
            }
        }

        @Override public String signGet(String key, int ttl, boolean worker) { throw new UnsupportedOperationException(); }
        @Override public void delete(String key) { deletes++; }
    }
}
