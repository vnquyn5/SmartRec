package com.example.smartrec.controller;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.example.smartrec.config.SecurityConfig;
import com.example.smartrec.repository.PublicShareLinkRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.security.JwtAuthenticationFilter;
import com.example.smartrec.security.JwtService;
import com.example.smartrec.service.LocalLLMAdapterClient;
import com.example.smartrec.service.PromptRegistryService;

@WebMvcTest(controllers = PromptRegistryController.class, properties = {
        "app.cors.allowed-origins=http://localhost:5173",
        "jwt.secret=prompt-authorization-test-signing-key-for-jwt-only"
})
@Import({SecurityConfig.class, JwtService.class, JwtAuthenticationFilter.class})
class PromptManagementAuthorizationTest {
    @Autowired MockMvc mvc;
    @MockBean UserRepository userRepository;
    @MockBean PublicShareLinkRepository publicShareLinkRepository;
    @MockBean PromptRegistryService promptRegistryService;
    @MockBean LocalLLMAdapterClient localLLMAdapterClient;

    @Test
    void authenticatedUserCannotReadOrMutatePromptOrModelGovernance() throws Exception {
        mvc.perform(get("/api/v1/admin/prompts").contextPath("/api/v1").with(user("ordinary-user")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/prompts/drafts")
                .contextPath("/api/v1")
                .with(user("ordinary-user"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/models").contextPath("/api/v1").with(user("ordinary-user")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/models/reset").contextPath("/api/v1").with(user("ordinary-user")))
                .andExpect(status().isForbidden());

        verifyNoInteractions(promptRegistryService);
    }
}
