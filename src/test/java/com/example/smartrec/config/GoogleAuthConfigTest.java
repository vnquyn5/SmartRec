package com.example.smartrec.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class GoogleAuthConfigTest {

    @Test
    void usesConfiguredClientIdAsTheVerifierAudience() throws Exception {
        String configuredClientId = "smartrec-test.apps.exampleusercontent.com";
        GoogleAuthConfig config = new GoogleAuthConfig();
        ReflectionTestUtils.setField(config, "googleClientId", configuredClientId);

        var verifier = config.googleIdTokenVerifier();

        assertEquals(1, verifier.getAudience().size());
        assertTrue(verifier.getAudience().contains(configuredClientId));
    }
}
