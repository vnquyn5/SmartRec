package com.example.smartrec.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import com.example.smartrec.config.SecurityConfig;
import com.example.smartrec.entity.Meeting;
import com.example.smartrec.entity.User;
import com.example.smartrec.exception.BusinessException;
import com.example.smartrec.exception.GlobalExceptionHandler;
import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.MeetingSlideRepository;
import com.example.smartrec.repository.OCRResultRepository;
import com.example.smartrec.repository.SlideKeyframeRepository;
import com.example.smartrec.repository.UserRepository;
import com.example.smartrec.security.JwtAuthenticationFilter;
import com.example.smartrec.security.JwtService;
import com.example.smartrec.service.MeetingAuditLogService;
import com.example.smartrec.service.MeetingProcessingService;
import com.example.smartrec.service.MeetingReviewService;
import com.example.smartrec.service.MeetingService;
import com.example.smartrec.service.MeetingService.MeetingAccessFile;
import com.example.smartrec.service.MeetingSpeakerService;
import com.example.smartrec.service.MeetingWordExportService;
import com.example.smartrec.service.MinioService;
import com.example.smartrec.service.impl.MeetingSlideServiceImpl;
import com.example.smartrec.service.impl.SlideOCRServiceImpl;

@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = MeetingFileAccessSecurityTest.Config.class)
@TestPropertySource(properties = {
        "app.cors.allowed-origins=http://localhost:5173"
})
class MeetingFileAccessSecurityTest {

    @Configuration
    @EnableWebMvc
    @Import({ SecurityConfig.class, MeetingController.class, GlobalExceptionHandler.class })
    static class Config {
        @Bean
        MeetingService meetingService() {
            return mock(MeetingService.class);
        }

        @Bean
        MeetingSpeakerService meetingSpeakerService() {
            return mock(MeetingSpeakerService.class);
        }

        @Bean
        MeetingProcessingService meetingProcessingService() {
            return mock(MeetingProcessingService.class);
        }

        @Bean
        MeetingReviewService meetingReviewService() {
            return mock(MeetingReviewService.class);
        }

        @Bean
        MeetingAuditLogService meetingAuditLogService() {
            return mock(MeetingAuditLogService.class);
        }

        @Bean
        MeetingWordExportService meetingWordExportService() {
            return mock(MeetingWordExportService.class);
        }

        @Bean
        JwtAuthenticationFilter jwtFilter() {
            return new JwtAuthenticationFilter(mock(JwtService.class), mock(UserRepository.class));
        }
    }

    @Autowired
    WebApplicationContext context;

    @Autowired
    MeetingService meetingService;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void unauthenticatedRequestsToPresignAndTokenEndpointsAreRejected() throws Exception {
        var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        UUID meetingId = UUID.randomUUID();

        mvc.perform(get("/meetings/" + meetingId + "/download-url"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/meetings/" + meetingId + "/access-token"))
                .andExpect(status().isForbidden());
    }

    @Test
    void temporaryAccessEndpointPermitsSignedTokenAndSetsNoStoreHeaders() throws Exception {
        var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        when(meetingService.accessFileByToken("valid-signed-token"))
                .thenReturn(new MeetingAccessFile(
                        "sample.mp4",
                        "video/mp4",
                        4L,
                        new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8)),
                        false));

        mvc.perform(get("/meetings/files/access").param("token", "valid-signed-token"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store, private"))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"sample.mp4\""));
    }

    @Test
    void crossMeetingSlideAccessIsBlockedByOwnershipCheck() {
        UUID aliceId = UUID.randomUUID();
        UUID bobId = UUID.randomUUID();
        UUID meetingId = UUID.randomUUID();

        MeetingRepository meetingRepo = mock(MeetingRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        when(userRepo.findByEmail("alice@example.com"))
                .thenReturn(Optional.of(User.builder().id(aliceId).email("alice@example.com").build()));
        when(meetingRepo.findById(meetingId))
                .thenReturn(Optional.of(Meeting.builder().id(meetingId).workspace_id(bobId).build()));

        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken("alice@example.com", null, List.of(() -> "USER")));

        SlideOCRServiceImpl ocrService = new SlideOCRServiceImpl(
                mock(SlideKeyframeRepository.class),
                mock(OCRResultRepository.class),
                meetingRepo,
                userRepo,
                mock(MinioService.class));
        BusinessException ocrDenied = assertThrows(BusinessException.class,
                () -> ocrService.getMeetingSlides(meetingId));
        assertEquals(HttpStatus.FORBIDDEN, ocrDenied.getStatus());

        MeetingSlideServiceImpl slideService = new MeetingSlideServiceImpl(
                mock(MeetingSlideRepository.class),
                mock(JobRepository.class),
                meetingRepo,
                userRepo);
        BusinessException slideDenied = assertThrows(BusinessException.class,
                () -> slideService.getSlidesByMeeting(meetingId));
        assertEquals(HttpStatus.FORBIDDEN, slideDenied.getStatus());
    }
}
