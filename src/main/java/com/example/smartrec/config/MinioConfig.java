package com.example.smartrec.config;

import io.minio.MinioClient;
import okhttp3.OkHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

@Configuration
public class MinioConfig {

    @Value("${minio.endpoint}")
    private String endpoint;

    @Value("${minio.public-endpoint:${minio.endpoint}}")
    private String publicEndpoint;

    @Value("${minio.access-key}")
    private String accessKey;

    @Value("${minio.secret-key}")
    private String secretKey;

    @Value("${minio.http.connect-timeout-ms:10000}")
    private long connectTimeoutMs;

    @Value("${minio.http.read-timeout-ms:10000}")
    private long readTimeoutMs;

    @Value("${minio.http.write-timeout-ms:10000}")
    private long writeTimeoutMs;

    /**
     * Dùng chung một HTTP client cho cả hai MinIO client để mọi yêu cầu lưu trữ đối tượng
     * đều có giới hạn thời gian kết nối/đọc/ghi, bao gồm yêu cầu kiểm tra tình trạng.
     */
    @Bean("minioHttpClient")
    public OkHttpClient minioHttpClient() {
        return new OkHttpClient.Builder()
                .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(writeTimeoutMs, TimeUnit.MILLISECONDS)
                .build();
    }

    /** Client dùng endpoint nội bộ để đọc/ghi object và kiểm tra bucket. */
    @Bean
    public MinioClient minioClient(OkHttpClient minioHttpClient) {
        return MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .httpClient(minioHttpClient)
                .build();
    }

    /** Client dùng endpoint công khai khi tạo URL phát media cho ứng dụng bên ngoài. */
    @Bean
    public MinioClient playbackMinioClient(OkHttpClient minioHttpClient) {
        return MinioClient.builder()
                .endpoint(publicEndpoint)
                .credentials(accessKey, secretKey)
                .httpClient(minioHttpClient)
                .build();
    }
}
