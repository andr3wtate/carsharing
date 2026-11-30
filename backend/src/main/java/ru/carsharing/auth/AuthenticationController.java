package ru.carsharing.auth;

import java.security.Principal;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class   AuthenticationController {

    private final UserAccounts users;
    private final AuthenticationManager authenticationManager;
    private final SessionAuthenticationStrategy sessions;
    private final SecurityContextRepository contexts;
    private final LogoutHandler logout;

    AuthenticationController(UserAccounts users, AuthenticationManager authenticationManager,
                             SessionAuthenticationStrategy sessions, SecurityContextRepository contexts,
                             LogoutHandler logout) {
        this.users = users;
        this.authenticationManager = authenticationManager;
        this.sessions = sessions;
        this.contexts = contexts;
        this.logout = logout;
    }

    @GetMapping("/auth/csrf")
    CsrfResponse csrf(CsrfToken token) {
        return new CsrfResponse(token.getHeaderName(), token.getToken());
    }

    @PostMapping(path = "/auth/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    UserProfile register(@Valid @RequestBody Registration input) {
        return users.register(input.name(), input.email(), input.password());
    }

    @PostMapping(path = "/auth/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    void login(@Valid @RequestBody Login input, HttpServletRequest request, HttpServletResponse response) {
        var token = UsernamePasswordAuthenticationToken.unauthenticated(input.email(), input.password());
        Authentication authentication = authenticationManager.authenticate(token);
        sessions.onAuthentication(authentication, request, response);

        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
    }

    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(Authentication authentication, HttpServletRequest request, HttpServletResponse response) {
        logout.logout(request, response, authentication);
    }

    @GetMapping("/me")
    UserProfile profile(Principal principal) {
        return users.profile(principal.getName());
    }

    record Registration(@NotBlank @Size(max = 50) @Pattern(regexp = "[^\\p{Cc}]+") String name,
                        @NotBlank @Email @Size(max = 254) String email,
                        @NotBlank @Size(min = 8, max = 128) String password) {

        Registration {
            name = name == null ? null : name.strip();
            email = UserAccounts.normalizeEmail(email);
        }
    }

    record Login(@NotBlank @Email @Size(max = 254) String email,
                 @NotBlank @Size(max = 128) String password) {

        Login {
            email = UserAccounts.normalizeEmail(email);
        }
    }

    record CsrfResponse(String headerName, String token) {
    }
}
