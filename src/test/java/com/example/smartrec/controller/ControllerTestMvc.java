package com.example.smartrec.controller;

import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

final class ControllerTestMvc {

    private static final AtomicInteger CLIENT_SEQUENCE = new AtomicInteger();

    private ControllerTestMvc() {
    }

    static MockMvc forNewClient(WebApplicationContext context) {
        // Spring giữ lại chain và bucket giữa các ca, nên cấp IP riêng cho từng ca hồi quy độc lập.
        String clientIp = "2001:db8::" + Integer.toHexString(CLIENT_SEQUENCE.incrementAndGet());
        return MockMvcBuilders.webAppContextSetup(context).apply(springSecurity())
                .defaultRequest(get("/").with(request -> {
                    request.setRemoteAddr(clientIp);
                    return request;
                })).build();
    }
}
