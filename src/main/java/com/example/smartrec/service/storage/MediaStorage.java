package com.example.smartrec.service.storage;

import com.example.smartrec.entity.MediaFile;
import com.example.smartrec.exception.MinioOperationException;
import com.example.smartrec.service.MinioService;
import java.io.InputStream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class MediaStorage {
    private final MinioService minio;
    private final StorageLocations locations;

    public InputStream open(MediaFile media) throws Exception {
        String key = media.getObject_key();
        return media.getStorageLocation() == null ? minio.getObject(key) : target(media).open(key, null);
    }

    public boolean exists(MediaFile media) {
        try {
            String key = media.getObject_key();
            return media.getStorageLocation() == null ? minio.objectExists(key) : target(media).stat(key).isPresent();
        } catch (Exception e) {
            throw new MinioOperationException("MEDIA_STORAGE_UNAVAILABLE", "Media storage could not be reached", null);
        }
    }

    public String playback(MediaFile media, int ttlSeconds) throws Exception {
        String key = media.getObject_key();
        return media.getStorageLocation() == null ? minio.presignGetObject(key, ttlSeconds)
                : target(media).signGet(key, ttlSeconds, false);
    }

    public String workerDownload(MediaFile media, int ttlSeconds) {
        try {
            return target(media).signGet(media.getObject_key(), ttlSeconds, true);
        } catch (Exception e) {
            throw new MinioOperationException("MEDIA_STORAGE_UNAVAILABLE", "Media storage could not sign worker download", null);
        }
    }

    public void delete(MediaFile media) throws Exception {
        if (media.getStorageLocation() == null) {
            minio.delete(media.getObject_key());
        } else {
            target(media).delete(media.getObject_key());
        }
    }

    private ObjectStorage target(MediaFile media) {
        return locations.require(media.getStorageLocation());
    }
}
