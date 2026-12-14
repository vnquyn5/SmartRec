package com.example.smartrec.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

class GpuHealthIndicatorTest {

    @Test
    void reportsUnknownUntilAiServiceProvidesGpuStatus() {
        // Xác nhận backend không tự định nghĩa hợp đồng GPU khi AI Service chưa cung cấp trường tương ứng.
        var health = new GpuHealthIndicator().health();

        assertEquals(Status.UNKNOWN, health.getStatus());
        assertTrue(health.getDetails().get("reason").toString().contains("does not report GPU status"));
    }
}
