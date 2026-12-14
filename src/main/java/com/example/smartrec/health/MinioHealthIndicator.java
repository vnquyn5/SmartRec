package com.example.smartrec.health;

import io.minio.BucketExistsArgs;
import io.minio.MinioClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/** Kiểm tra MinIO có thể truy cập được và các bucket backend đang dùng có tồn tại hay không. */
@Component("minioHealthIndicator")
public class MinioHealthIndicator implements HealthIndicator {

    private final MinioClient minioClient;
    private final String mediaBucket;
    private final String slideBucket;

    /**
     * Nhận MinIO client đang dùng trong ứng dụng và tên hai bucket được cấu hình.
     * Việc kiểm tra không tự tạo bucket để tránh thay đổi storage ngoài ý muốn.
     */
    public MinioHealthIndicator(
            @Qualifier("minioClient") MinioClient minioClient,
            @Value("${minio.bucket-name}") String mediaBucket,
            @Value("${minio.slide-bucket-name}") String slideBucket) {
        this.minioClient = minioClient;
        this.mediaBucket = mediaBucket;
        this.slideBucket = slideBucket;
    }

    @Override
    public Health health() {
        try {
            // Cả bucket media và bucket slide đều cần tồn tại để chức năng lưu trữ sẵn sàng.
            if (!bucketExists(mediaBucket) || !bucketExists(slideBucket)) {
                return Health.down()
                        .withDetail("reason", "A configured MinIO bucket is unavailable")
                        .build();
            }
            return Health.up().build();
        } catch (Exception exception) {
            // Không đưa exception hoặc địa chỉ nội bộ MinIO vào phản hồi của endpoint health.
            return Health.down()
                    .withDetail("reason", "MinIO could not be reached")
                    .build();
        }
    }

    /** Chỉ gọi API kiểm tra tồn tại; không tạo, xóa hoặc ghi object/bucket. */
    private boolean bucketExists(String bucket) throws Exception {
        return minioClient.bucketExists(
                BucketExistsArgs.builder().bucket(bucket).build());
    }
}
