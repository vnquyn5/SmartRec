package com.example.smartrec.service.storage;

import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class MinioSourceStorage implements ObjectStorage {
    public static final String ALIAS = "source";
    private final MinioClient client;
    private final MinioClient playbackClient;
    private final Location location;

    public MinioSourceStorage(@Qualifier("minioClient") MinioClient client,
            @Qualifier("playbackMinioClient") MinioClient playbackClient,
            @Value("${minio.bucket-name}") String bucket) {
        this.client = client;
        this.playbackClient = playbackClient;
        this.location = new Location(ALIAS, "MinIO", bucket);
    }

    @Override
    public Location location() {
        return location;
    }

    @Override
    public boolean available() throws IOException {
        try {
            return client.bucketExists(BucketExistsArgs.builder().bucket(location.bucket()).build());
        } catch (Exception e) {
            throw safeFailure(e);
        }
    }

    @Override
    public Optional<Metadata> stat(String key) throws IOException {
        try {
            var stat = client.statObject(StatObjectArgs.builder().bucket(location.bucket()).object(key).build());
            return Optional.of(new Metadata(stat.size(), stat.contentType(), stat.headers().get("ETag"), null));
        } catch (ErrorResponseException e) {
            String code = e.errorResponse().code();
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code)) {
                return Optional.empty();
            }
            throw safeFailure(e);
        } catch (Exception e) {
            throw safeFailure(e);
        }
    }

    @Override
    public InputStream open(String key, String revision) throws IOException {
        try {
            var args = GetObjectArgs.builder().bucket(location.bucket()).object(key);
            if (revision != null) {
                args.matchETag(revision);
            }
            return client.getObject(args.build());
        } catch (Exception e) {
            throw safeFailure(e);
        }
    }

    @Override
    public String signGet(String key, int ttlSeconds, boolean worker) throws IOException {
        try {
            return (worker ? client : playbackClient).getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .bucket(location.bucket()).object(key).method(Method.GET).expiry(ttlSeconds).build());
        } catch (Exception e) {
            throw safeFailure(e);
        }
    }

    @Override
    public void delete(String key) throws IOException {
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(location.bucket()).object(key).build());
        } catch (Exception e) {
            throw safeFailure(e);
        }
    }

    private Failure safeFailure(Exception exception) {
        if (exception instanceof ErrorResponseException response) {
            int status = response.response().code();
            return new Failure("MINIO_HTTP_" + status, status == 429 || status >= 500);
        }
        return new Failure("MINIO_OPERATION_FAILED", exception instanceof IOException);
    }
}
