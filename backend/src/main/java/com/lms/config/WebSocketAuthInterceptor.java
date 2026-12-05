package com.lms.config;

import com.lms.security.CurrentUserService;
import com.lms.security.JwtAuthenticationConverter;
import com.lms.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Authenticates STOMP CONNECT frames with the same JWT the REST API uses, and rejects
 * connections without a valid one.
 *
 * <p>The session principal's name is the app user id, because that is what
 * {@code convertAndSendToUser} receives from NotificationService.
 */
@Component
@RequiredArgsConstructor
public class WebSocketAuthInterceptor implements ChannelInterceptor {

    private final JwtDecoder jwtDecoder;
    private final JwtAuthenticationConverter jwtAuthenticationConverter;
    private final CurrentUserService currentUserService;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor != null && StompCommand.CONNECT.equals(accessor.getCommand())) {
            accessor.setUser(authenticate(accessor.getFirstNativeHeader("Authorization")));
        }
        return message;
    }

    private UsernamePasswordAuthenticationToken authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new MessagingException("Missing bearer token on STOMP CONNECT");
        }
        String previousTenant = TenantContext.getCurrentTenant();
        try {
            Jwt jwt = jwtDecoder.decode(authorization.substring("Bearer ".length()));
            // Binds this thread to the token's tenant so the user lookup hits the right schema
            var authentication = jwtAuthenticationConverter.convert(jwt);
            UUID userId = currentUserService.resolveOrProvision(jwt).getId();
            return new UsernamePasswordAuthenticationToken(
                    userId.toString(), null, authentication.getAuthorities());
        } catch (JwtException e) {
            throw new MessagingException("Invalid bearer token on STOMP CONNECT", e);
        } finally {
            TenantContext.restore(previousTenant);
        }
    }
}
