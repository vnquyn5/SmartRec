package com.example.smartrec.service.impl;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.example.smartrec.exception.BusinessException;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdTokenVerifier;

class GoogleTokenServiceImplTest {

    @Test
    void returnsPayloadOnlyAfterVerifierAcceptsTheIdToken() throws Exception {
        GoogleIdTokenVerifier verifier = mock(GoogleIdTokenVerifier.class);
        GoogleIdToken idToken = mock(GoogleIdToken.class);
        GoogleIdToken.Payload payload = new GoogleIdToken.Payload();
        payload.setSubject("google-subject");
        when(verifier.verify("signed-id-token")).thenReturn(idToken);
        when(idToken.getPayload()).thenReturn(payload);

        GoogleTokenServiceImpl service = new GoogleTokenServiceImpl(verifier);

        assertSame(payload, service.verify("signed-id-token"));
    }

    @Test
    void rejectsTokensThatGoogleVerifierDoesNotAccept() throws Exception {
        GoogleIdTokenVerifier verifier = mock(GoogleIdTokenVerifier.class);
        when(verifier.verify("invalid-id-token")).thenReturn(null);

        GoogleTokenServiceImpl service = new GoogleTokenServiceImpl(verifier);

        assertThrows(BusinessException.class, () -> service.verify("invalid-id-token"));
    }
}
