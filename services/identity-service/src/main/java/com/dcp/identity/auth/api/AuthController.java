package com.dcp.identity.auth.api;

import com.dcp.identity.auth.application.ClientIpResolver;
import com.dcp.identity.auth.application.LoginService;
import com.dcp.identity.auth.application.SessionService;
import com.dcp.identity.auth.application.TokenPair;
import com.dcp.identity.throttle.LoginThrottle;
import com.dcp.identity.throttle.ThrottleDecision;
import com.dcp.identity.user.application.UserService;
import com.dcp.web.error.ApiException;
import com.dcp.web.error.Problems;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Public authentication API (PROJECT_SPEC.md §4.2). Responses never reveal whether an account exists. */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final UserService userService;
    private final LoginService loginService;
    private final SessionService sessionService;
    private final LoginThrottle throttle;
    private final ClientIpResolver clientIps;

    public AuthController(UserService userService, LoginService loginService, SessionService sessionService,
                          LoginThrottle throttle, ClientIpResolver clientIps) {
        this.userService = userService;
        this.loginService = loginService;
        this.sessionService = sessionService;
        this.throttle = throttle;
        this.clientIps = clientIps;
    }

    @PostMapping("/register")
    ResponseEntity<RegistrationAccepted> register(@Valid @RequestBody RegisterRequest body,
                                                  HttpServletRequest request) {
        requireNotThrottled("register", request);
        List<String> violations = userService.passwordViolations(body.email(), body.password());
        if (!violations.isEmpty()) {
            ProblemDetail problem = Problems.problem(HttpStatus.BAD_REQUEST, "validation-failed",
                    "Validation failed", "One or more fields are invalid.", request);
            Problems.setErrors(problem, violations.stream()
                    .map(message -> new Problems.FieldError("password", message)).toList());
            throw new ValidationProblem(problem);
        }
        userService.register(body.email(), body.password());
        return ResponseEntity.accepted().body(RegistrationAccepted.INSTANCE);
    }

    @PostMapping("/login")
    ResponseEntity<TokenResponse> login(@Valid @RequestBody LoginRequest body, HttpServletRequest request) {
        String clientIp = clientIps.resolve(request);
        ThrottleDecision decision = throttle.check("login", clientIp);
        if (!decision.allowed()) {
            loginService.auditThrottled(clientIp);
            throw tooManyRequests(decision);
        }
        LoginService.LoginResult result = loginService.login(body.email(), body.password(), clientIp);
        if (!result.succeeded()) {
            throw invalidCredentials();
        }
        return tokens(result.tokens());
    }

    @PostMapping("/refresh")
    ResponseEntity<TokenResponse> refresh(@Valid @RequestBody RefreshRequest body, HttpServletRequest request) {
        requireNotThrottled("refresh", request);
        return sessionService.refresh(body.refreshToken())
                .map(AuthController::tokens)
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "invalid-refresh-token",
                        "Unauthorized", "The refresh token is invalid or expired."));
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(@Valid @RequestBody RefreshRequest body) {
        sessionService.logout(body.refreshToken());
        return ResponseEntity.noContent().build();
    }

    private void requireNotThrottled(String scope, HttpServletRequest request) {
        ThrottleDecision decision = throttle.check(scope, clientIps.resolve(request));
        if (!decision.allowed()) {
            throw tooManyRequests(decision);
        }
    }

    private static ResponseEntity<TokenResponse> tokens(TokenPair pair) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new TokenResponse(pair.accessToken(), "Bearer", pair.expiresInSeconds(), pair.refreshToken()));
    }

    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "invalid-credentials", "Unauthorized",
                "The email or password is incorrect, or the account is temporarily locked.");
    }

    private static TooManyRequests tooManyRequests(ThrottleDecision decision) {
        return new TooManyRequests(decision.retryAfter().toSeconds());
    }

    record RegisterRequest(@NotBlank @Email @Size(max = 254) String email,
                           @NotBlank @Size(max = 512) String password) {

        @Override
        public String toString() {
            return "RegisterRequest[email=" + email + ", password=***]";
        }
    }

    record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 512) String password) {

        @Override
        public String toString() {
            return "LoginRequest[email=" + email + ", password=***]";
        }
    }

    record RefreshRequest(@NotBlank @Size(max = 128) String refreshToken) {

        @Override
        public String toString() {
            return "RefreshRequest[refreshToken=***]";
        }
    }

    record TokenResponse(String accessToken, String tokenType, long expiresIn, String refreshToken) {
    }

    record RegistrationAccepted(String status, String message) {

        static final RegistrationAccepted INSTANCE = new RegistrationAccepted("accepted",
                "If the email address can be registered, the account is now ready for login.");
    }

    /** A 429 problem with {@code Retry-After}; rendered by {@link AuthExceptionHandler}. */
    static final class TooManyRequests extends RuntimeException {

        private final long retryAfterSeconds;

        TooManyRequests(long retryAfterSeconds) {
            super("Too many requests", null, false, false);
            this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        }

        long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    /** A prepared validation problem (password policy). */
    static final class ValidationProblem extends RuntimeException {

        private final transient ProblemDetail problem;

        ValidationProblem(ProblemDetail problem) {
            super("Validation failed", null, false, false);
            this.problem = problem;
        }

        ProblemDetail problem() {
            return problem;
        }
    }

    static HttpHeaders retryAfter(long seconds) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
        return headers;
    }
}
