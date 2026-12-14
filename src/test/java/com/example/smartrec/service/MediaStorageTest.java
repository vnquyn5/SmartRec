package com.example.smartrec.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.entity.MediaFileStatus;
import com.example.smartrec.exception.MinioOperationException;
import com.example.smartrec.repository.MediaFileRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.service.impl.TrashServiceImpl;
import com.example.smartrec.service.storage.MediaStorage;
import com.example.smartrec.service.storage.ObjectStorage;
import com.example.smartrec.service.storage.StorageLocations;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MediaStorageTest {
    @Test
    void routesReadPlaybackProcessingLookupAndPurgeToTheConfiguredLocation() throws Exception {
        MinioService legacy = mock(MinioService.class);
        ObjectStorage target = mock(ObjectStorage.class);
        when(target.location()).thenReturn(new ObjectStorage.Location("target", "test-double", "bucket"));
        when(target.open("object", null)).thenReturn(new ByteArrayInputStream(new byte[] {42}));
        when(target.stat("object")).thenReturn(Optional.of(new ObjectStorage.Metadata(1, "audio/mpeg", "v1", null)));
        when(target.signGet("object", 30, false)).thenReturn("browser-test-value");
        when(target.signGet("object", 15, true)).thenReturn("worker-test-value");
        MediaStorage storage = new MediaStorage(legacy, new StorageLocations(List.of(target)));
        MediaFile media = MediaFile.builder().object_key("object").storageLocation("target").build();

        try (var stream = storage.open(media)) {
            assertEquals(42, stream.read());
        }
        assertTrue(storage.exists(media));
        assertEquals("browser-test-value", storage.playback(media, 30));
        assertEquals("worker-test-value", storage.workerDownload(media, 15));
        storage.delete(media);
        verify(target).delete("object");
        verifyNoInteractions(legacy);
    }

    @Test
    void neverFallsBackToSourceWhenTheLocationIsUnknown() {
        MinioService legacy = mock(MinioService.class);
        MediaStorage storage = new MediaStorage(legacy, new StorageLocations(List.of()));
        MediaFile media = MediaFile.builder().object_key("object").storageLocation("unconfigured").build();
        assertThrows(IllegalArgumentException.class, () -> storage.open(media));
        assertThrows(MinioOperationException.class, () -> storage.workerDownload(media, 15));
        assertThrows(IllegalArgumentException.class, () -> storage.delete(media));
        verifyNoInteractions(legacy);
    }

    @Test
    void scheduledPurgeReadsCurrentLocationAndSkipsRestoredMedia() throws Exception {
        MinioService legacy = mock(MinioService.class);
        ObjectStorage target = mock(ObjectStorage.class);
        when(target.location()).thenReturn(new ObjectStorage.Location("target", "test-double", "bucket"));
        MediaFileRepository mediaFiles = mock(MediaFileRepository.class);
        MediaStorage storage = new MediaStorage(legacy, new StorageLocations(List.of(target)));
        TrashServiceImpl trash = new TrashServiceImpl(mediaFiles, mock(MeetingRepository.class),
                mock(UserRepository.class), storage);
        var id = UUID.randomUUID();
        var now = Instant.now();
        var media = MediaFile.builder().id(id).object_key("object").storageLocation("target")
                .status(MediaFileStatus.UPLOADED).build();
        when(mediaFiles.findOneById(id)).thenReturn(Optional.of(media));
        assertFalse(trash.purgeExpired(id, now));

        media.setStatus(MediaFileStatus.TRASHED);
        media.setPurge_at(now.minusSeconds(1));
        assertTrue(trash.purgeExpired(id, now));
        var ordered = org.mockito.Mockito.inOrder(target, mediaFiles);
        ordered.verify(target).delete("object");
        ordered.verify(mediaFiles).delete(media);
        verifyNoInteractions(legacy);
    }
}
