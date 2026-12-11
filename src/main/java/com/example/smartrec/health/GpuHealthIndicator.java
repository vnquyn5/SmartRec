package com.example.smartrec.health;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/** Để GPU ở UNKNOWN cho đến khi AI Team cung cấp hợp đồng trạng thái GPU cho backend. */
@Component("gpuHealthIndicator")
public class GpuHealthIndicator implements HealthIndicator {

    @Override
    public Health health() {
        // Không suy ra trạng thái GPU từ AI Service vì hợp đồng hiện tại không báo thông tin này.
        // Chỉ đổi UNKNOWN sau khi AI Team cung cấp hợp đồng GPU có thể xác minh được.
        return Health.unknown()
                .withDetail("reason", "The AI Service health contract does not report GPU status")
                .build();
    }
}
