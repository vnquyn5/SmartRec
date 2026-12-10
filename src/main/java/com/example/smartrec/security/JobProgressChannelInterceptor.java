package com.example.smartrec.security;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Component;

import com.example.smartrec.repository.JobRepository;
import com.example.smartrec.repository.MeetingRepository;
import com.example.smartrec.repository.UserRepository;

import io.jsonwebtoken.Claims;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class JobProgressChannelInterceptor implements ChannelInterceptor {
    private static final String USER_PROGRESS_QUEUE = "/user/queue/ai-progress";

    private final JwtService jwtService;
    private final UserRepository userRepository;
    private final JobRepository jobRepository;
    private final MeetingRepository meetingRepository;

    @Value("${websocket.application-prefix:/app}")
    private String applicationPrefix = "/app";

    @Value("${websocket.broker-prefix:/topic}")
    private String brokerPrefix = "/topic";

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(message);
        if (accessor == null || accessor.getCommand() == null) return message;

        StompCommand command = accessor.getCommand();
        if (command == StompCommand.CONNECT) {
            authenticateConnect(accessor);
            return MessageBuilder.createMessage(message.getPayload(), accessor.getMessageHeaders());
        }
        if (command == StompCommand.DISCONNECT || command == StompCommand.UNSUBSCRIBE) return message;

        requireAuthenticatedPrincipal(accessor);
        String destination = accessor.getDestination();
        if (command == StompCommand.SEND) {
            // The only client SEND route requests a snapshot; its handler checks meeting/job ownership.
            if ((applicationPrefix + "/ai-progress").equals(destination)) return message;
            throw new AccessDeniedException("Client SEND destination is not allowed");
        }
        if (command == StompCommand.SUBSCRIBE) {
            if (USER_PROGRESS_QUEUE.equals(destination)) return message;
            authorizeSubscription(accessor);
            return message;
        }
        throw new AccessDeniedException("STOMP command is not allowed");
    }

    private void authenticateConnect(StompHeaderAccessor accessor) {
        try {
            String authorization = accessor.getFirstNativeHeader(HttpHeaders.AUTHORIZATION);
            if (authorization == null || !authorization.startsWith("Bearer ")) deny();
            Claims claims = jwtService.parseClaims(authorization.substring("Bearer ".length()));
            if (!"access".equals(claims.get("type", String.class))) deny();
            String subject = claims.getSubject();
            var user = userRepository.findByEmail(subject).or(() -> userRepository.findByPhone(subject))
                    .orElseThrow(() -> new AccessDeniedException("Invalid WebSocket credentials"));
            if (!user.getId().toString().equals(claims.get("userId", String.class))
                    || jwtService.extractTokenVersion(claims) != user.getToken_version()) deny();
            accessor.setUser(new UsernamePasswordAuthenticationToken(
                    user.getId().toString(), null, java.util.List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        } catch (RuntimeException error) {
            throw new AccessDeniedException("Invalid WebSocket credentials");
        }
    }

    private void authorizeSubscription(StompHeaderAccessor accessor) {
        var principal = accessor.getUser();
        String destination = accessor.getDestination();
        Pattern topicPattern = Pattern.compile("^" + Pattern.quote(brokerPrefix + "/jobs/")
                + "([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})$");
        Matcher matcher = destination == null ? null : topicPattern.matcher(destination);
        if (principal == null || matcher == null || !matcher.matches()) {
            deny();
        }
        try {
            UUID jobId = UUID.fromString(matcher.group(1));
            var job = jobRepository.findById(jobId)
                    .orElseThrow(() -> new AccessDeniedException("Job subscription denied"));
            var meeting = meetingRepository.findById(job.getMeetingId())
                    .orElseThrow(() -> new AccessDeniedException("Job subscription denied"));
            if (!principal.getName().equals(meeting.getWorkspace_id().toString())) deny();
        } catch (RuntimeException error) {
            throw new AccessDeniedException("Job subscription denied");
        }
    }

    private static void requireAuthenticatedPrincipal(StompHeaderAccessor accessor) {
        var principal = accessor.getUser();
        if (principal == null || principal.getName() == null || principal.getName().isBlank()
                || "anonymousUser".equals(principal.getName())) {
            throw new AccessDeniedException("WebSocket authentication is required");
        }
    }

    private static void deny() {
        throw new AccessDeniedException("WebSocket access denied");
    }
}
