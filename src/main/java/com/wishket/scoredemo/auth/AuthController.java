package com.wishket.scoredemo.auth;

import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 데모 로그인/로그아웃/본인 확인. 토큰은 HttpOnly+SameSite=Strict 세션 쿠키에만 존재. */
@RestController
public class AuthController {

    private final UserDetailsService users;
    private final PasswordEncoder encoder;
    private final SecurityContextRepository contextRepository;

    public AuthController(UserDetailsService users, PasswordEncoder encoder,
                          SecurityContextRepository contextRepository) {
        this.users = users;
        this.encoder = encoder;
        this.contextRepository = contextRepository;
    }

    public record LoginRequest(String username, String password) {}

    @PostMapping("/api/auth/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody LoginRequest req,
                                                     HttpServletRequest request,
                                                     HttpServletResponse response) {
        if (req == null || req.username() == null || req.username().isBlank()
                || req.password() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        try {
            UserDetails user = users.loadUserByUsername(req.username());
            if (!encoder.matches(req.password(), user.getPassword())) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
            }
            // 세션 고정 방어: 기존 세션이 있으면 인증 전 ID 회전
            if (request.getSession(false) != null) {
                request.changeSessionId();
            }
            Authentication auth = new UsernamePasswordAuthenticationToken(
                    user, null, user.getAuthorities());
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(auth);
            SecurityContextHolder.setContext(context);
            contextRepository.saveContext(context, request, response);
            return ResponseEntity.ok(Map.of(
                    "username", user.getUsername(),
                    "roles", user.getAuthorities().stream()
                            .map(Object::toString).toList()));
        } catch (UsernameNotFoundException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
    }

    @PostMapping("/api/auth/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return ResponseEntity.ok().build();
    }

    @GetMapping("/api/me")
    public Map<String, Object> me(@AuthenticationPrincipal UserDetails user) {
        return Map.of(
                "username", user.getUsername(),
                "roles", user.getAuthorities().stream().map(Object::toString).toList());
    }
}
