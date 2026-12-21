package com.example.smartrec.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.minio.MinioClient;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class MinioServiceImplPresignTest {

    @Test
    void presignedUploadUsesTheBrowserReachableEndpoint() throws Exception {
        MinioClient internalClient = MinioClient.builder()
                .endpoint("http://minio:9000")
                .credentials("test-access", "test-secret")
                .region("us-east-1")
                .build();
        MinioClient publicClient = MinioClient.builder()
                .endpoint("https://storage.smartrec.example")
                .credentials("test-access", "test-secret")
                .region("us-east-1")
                .build();
        MinioServiceImpl service = new MinioServiceImpl(internalClient, publicClient);
        ReflectionTestUtils.setField(service, "bucket", "smartrec-media");

        String url = service.presignPutObject("test/object.bin", 300);

        assertThat(URI.create(url).getScheme()).isEqualTo("https");
        assertThat(URI.create(url).getHost()).isEqualTo("storage.smartrec.example");
    }
}
