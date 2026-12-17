package com.example.smartrec.service.impl;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.model.dto.MinioObjectSummary;
import com.example.smartrec.service.MinioService;

import io.minio.BucketExistsArgs;
import io.minio.ComposeObjectArgs;
import io.minio.ComposeSource;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import io.minio.messages.Item;
import jakarta.annotation.PostConstruct;

@Service
public class MinioServiceImpl implements MinioService {
    private static final Logger log = LoggerFactory.getLogger(MinioServiceImpl.class);
    private static final int MAX_COMPOSE_SOURCES_PER_REQUEST = 500;

    private final MinioClient minioClient;
    private final MinioClient playbackMinioClient;

    @Value("${minio.bucket-name}")
    private String bucket;

    @Value("${minio.playback-url-expiry-seconds:900}")
    private int defaultPresignExpirySeconds;

    public MinioServiceImpl(
            @Qualifier("minioClient") MinioClient minioClient,
            @Qualifier("playbackMinioClient") MinioClient playbackMinioClient) {
        this.minioClient = minioClient;
        this.playbackMinioClient = playbackMinioClient;
    }

    @PostConstruct
    public void initBucket() {
        try {
            boolean isExist = minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
            if (!isExist) {
                minioClient.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                System.out.println("Đã tự động tạo bucket trên MinIO: " + bucket);
            } else {
                System.out.println("Bucket " + bucket + " đã tồn tại sẵn trên MinIO.");
            }
        } catch (Exception e) {
            throw new RuntimeException("Lỗi khi kiểm tra/tạo bucket trên MinIO", e);
        }
    }

    @Override
    public void upLoad(MultipartFile file, String objectKey) throws Exception {
        long startedAtNanos = System.nanoTime();
        log.debug(
                "MinIO putObject start bucket={}, objectKey={}, sizeBytes={}, contentType={}",
                bucket,
                objectKey,
                file.getSize(),
                file.getContentType());
        minioClient.putObject(
                PutObjectArgs.builder()
                        .bucket(bucket)
                        .object(objectKey)
                        .stream(file.getInputStream(), file.getSize(), -1)
                        .contentType(file.getContentType())
                        .build());
        log.debug(
                "MinIO putObject finish bucket={}, objectKey={}, elapsedMs={}",
                bucket,
                objectKey,
                elapsedMs(startedAtNanos));
    }

    @Override
    public String presignPutObject(String objectKey, int expirySeconds) throws Exception {
        // The browser follows this URL outside the backend's private Docker network.
        return playbackMinioClient.getPresignedObjectUrl(
                GetPresignedObjectUrlArgs.builder()
                        .method(Method.PUT)
                        .bucket(bucket)
                        .object(objectKey)
                        .expiry(expirySeconds, TimeUnit.SECONDS)
                        .build());
    }

    @Override
    public String presignGetObject(String objectKey, int expirySeconds) throws Exception {
        return playbackMinioClient.getPresignedObjectUrl(
                GetPresignedObjectUrlArgs.builder()
                        .method(Method.GET)
                        .bucket(bucket)
                        .object(objectKey)
                        .expiry(expirySeconds, TimeUnit.SECONDS)
                        .build());
    }

    @Override
    public String presignDownloadObject(String objectKey, int expirySeconds, String downloadFileName) throws Exception {
        String safeName = (downloadFileName == null || downloadFileName.isBlank())
                ? "meeting-file"
                : downloadFileName.replaceAll("[\\r\\n\"]", "_");
        String contentDisposition = ContentDisposition.attachment()
                .filename(safeName, StandardCharsets.UTF_8)
                .build()
                .toString();
        return playbackMinioClient.getPresignedObjectUrl(
                GetPresignedObjectUrlArgs.builder()
                        .method(Method.GET)
                        .bucket(bucket)
                        .object(objectKey)
                        .expiry(expirySeconds, TimeUnit.SECONDS)
                        .extraQueryParams(Map.of("response-content-disposition", contentDisposition))
                        .build());
    }

    @Override
    public long getObjectSize(String objectKey) throws Exception {
        StatObjectResponse stat = minioClient.statObject(
                StatObjectArgs.builder()
                        .bucket(bucket)
                        .object(objectKey)
                        .build());
        return stat.size();
    }

    @Override
    public void delete(String objectKey) throws Exception {
        minioClient.removeObject(
                RemoveObjectArgs.builder()
                        .bucket(bucket)
                        .object(objectKey)
                        .build());
    }

    @Override
    public InputStream getObject(String objectKey) throws Exception {
        return minioClient.getObject(
                GetObjectArgs.builder()
                        .bucket(bucket)
                        .object(objectKey)
                        .build());
    }

    @Override
    public boolean objectExists(String objectKey) {
        try {
            minioClient.statObject(
                    StatObjectArgs.builder()
                            .bucket(bucket)
                            .object(objectKey)
                            .build());
            return true;
        } catch (ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code())
                    || "NoSuchObject".equals(e.errorResponse().code())) {
                return false;
            }
            logMinioError("Failed to stat object", objectKey, e);
            return false;
        } catch (Exception e) {
            log.error("Failed to stat object. bucket={}, object={}", bucket, objectKey, e);
            return false;
        }
    }

    @Override
    public void composeObjects(String finalObjectKey, List<String> chunkObjectKeys) throws Exception {
        long startedAtNanos = System.nanoTime();
        if (chunkObjectKeys == null || chunkObjectKeys.isEmpty()) {
            throw new IllegalArgumentException("chunkObjectKeys must not be empty");
        }

        log.info(
                "[chunked-merge] compose prepare bucket={}, finalObjectKey={}, sourceCount={}, firstSource={}, lastSource={}",
                bucket,
                finalObjectKey,
                chunkObjectKeys.size(),
                chunkObjectKeys.get(0),
                chunkObjectKeys.get(chunkObjectKeys.size() - 1));

        List<String> composeSources = chunkObjectKeys;
        List<String> intermediateObjects = new ArrayList<>();
        try {
            if (chunkObjectKeys.size() > MAX_COMPOSE_SOURCES_PER_REQUEST) {
                composeSources = composeIntermediateObjects(finalObjectKey, chunkObjectKeys, intermediateObjects);
            }

            log.info(
                    "[chunked-merge] final compose start bucket={}, finalObjectKey={}, sourceCount={}",
                    bucket,
                    finalObjectKey,
                    composeSources.size());
            long finalComposeStartedAt = System.nanoTime();
            compose(finalObjectKey, composeSources);
            log.info(
                    "[chunked-merge] final compose end bucket={}, finalObjectKey={}, sourceCount={}, elapsedMs={}, totalElapsedMs={}",
                    bucket,
                    finalObjectKey,
                    composeSources.size(),
                    elapsedMs(finalComposeStartedAt),
                    elapsedMs(startedAtNanos));
            if (!objectExists(finalObjectKey)) {
                throw new IllegalStateException("Final object was not found after MinIO compose: " + finalObjectKey);
            }
        } catch (ErrorResponseException e) {
            logMinioError("MinIO compose failed", finalObjectKey, e);
            throw e;
        } catch (Exception e) {
            log.error(
                    "MinIO compose failed. bucket={}, finalObjectKey={}, sourceCount={}",
                    bucket,
                    finalObjectKey,
                    chunkObjectKeys.size(),
                    e);
            throw e;
        } finally {
            for (String intermediateObject : intermediateObjects) {
                try {
                    long deleteStartedAt = System.nanoTime();
                    delete(intermediateObject);
                    log.info(
                            "Deleted intermediate compose object. bucket={}, object={}, elapsedMs={}",
                            bucket,
                            intermediateObject,
                            elapsedMs(deleteStartedAt));
                } catch (Exception e) {
                    log.warn(
                            "Could not delete intermediate compose object. bucket={}, object={}",
                            bucket,
                            intermediateObject,
                            e);
                }
            }
        }
    }

    private List<String> composeIntermediateObjects(
            String finalObjectKey,
            List<String> chunkObjectKeys,
            List<String> intermediateObjects) throws Exception {
        List<String> composedSources = new ArrayList<>();
        int batchNumber = 0;
        for (int start = 0; start < chunkObjectKeys.size(); start += MAX_COMPOSE_SOURCES_PER_REQUEST) {
            int end = Math.min(start + MAX_COMPOSE_SOURCES_PER_REQUEST, chunkObjectKeys.size());
            List<String> batch = chunkObjectKeys.subList(start, end);
            String intermediateObjectKey = finalObjectKey + ".compose_part_" + batchNumber;

            if (batch.size() == 1) {
                composedSources.add(batch.get(0));
                continue;
            }

            int batchLabel = batchNumber + 1;
            log.info(
                    "[chunked-merge] batch{} start bucket={}, object={}, sourceRange={}..{}, sourceCount={}",
                    batchLabel,
                    bucket,
                    intermediateObjectKey,
                    start,
                    end - 1,
                    batch.size());

            long batchStartedAt = System.nanoTime();
            compose(intermediateObjectKey, batch);
            log.info(
                    "[chunked-merge] batch{} end bucket={}, object={}, sourceRange={}..{}, sourceCount={}, elapsedMs={}",
                    batchLabel,
                    bucket,
                    intermediateObjectKey,
                    start,
                    end - 1,
                    batch.size(),
                    elapsedMs(batchStartedAt));
            if (!objectExists(intermediateObjectKey)) {
                throw new IllegalStateException(
                        "Intermediate object was not found after MinIO compose: " + intermediateObjectKey);
            }
            intermediateObjects.add(intermediateObjectKey);
            composedSources.add(intermediateObjectKey);
            batchNumber++;
        }
        return composedSources;
    }

    private void compose(String targetObjectKey, List<String> sourceObjectKeys) throws Exception {
        long startedAtNanos = System.nanoTime();
        List<ComposeSource> sources = sourceObjectKeys.stream()
                .map(objectKey -> ComposeSource.builder()
                        .bucket(bucket)
                        .object(objectKey)
                        .build())
                .toList();

        minioClient.composeObject(
                ComposeObjectArgs.builder()
                        .bucket(bucket)
                        .object(targetObjectKey)
                        .sources(sources)
                        .build());
        log.info(
                "MinIO composeObject call finished. bucket={}, targetObjectKey={}, sourceCount={}, elapsedMs={}",
                bucket,
                targetObjectKey,
                sourceObjectKeys.size(),
                elapsedMs(startedAtNanos));
    }

    private void logMinioError(String message, String objectKey, ErrorResponseException e) {
        log.error(
                "{}. bucket={}, object={}, errorCode={}, httpStatus={}, requestId={}, hostId={}, message={}",
                message,
                bucket,
                objectKey,
                e.errorResponse().code(),
                e.response() != null ? e.response().code() : null,
                e.errorResponse().requestId(),
                e.errorResponse().hostId(),
                e.errorResponse().message(),
                e);
    }

    private long elapsedMs(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000;
    }

    @Override
    public InputStream downloadObject(String objectKey){
        try {
            // goi mini cline de lay object/file tu mini
            return minioClient.getObject(GetObjectArgs.builder()
                                                      .bucket(bucket)
                                                      .object(objectKey)
                                                      .build()
        );
        } catch (Exception e) {
           throw new BusinessException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "ERR_MINIO_UNAVAILABLE",
                "Không thể đọc file từ MinIO"
        );
        }
    }
    @Override
    public void upLoadToBucket(MultipartFile file, String bucketName, String objectKey) {
        boolean exist;

        try {
            exist = minioClient.bucketExists(
                    BucketExistsArgs.builder()
                            .bucket(bucketName)
                            .build());

        } catch (Exception e) {
            throw new BusinessException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "MINIO_UNAVAILABLE",
                    "Không thể kiểm tra Bucket trên MinIO");
        }

        if (!exist) {
            throw new BusinessException(
                    HttpStatus.NOT_FOUND,
                    "BUCKET_NOT_FOUND",
                    "Bucket không tồn tại " + bucketName);
        }

        try {
            minioClient.putObject(// thuc hien upload file len Mini
                    PutObjectArgs.builder() // tao cau hinh yeu cau cho upload
                            .bucket(bucketName)
                            .object(objectKey)
                            .stream(file.getInputStream(), file.getSize(), -1)// lay luong doc noi dung file
                            .contentType(// thiet lap kieu noi dung file
                                    file.getContentType() != null// kiem tra xem mime type co ton tai khong
                                            ? file.getContentType()
                                            : "application/octet-stream")// khong co thi dung kieu nhi phan mac dinh
                            .build());

        } catch (Exception e) {
            throw new BusinessException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "MINIO_UPLOAD_FAILED",
                    "Không thể upload file lên MinIO");
        }
    }

    @Override
    public String getBucketName() {
        return bucket;
    }

    @Override
    public boolean isBucketHealthy() {
        try {
            return minioClient.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
        } catch (Exception ex) {
            log.warn("MinIO bucket health check failed. bucket={}", bucket, ex);
            return false;
        }
    }

    @Override
    public boolean objectExists(String bucketName, String objectKey) {
        try {
            minioClient.statObject(// Gửi yêu cầu lấy metadata của object từ MinIO
                    StatObjectArgs.builder()// Tạo cấu hình cho yêu cầu kiểm tra object
                            .bucket(bucketName)
                            .object(objectKey)
                            .build());
            return true;
        } catch (ErrorResponseException e) {
            String code = e.errorResponse().code(); // lay ma tu mini tra ve
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code)) {// Kiểm tra lỗi không tìm thấy khóa object
                                                                          // hoac loi khong tim thay object
                return false;
            }
            throw new BusinessException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "MINIO_CHECK_FAILED",
                    "Không thể kiểm tra object trên MinIO");
        } catch (Exception e) {
            throw new BusinessException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "MINIO_UNAVAILABLE",
                    "Không thể kết nối hoặc kiểm tra object trên MinIO");
        }
    }

    @Override
    public InputStream getObject(String bucketName, String objectKey) {
        try {
            return minioClient.getObject(
                    GetObjectArgs.builder() // tao cau hinh lay object
                            .bucket(bucketName)
                            .object(objectKey)
                            .build());
        } catch (ErrorResponseException e) {
            String code = e.errorResponse().code(); // lay ma tu mini tra ve
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code)) {// Kiểm tra lỗi không tìm thấy khóa object
                                                                          // hoac loi khong tim thay object
                throw new BusinessException(
                        HttpStatus.NOT_FOUND,
                        "OBJECT_NOT_FOUND",
                        "Object không tồn tại: " + objectKey);
            }
            throw new BusinessException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "MINIO_GET_OBJECT_FAILED",
                    "Không thể lấy object từ MinIO");
        } catch (Exception e) {
            throw new BusinessException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "MINIO_UNAVAILABLE",
                    "Không thể kết nối hoặc kiểm tra object trên MinIO");
        }
    }

    @Override
    public void delete(
            String bucketName,
            String objectKey) throws Exception {

        minioClient.removeObject(
                RemoveObjectArgs.builder()
                        .bucket(bucketName)
                        .object(objectKey)
                        .build());
    }

    @Override
    public String presignGetObject(String bucketName, String objectKey) {
        int ttl = defaultPresignExpirySeconds > 0 ? defaultPresignExpirySeconds : 900;
        return presignGetObject(bucketName, objectKey, ttl);
    }

    @Override
    public String presignGetObject(String bucketName, String objectKey, int expirySeconds) {
        try {
            // Gọi MinIO SDK để tạo URL có chữ ký cho phép đọc object
            return playbackMinioClient.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()// Bắt đầu xây dựng cấu hình tạo presigned URL
                            .method(Method.GET)// Chỉ định HTTP GET: dùng để lấy nội dung ảnh
                            .bucket(bucketName)
                            .object(objectKey)
                            .expiry(expirySeconds, TimeUnit.SECONDS)
                            .build());
        } catch (Exception e) {
            throw new BusinessException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "MINIO_UNAVAILABLE",
                    "Không thể tạo URL truy cập ảnh slide trên MinIO");
        }
    }

    @Override
    public List<MinioObjectSummary> listObjectsSummary(int maxObjects) throws Exception {
        int limit = maxObjects <= 0 ? 5000 : maxObjects;
        List<MinioObjectSummary> summaries = new ArrayList<>();
        Iterable<Result<Item>> results = minioClient.listObjects(
                ListObjectsArgs.builder()
                        .bucket(bucket)
                        .recursive(true)
                        .build());
        for (Result<Item> result : results) {
            if (summaries.size() >= limit) {
                break;
            }
            Item item = result.get();
            if (item.isDir()) {
                continue;
            }
            summaries.add(new MinioObjectSummary(
                    item.objectName(),
                    item.size(),
                    item.lastModified() != null ? item.lastModified().toInstant() : null,
                    item.etag()));
        }
        return summaries;
    }
}
