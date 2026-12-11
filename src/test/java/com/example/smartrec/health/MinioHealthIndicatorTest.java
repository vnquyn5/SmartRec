package com.example.smartrec.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

class MinioHealthIndicatorTest {

    // Dùng MinioClient giả lập để xác minh bộ kiểm tra chỉ gọi bucketExists, không sửa kho lưu trữ.
    private final MinioClient minioClient = org.mockito.Mockito.mock(MinioClient.class);
    private final MinioHealthIndicator indicator =
            new MinioHealthIndicator(minioClient, "media", "slides");

    @Test
    void reportsUpWhenBothConfiguredBucketsAreAvailable() throws Exception {
        when(minioClient.bucketExists(any(BucketExistsArgs.class)))
                .thenReturn(true, true);

        assertEquals(Status.UP, indicator.health().getStatus());

        verify(minioClient, org.mockito.Mockito.times(2))
                .bucketExists(any(BucketExistsArgs.class));
        verifyNoMoreInteractions(minioClient);
    }

    @Test
    void reportsDownWhenAConfiguredBucketIsMissing() throws Exception {
        when(minioClient.bucketExists(any(BucketExistsArgs.class)))
                .thenReturn(true, false);

        assertEquals(Status.DOWN, indicator.health().getStatus());

        // Bucket thiếu thì thành phần DOWN; hai lần gọi chứng minh cả hai bucket được kiểm tra.
        verify(minioClient, org.mockito.Mockito.times(2))
                .bucketExists(any(BucketExistsArgs.class));
        verifyNoMoreInteractions(minioClient);
    }

    @Test
    void reportsDownWhenMinioCannotBeReached() throws Exception {
        when(minioClient.bucketExists(any(BucketExistsArgs.class)))
                .thenThrow(new IOException("private endpoint detail"));

        var health = indicator.health();

        assertEquals(Status.DOWN, health.getStatus());
        assertEquals("MinIO could not be reached", health.getDetails().get("reason"));
        // Chi tiết nhạy cảm từ exception không được đưa vào trường chi tiết của health response.
        org.junit.jupiter.api.Assertions.assertFalse(
                health.getDetails().toString().contains("private endpoint detail"));
        verify(minioClient).bucketExists(any(BucketExistsArgs.class));
        verifyNoMoreInteractions(minioClient);
    }
}
