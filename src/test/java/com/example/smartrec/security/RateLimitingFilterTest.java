package com.example.smartrec.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.bucket4j.TimeMeter;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Dùng đồng hồ giả để kiểm tra nạp lại token, dọn bucket và request đồng thời.
 */
class RateLimitingFilterTest {

    private static final String CLIENT_A = "192.0.2.1";
    private static final String CLIENT_B = "192.0.2.2";

    private final TestTimeMeter clock = new TestTimeMeter();

    @Test
    void refillsAllTwentyFiveTokensAtOneMinuteAndRoundsRetryAfterUp() throws Exception {
        RateLimitingFilter filter = filter(2);
        exhaust(filter, CLIENT_A);

        var firstRejection = request(filter, CLIENT_A);
        assertThat(firstRejection.getStatus()).isEqualTo(429);
        assertThat(firstRejection.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("60");

        // Còn nửa giây trước lúc nạp. Retry-After phải làm tròn lên một giây.
        clock.advance(Duration.ofMillis(59_500));
        var nearRefill = request(filter, CLIENT_A);
        assertThat(nearRefill.getStatus()).isEqualTo(429);
        assertThat(nearRefill.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("1");

        clock.advance(Duration.ofMillis(500));
        exhaust(filter, CLIENT_A);
        assertThat(request(filter, CLIENT_A).getStatus()).isEqualTo(429);
        assertThat(request(filter, CLIENT_B).getStatus()).isEqualTo(200);
    }

    @Test
    void equivalentIpv6AndIpv4MappedAddressesUseTheSameBucket() throws Exception {
        RateLimitingFilter filter = filter(2);
        exhaust(filter, "2001:db8::1");
        assertThat(request(filter, "2001:0DB8:0:0:0:0:0:1").getStatus()).isEqualTo(429);

        exhaust(filter, CLIENT_A);
        assertThat(request(filter, "::ffff:192.0.2.1").getStatus()).isEqualTo(429);
    }

    @Test
    void entryLimitPreservesActiveQuotasAndIdleBucketsMakeRoomForNewClients() throws Exception {
        RateLimitingFilter filter = filter(1);
        exhaust(filter, CLIENT_A);
        var overloaded = request(filter, CLIENT_B);
        assertThat(overloaded.getStatus()).isEqualTo(503);
        assertThat(overloaded.getHeader(HttpHeaders.RETRY_AFTER)).isNull();
        assertThat(request(filter, CLIENT_A).getStatus()).isEqualTo(429);

        // Bucket A hết hạn vì không được truy cập. B có thể lấy chỗ vừa trống.
        clock.advance(Duration.ofMinutes(2));
        assertThat(request(filter, CLIENT_B).getStatus()).isEqualTo(200);
        assertThat(request(filter, CLIENT_A).getStatus()).isEqualTo(503);
    }

    @Test
    void concurrentRequestsFromOneIpConsumeOnlyTwentyFiveTokens() throws Exception {
        RateLimitingFilter filter = filter(2);
        var pool = Executors.newFixedThreadPool(8);
        try {
            var calls = IntStream.range(0, 32)
                    .<Callable<Integer>>mapToObj(i -> () -> request(filter, CLIENT_A).getStatus()).toList();
            int allowed = 0;
            for (var result : pool.invokeAll(calls)) {
                int status = result.get();
                assertThat(status).isIn(200, 429);
                if (status == 200) {
                    allowed++;
                }
            }
            assertThat(allowed).isEqualTo(25);
        } finally {
            pool.shutdownNow();
        }
    }

    private RateLimitingFilter filter(int maxBuckets) {
        return new RateLimitingFilter(Jackson2ObjectMapperBuilder.json().build(), request -> null,
                request -> RateLimitPolicy.GENERAL, clock, maxBuckets);
    }

    private void exhaust(RateLimitingFilter filter, String ip) throws Exception {
        for (int i = 0; i < 25; i++) {
            assertThat(request(filter, ip).getStatus()).isEqualTo(200);
        }
    }

    private MockHttpServletResponse request(RateLimitingFilter filter, String ip) throws Exception {
        var request = new MockHttpServletRequest("GET", "/meetings");
        request.setRemoteAddr(ip);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> response.setStatus(200));
        return response;
    }

    private static final class TestTimeMeter implements TimeMeter {
        private long now;

        @Override
        public long currentTimeNanos() {
            return now;
        }

        @Override
        public boolean isWallClockBased() {
            return false;
        }

        void advance(Duration elapsed) {
            now += elapsed.toNanos();
        }
    }
}
