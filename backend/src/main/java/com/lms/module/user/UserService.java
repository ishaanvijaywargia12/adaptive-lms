package com.lms.module.user;

import com.lms.common.exception.ResourceNotFoundException;
import com.lms.module.user.entity.User;
import com.lms.module.user.repository.UserRepository;
import com.lms.common.exception.BusinessLogicException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class UserService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JavaMailSender mailSender;

    @Value("${app.mail.from}")
    private String mailFrom;

    @Value("${app.base-url}")
    private String baseUrl;

    @Transactional
    public User invite(String email, String roleName) {
        if (userRepository.existsByEmail(email)) {
            throw new BusinessLogicException("A user with that email already exists");
        }
        User.UserRole role = User.UserRole.valueOf(roleName.toUpperCase());
        String temporaryPassword = UUID.randomUUID().toString();
        String localPart = email.substring(0, email.indexOf('@'));
        User user = userRepository.save(User.builder()
                .email(email)
                .firstName(localPart)
                .lastName("")
                .role(role)
                .active(true)
                .passwordHash(passwordEncoder.encode(temporaryPassword))
                .build());

        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(mailFrom);
        message.setTo(email);
        message.setSubject("You're invited to Socrates");
        message.setText("Sign in at " + baseUrl + " as " + email + " with this temporary password:\n\n"
                + temporaryPassword + "\n\nPlease change it after signing in.");
        try {
            mailSender.send(message);
        } catch (MailException e) {
            // The exception rolls the new user back, so the admin can simply retry
            throw new BusinessLogicException("Could not send the invitation email: " + e.getMostSpecificCause().getMessage());
        }
        return user;
    }

    public Page<User> listUsers(Pageable pageable) {
        return userRepository.findAll(pageable);
    }

    public User getUserById(UUID id) {
        return userRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + id));
    }

    public User getUserByKeycloakId(String keycloakId) {
        return userRepository.findByKeycloakId(keycloakId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + keycloakId));
    }

    @Transactional
    public User updateRole(UUID id, String roleName) {
        User user = getUserById(id);
        user.setRole(User.UserRole.valueOf(roleName.toUpperCase()));
        return userRepository.save(user);
    }

    @Transactional
    public void deactivateUser(UUID id) {
        User user = getUserById(id);
        user.setActive(false);
        userRepository.save(user);
    }

    @Transactional
    public User ensureUserExists(String keycloakId, String email, String firstName, String lastName) {
        return userRepository.findByKeycloakId(keycloakId).orElseGet(() -> {
            User user = User.builder()
                    .keycloakId(keycloakId)
                    .email(email)
                    .firstName(firstName)
                    .lastName(lastName)
                    .role(User.UserRole.STUDENT)
                    .active(true)
                    .build();
            return userRepository.save(user);
        });
    }
}
