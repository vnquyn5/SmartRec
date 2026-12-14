package com.example.smartrec.controller;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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
import com.example.smartrec.service.AdminStorageService;

@WebMvcTest(controllers = AdminStorageController.class, properties = {
        "app.cors.allowed-origins=http://localhost:5173",
        "jwt.secret=storage-authorization-test-signing-key-for-jwt-only"
})
@Import({SecurityConfig.class, JwtService.class, JwtAuthenticationFilter.class})
class AdminStorageAuthorizationTest {
    @Autowired MockMvc mvc;
    @MockBean UserRepository userRepository;
    @MockBean PublicShareLinkRepository shareLinkRepository;
    @MockBean AdminStorageService adminStorageService;

    @Test
    void authenticatedNonAdminCannotReadOrMutateStorageAdminEndpoints() throws Exception {
        mvc.perform(get("/api/v1/admin/storage/overview").contextPath("/api/v1").with(user("ordinary-user")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/storage/cleanup")
                .contextPath("/api/v1")
                .with(user("ordinary-user"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"taskType\":\"CLEANUP\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/admin/storage/objects/00000000-0000-0000-0000-000000000001")
                .contextPath("/api/v1")
                .with(user("ordinary-user")))
                .andExpect(status().isForbidden());

        verifyNoInteractions(adminStorageService);
    }

    @Test
    void storageManagementRemainsDeniedEvenForAdminNamedAuthority() throws Exception {
        mvc.perform(get("/api/v1/admin/storage/overview").contextPath("/api/v1").with(user("admin").roles("ADMIN")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/admin/storage/cleanup")
                .contextPath("/api/v1")
                .with(user("admin").roles("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"taskType\":\"ORPHAN_MINIO_OBJECTS\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/admin/storage/objects/00000000-0000-0000-0000-000000000001")
                .contextPath("/api/v1")
                .with(user("admin").roles("ADMIN")))
                .andExpect(status().isForbidden());

        verifyNoInteractions(adminStorageService);
    }
}
