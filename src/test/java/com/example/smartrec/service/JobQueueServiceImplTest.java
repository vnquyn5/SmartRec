package com.example.smartrec.service;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import com.example.smartrec.service.impl.JobQueueServiceImpl;

class JobQueueServiceImplTest {

    @Test
    void enqueuePreservesTheExistingJobIdAndInternalEndpointContract() {
        // Mock server xác nhận Java vẫn gửi đúng UUID, endpoint và header mà AI Engine đang nhận.
        UUID jobId = UUID.randomUUID();
        String baseUrl = "http://ai-engine.test";
        String internalToken = "configured-internal-token";
        JobQueueServiceImpl service = new JobQueueServiceImpl(
                new RestTemplateBuilder(), baseUrl, internalToken);
        RestTemplate restTemplate = (RestTemplate) ReflectionTestUtils.getField(service, "restTemplate");
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);

        server.expect(requestTo(baseUrl + "/internal/jobs/" + jobId + "/enqueue"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Internal-Token", internalToken))
                .andExpect(content().string(""))
                .andRespond(withSuccess("{\"jobId\":\"" + jobId + "\",\"status\":\"QUEUED\"}",
                        MediaType.APPLICATION_JSON));

        service.enqueueJob(jobId);

        server.verify();
    }
}
