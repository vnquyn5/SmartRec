package com.example.smartrec.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.DefaultUriBuilderFactory;

class WorkerControlHealthIndicatorTest {

    @Test
    void reportsOnlyWorkerControlResponseAndKeepsCapacityUnknown() {
        RestTemplate restTemplate = restTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(requestTo("http://ai-engine/internal/monitoring/workers"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Internal-Token", "test-token"))
                .andRespond(withSuccess(
                        "{\"status\":\"RESPONDING\",\"workerSignal\":\"CONTROL_RESPONSE\","
                                + "\"respondingWorkerCount\":2,\"activeTaskCount\":1,"
                                + "\"reservedTaskCount\":0,\"queueDepth\":null}",
                        MediaType.APPLICATION_JSON));

        var health = new WorkerControlHealthIndicator(
                restTemplate, "/internal/monitoring/workers", "test-token").health();

        assertEquals(Status.UP, health.getStatus());
        assertEquals("CONTROL_RESPONSE", health.getDetails().get("workerSignal"));
        assertEquals(2, health.getDetails().get("respondingWorkerCount"));
        assertEquals("UNKNOWN", health.getDetails().get("capacity"));
        assertEquals("UNKNOWN", health.getDetails().get("queueDepth"));
        server.verify();
    }

    @Test
    void returnsUnknownWhenTheWorkerObservationIsUnknown() {
        RestTemplate restTemplate = restTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();
        server.expect(requestTo("http://ai-engine/internal/monitoring/workers"))
                .andRespond(withSuccess("{\"status\":\"UNKNOWN\"}", MediaType.APPLICATION_JSON));

        var health = new WorkerControlHealthIndicator(
                restTemplate, "/internal/monitoring/workers", "test-token").health();

        assertEquals(Status.UNKNOWN, health.getStatus());
        assertEquals("UNKNOWN", health.getDetails().get("workerSignal"));
        server.verify();
    }

    @Test
    void missingInternalTokenReturnsUnknownWithoutCallingWorkerService() {
        RestTemplate restTemplate = restTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();

        var health = new WorkerControlHealthIndicator(
                restTemplate, "/internal/monitoring/workers", " ").health();

        assertEquals(Status.UNKNOWN, health.getStatus());
        server.verify();
    }

    private RestTemplate restTemplate() {
        RestTemplate restTemplate = new RestTemplate();
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory("http://ai-engine"));
        return restTemplate;
    }
}
