package dev.simplecore.simplix.auth.web;

import dev.simplecore.simplix.auth.audit.TokenAuditEventPublisher;
import dev.simplecore.simplix.auth.exception.TokenValidationException;
import dev.simplecore.simplix.auth.jwe.provider.StaticJweKeyProvider;
import dev.simplecore.simplix.auth.properties.SimpliXAuthProperties;
import dev.simplecore.simplix.auth.security.SimpliXJweTokenProvider;
import dev.simplecore.simplix.auth.security.SimpliXUserDetailsService;
import dev.simplecore.simplix.auth.service.TokenBlacklistService;
import dev.simplecore.simplix.core.exception.ErrorCode;
import dev.simplecore.simplix.core.exception.SimpliXGeneralException;
import dev.simplecore.simplix.encryption.rotating.KeyUnavailableException;
import com.nimbusds.jwt.JWTClaimsSet;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.MessageSource;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;

import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("SimpliXAuthTokenController")
@ExtendWith(MockitoExtension.class)
class SimpliXAuthTokenControllerTest {

    @Mock
    private SimpliXJweTokenProvider tokenProvider;

    @Mock
    private AuthenticationManager authenticationManager;

    @Mock
    private MessageSource messageSource;

    @Mock
    private SimpliXUserDetailsService userDetailsService;

    @Mock
    private AuthenticationSuccessHandler tokenAuthenticationSuccessHandler;

    @Mock
    private AuthenticationFailureHandler tokenAuthenticationFailureHandler;

    @Mock
    private ObjectProvider<LogoutHandler> logoutHandlerProvider;

    @Mock
    private ObjectProvider<TokenAuditEventPublisher> auditPublisherProvider;

    private SimpliXAuthProperties properties;
    private SimpliXAuthTokenController controller;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        properties = new SimpliXAuthProperties();
        controller = new SimpliXAuthTokenController(
                tokenProvider, authenticationManager, messageSource, properties,
                userDetailsService, tokenAuthenticationSuccessHandler,
                tokenAuthenticationFailureHandler, logoutHandlerProvider,
                auditPublisherProvider);
    }

    @Nested
    @DisplayName("issueToken")
    class IssueToken {

        @Test
        @DisplayName("should issue tokens with valid Basic auth credentials")
        void shouldIssueTokensWithValidCredentials() throws Exception {
            MockHttpServletRequest request = new MockHttpServletRequest();
            String credentials = Base64.getEncoder().encodeToString("admin:password".getBytes());
            request.addHeader("Authorization", "Basic " + credentials);

            Authentication authenticatedAuth = mock(Authentication.class);
            when(authenticatedAuth.getName()).thenReturn("admin");
            when(authenticationManager.authenticate(any())).thenReturn(authenticatedAuth);

            SimpliXJweTokenProvider.TokenResponse tokens = new SimpliXJweTokenProvider.TokenResponse(
                    "access-token", "refresh-token",
                    ZonedDateTime.now().plusMinutes(30), ZonedDateTime.now().plusDays(7));
            when(tokenProvider.createTokenPair(eq("admin"), anyString(), any())).thenReturn(tokens);

            ResponseEntity<SimpliXJweTokenProvider.TokenResponse> response = controller.issueToken(request);

            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).isNotNull();
            assertThat(response.getBody().getAccessToken()).isEqualTo("access-token");
            assertThat(response.getBody().getRefreshToken()).isEqualTo("refresh-token");
            verify(tokenAuthenticationSuccessHandler).onAuthenticationSuccess(eq(request), isNull(), eq(authenticatedAuth));
        }

        @Test
        @DisplayName("should create session when createSessionOnTokenIssue is true")
        void shouldCreateSessionWhenConfigured() throws Exception {
            properties.getToken().setCreateSessionOnTokenIssue(true);

            MockHttpServletRequest request = new MockHttpServletRequest();
            String credentials = Base64.getEncoder().encodeToString("admin:password".getBytes());
            request.addHeader("Authorization", "Basic " + credentials);

            Authentication authenticatedAuth = mock(Authentication.class);
            when(authenticatedAuth.getName()).thenReturn("admin");
            when(authenticationManager.authenticate(any())).thenReturn(authenticatedAuth);

            SimpliXJweTokenProvider.TokenResponse tokens = new SimpliXJweTokenProvider.TokenResponse(
                    "access-token", "refresh-token",
                    ZonedDateTime.now().plusMinutes(30), ZonedDateTime.now().plusDays(7));
            when(tokenProvider.createTokenPair(anyString(), anyString(), any())).thenReturn(tokens);

            controller.issueToken(request);

            assertThat(request.getSession(false)).isNotNull();
        }

        @Test
        @DisplayName("should not create session when createSessionOnTokenIssue is false")
        void shouldNotCreateSessionWhenNotConfigured() throws Exception {
            properties.getToken().setCreateSessionOnTokenIssue(false);

            MockHttpServletRequest request = new MockHttpServletRequest();
            String credentials = Base64.getEncoder().encodeToString("admin:password".getBytes());
            request.addHeader("Authorization", "Basic " + credentials);

            Authentication authenticatedAuth = mock(Authentication.class);
            when(authenticatedAuth.getName()).thenReturn("admin");
            when(authenticationManager.authenticate(any())).thenReturn(authenticatedAuth);

            SimpliXJweTokenProvider.TokenResponse tokens = new SimpliXJweTokenProvider.TokenResponse(
                    "access-token", "refresh-token",
                    ZonedDateTime.now().plusMinutes(30), ZonedDateTime.now().plusDays(7));
            when(tokenProvider.createTokenPair(anyString(), anyString(), any())).thenReturn(tokens);

            controller.issueToken(request);

            // Session should not have been created by the controller
            // Note: getSession(false) returns null if no session was created
        }

        @Test
        @DisplayName("should throw BadCredentialsException when auth header missing")
        void shouldThrowWhenAuthHeaderMissing() {
            MockHttpServletRequest request = new MockHttpServletRequest();

            when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                    .thenReturn("Missing basic auth header");

            assertThatThrownBy(() -> controller.issueToken(request))
                    .isInstanceOf(BadCredentialsException.class);
        }

        @Test
        @DisplayName("should throw BadCredentialsException when auth is not Basic")
        void shouldThrowWhenNotBasicAuth() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Authorization", "Bearer some-token");

            when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                    .thenReturn("Missing basic auth header");

            assertThatThrownBy(() -> controller.issueToken(request))
                    .isInstanceOf(BadCredentialsException.class);
        }

        @Test
        @DisplayName("should throw BadCredentialsException on invalid credentials")
        void shouldThrowOnInvalidCredentials() throws Exception {
            MockHttpServletRequest request = new MockHttpServletRequest();
            String credentials = Base64.getEncoder().encodeToString("admin:wrong".getBytes());
            request.addHeader("Authorization", "Basic " + credentials);

            when(authenticationManager.authenticate(any()))
                    .thenThrow(new BadCredentialsException("Invalid credentials"));
            when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                    .thenReturn("Invalid credentials");

            assertThatThrownBy(() -> controller.issueToken(request))
                    .isInstanceOf(BadCredentialsException.class);

            verify(tokenAuthenticationFailureHandler).onAuthenticationFailure(eq(request), isNull(), any());
        }

        @Test
        @DisplayName("should throw BadCredentialsException on malformed Base64")
        void shouldThrowOnMalformedBase64() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Authorization", "Basic not-valid-base64!!!");

            when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                    .thenReturn("Invalid header");

            assertThatThrownBy(() -> controller.issueToken(request))
                    .isInstanceOf(BadCredentialsException.class);
        }
    }

    @Nested
    @DisplayName("refreshToken")
    class RefreshToken {

        @Test
        @DisplayName("should refresh tokens with valid refresh token")
        void shouldRefreshTokens() throws Exception {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Refresh-Token", "valid-refresh-token");

            SimpliXJweTokenProvider.TokenResponse tokens = new SimpliXJweTokenProvider.TokenResponse(
                    "new-access", "new-refresh",
                    ZonedDateTime.now().plusMinutes(30), ZonedDateTime.now().plusDays(7));
            when(tokenProvider.refreshTokens(eq("valid-refresh-token"), anyString(), any()))
                    .thenAnswer(invocation -> {
                        // refreshTokens() sets SecurityContext internally
                        UserDetails ud = User.withUsername("testuser")
                                .password("pass").authorities(Collections.emptyList()).build();
                        SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken(ud, null, ud.getAuthorities()));
                        return tokens;
                    });

            properties.getToken().setCreateSessionOnTokenIssue(false);

            ResponseEntity<SimpliXJweTokenProvider.TokenResponse> response = controller.refreshToken(request);

            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).isNotNull();
            assertThat(response.getBody().getAccessToken()).isEqualTo("new-access");
        }

        @Test
        @DisplayName("should create session on refresh when configured")
        void shouldCreateSessionOnRefresh() throws Exception {
            properties.getToken().setCreateSessionOnTokenIssue(true);
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Refresh-Token", "valid-refresh-token");

            SimpliXJweTokenProvider.TokenResponse tokens = new SimpliXJweTokenProvider.TokenResponse(
                    "new-access", "new-refresh",
                    ZonedDateTime.now().plusMinutes(30), ZonedDateTime.now().plusDays(7));
            when(tokenProvider.refreshTokens(eq("valid-refresh-token"), anyString(), any()))
                    .thenAnswer(invocation -> {
                        UserDetails ud = User.withUsername("testuser")
                                .password("pass").authorities(Collections.emptyList()).build();
                        SecurityContextHolder.getContext().setAuthentication(
                                new UsernamePasswordAuthenticationToken(ud, null, ud.getAuthorities()));
                        return tokens;
                    });

            controller.refreshToken(request);

            assertThat(request.getSession(false)).isNotNull();
        }

        @Test
        @DisplayName("should throw TokenValidationException when refresh token header missing")
        void shouldThrowWhenRefreshTokenMissing() {
            MockHttpServletRequest request = new MockHttpServletRequest();

            when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                    .thenReturn("Missing refresh token");

            assertThatThrownBy(() -> controller.refreshToken(request))
                    .isInstanceOf(TokenValidationException.class);
        }

        @Test
        @DisplayName("should publish audit event when refresh token header missing")
        void shouldPublishAuditWhenRefreshTokenMissing() {
            TokenAuditEventPublisher auditPublisher =
                    mock(TokenAuditEventPublisher.class);
            when(auditPublisherProvider.getIfAvailable()).thenReturn(auditPublisher);

            MockHttpServletRequest request = new MockHttpServletRequest();
            when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                    .thenReturn("Missing");

            assertThatThrownBy(() -> controller.refreshToken(request))
                    .isInstanceOf(TokenValidationException.class);

            verify(auditPublisher).publishTokenRefreshFailed(any());
        }

        @Test
        @DisplayName("should throw TokenValidationException on refresh failure")
        void shouldThrowOnRefreshFailure() throws Exception {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Refresh-Token", "bad-token");

            when(tokenProvider.refreshTokens(eq("bad-token"), anyString(), any()))
                    .thenThrow(new RuntimeException("refresh error"));
            when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                    .thenReturn("Invalid token");

            assertThatThrownBy(() -> controller.refreshToken(request))
                    .isInstanceOf(TokenValidationException.class);
        }
    }

    @Nested
    @DisplayName("revokeTokens")
    class RevokeTokens {

        @Test
        @DisplayName("should revoke access token only")
        void shouldRevokeAccessTokenOnly() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Authorization", "Bearer access-token-here");

            ResponseEntity<?> response = controller.revokeTokens(request);

            assertThat(response.getStatusCode().value()).isEqualTo(200);
            verify(tokenProvider).revokeToken(eq("access-token-here"), anyString(), any());
        }

        @Test
        @DisplayName("should revoke both access and refresh tokens")
        void shouldRevokeBothTokens() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Authorization", "Bearer access-token");
            request.addHeader("X-Refresh-Token", "refresh-token");

            ResponseEntity<?> response = controller.revokeTokens(request);

            assertThat(response.getStatusCode().value()).isEqualTo(200);
            verify(tokenProvider).revokeToken(eq("access-token"), anyString(), any());
            verify(tokenProvider).revokeToken(eq("refresh-token"), anyString(), any());
        }

        @Test
        @DisplayName("should revoke refresh token only")
        void shouldRevokeRefreshTokenOnly() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Refresh-Token", "refresh-token");

            ResponseEntity<?> response = controller.revokeTokens(request);

            assertThat(response.getStatusCode().value()).isEqualTo(200);
            verify(tokenProvider).revokeToken(eq("refresh-token"), anyString(), any());
        }

        @Test
        @DisplayName("should return 400 when no tokens provided")
        void shouldReturn400WhenNoTokens() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                    .thenReturn("No token provided");

            ResponseEntity<?> response = controller.revokeTokens(request);

            assertThat(response.getStatusCode().value()).isEqualTo(400);
        }

        @Test
        @DisplayName("should call custom logout handler if available")
        void shouldCallCustomLogoutHandler() {
            LogoutHandler logoutHandler = mock(LogoutHandler.class);
            when(logoutHandlerProvider.getIfAvailable()).thenReturn(logoutHandler);

            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Authorization", "Bearer token");

            controller.revokeTokens(request);

            verify(logoutHandler).logout(eq(request), isNull(), any());
        }

        @Test
        @DisplayName("should invalidate session if exists")
        void shouldInvalidateSessionIfExists() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Authorization", "Bearer token");
            // Create a session
            request.getSession(true);

            controller.revokeTokens(request);

            // After invalidation, getSession(false) returns null
            assertThat(request.getSession(false)).isNull();
        }

        @Test
        @DisplayName("should handle empty Bearer token")
        void shouldHandleEmptyBearerToken() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Authorization", "Bearer ");
            when(messageSource.getMessage(anyString(), any(), anyString(), any()))
                    .thenReturn("No token");

            ResponseEntity<?> response = controller.revokeTokens(request);

            // Empty bearer token is treated as no token
            assertThat(response.getStatusCode().value()).isEqualTo(400);
        }
    }

    @Nested
    @DisplayName("issueToken with an existing session")
    class IssueTokenWithAnExistingSession {

        private final Authentication earlier =
                new UsernamePasswordAuthenticationToken("earlier", null, Collections.emptyList());
        private final Authentication signedIn =
                new UsernamePasswordAuthenticationToken("admin", null, Collections.emptyList());

        private MockHttpServletRequest request;
        private HttpSession session;

        @BeforeEach
        void setUp() {
            request = new MockHttpServletRequest();
            request.addHeader("Authorization",
                    "Basic " + Base64.getEncoder().encodeToString("admin:password".getBytes()));
            session = request.getSession(true);
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(earlier);
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
            when(authenticationManager.authenticate(any())).thenReturn(signedIn);
        }

        /** Issues behind the filter that takes the security context from the session. */
        private Throwable issue() throws Exception {
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            behindTheSecurityContextFilter(request,
                    () -> thrown.set(catchThrowable(() -> controller.issueToken(request))));
            return thrown.get();
        }

        /** The authentication that the next request of a session runs with. */
        private Authentication authenticationOfTheNextRequest(HttpSession ofSession) throws Exception {
            MockHttpServletRequest next = new MockHttpServletRequest();
            next.setSession(ofSession);
            AtomicReference<Authentication> found = new AtomicReference<>();
            behindTheSecurityContextFilter(next,
                    () -> found.set(SecurityContextHolder.getContext().getAuthentication()));
            return found.get();
        }

        private void behindTheSecurityContextFilter(MockHttpServletRequest received, Runnable rest) throws Exception {
            new SecurityContextHolderFilter(new HttpSessionSecurityContextRepository()).doFilter(
                    received, new MockHttpServletResponse(), (servletRequest, servletResponse) -> rest.run());
        }

        @Test
        @DisplayName("should leave the session its identity when the success handler fails")
        void aFailingSuccessHandlerLeavesTheSessionItsIdentity() throws Exception {
            doThrow(new KeyUnavailableException("encryption", "the key v3 is not in the key store"))
                    .when(tokenAuthenticationSuccessHandler).onAuthenticationSuccess(any(), any(), any());

            assertThat(issue()).isInstanceOf(SimpliXGeneralException.class);

            assertThat(request.getSession(false)).isSameAs(session);
            assertThat(authenticationOfTheNextRequest(session)).isSameAs(earlier);
        }

        @Test
        @DisplayName("should leave the session its identity when the tokens cannot be created")
        void aFailingTokenCreationLeavesTheSessionItsIdentity() throws Exception {
            when(tokenProvider.createTokenPair(any(), any(), any()))
                    .thenThrow(new KeyUnavailableException("encryption", "the key v3 is not in the key store"));

            assertThat(issue()).isInstanceOf(SimpliXGeneralException.class);

            assertThat(request.getSession(false)).isSameAs(session);
            assertThat(authenticationOfTheNextRequest(session)).isSameAs(earlier);
        }

        @Test
        @DisplayName("should leave the session as it was when no session is created for tokens")
        void anIssueWithoutASessionLeavesTheExistingOneAsItWas() throws Exception {
            properties.getToken().setCreateSessionOnTokenIssue(false);
            AtomicReference<Authentication> inSuccessHandler = new AtomicReference<>();
            doAnswer(invocation -> {
                inSuccessHandler.set(SecurityContextHolder.getContext().getAuthentication());
                return null;
            }).when(tokenAuthenticationSuccessHandler).onAuthenticationSuccess(any(), any(), any());

            assertThat(issue()).isNull();

            assertThat(inSuccessHandler.get()).isSameAs(signedIn);
            assertThat(request.getSession(false)).isSameAs(session);
            assertThat(authenticationOfTheNextRequest(session)).isSameAs(earlier);
        }

        @Test
        @DisplayName("should replace the session by one of the new account when sessions are created for tokens")
        void anIssueWithASessionReplacesTheExistingOne() throws Exception {
            properties.getToken().setCreateSessionOnTokenIssue(true);

            assertThat(issue()).isNull();

            assertThat(((MockHttpSession) session).isInvalid()).isTrue();
            assertThat(request.getSession(false)).isNotNull().isNotSameAs(session);
            assertThat(authenticationOfTheNextRequest(request.getSession(false))).isSameAs(signedIn);
        }
    }

    @Nested
    @DisplayName("while a key is unavailable")
    @ExtendWith(OutputCaptureExtension.class)
    class WhileAKeyIsUnavailable {

        private final KeyUnavailableException unavailable =
                new KeyUnavailableException("encryption", "the key v3 is not in the key store");
        private final Authentication signedIn =
                new UsernamePasswordAuthenticationToken("admin", null, Collections.emptyList());

        private MockHttpServletRequest refreshRequest;

        private MockHttpServletRequest signIn() {
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("Authorization",
                    "Basic " + Base64.getEncoder().encodeToString("admin:password".getBytes()));
            return request;
        }

        /** As Hibernate and Spring Data pass on what a converter throws. */
        private RuntimeException asReadFromTheDatabase() {
            return new DataRetrievalFailureException("Could not read the account",
                    new IllegalStateException("Error attempting to apply AttributeConverter", unavailable));
        }

        /** The caller is told the code alone. The reason names a purpose and a version, so it is logged, once. */
        private void assertAnswered503(Throwable thrown, CapturedOutput output) {
            assertThat(thrown).isInstanceOfSatisfying(SimpliXGeneralException.class, e -> {
                assertThat(e.getErrorCode()).isEqualTo(ErrorCode.EXT_SERVICE_UNAVAILABLE);
                assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(e.getMessage()).isEqualTo(ErrorCode.EXT_SERVICE_UNAVAILABLE.getDefaultMessage());
                assertThat(e.getDetail()).isNull();
                assertThat(e.getCause()).isSameAs(unavailable);
            });
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
            assertThat(output.getAll().lines().filter(line -> line.contains(unavailable.getMessage())))
                    .singleElement().asString().contains("WARN");
        }

        @Test
        @DisplayName("should answer 503 when the account cannot be read, not as a failed sign-in")
        void issueAnswers503AndCallsNoFailureHandler(CapturedOutput output) {
            when(authenticationManager.authenticate(any())).thenThrow(
                    new InternalAuthenticationServiceException("Could not read the account", asReadFromTheDatabase()));

            Throwable thrown = catchThrowable(() -> controller.issueToken(signIn()));

            verifyNoInteractions(tokenAuthenticationFailureHandler, tokenAuthenticationSuccessHandler, tokenProvider);
            assertAnswered503(thrown, output);
        }

        @Test
        @DisplayName("should answer 503 when the success handler needs the key")
        void issueAnswers503WhenTheSuccessHandlerNeedsTheKey(CapturedOutput output) throws Exception {
            when(authenticationManager.authenticate(any())).thenReturn(signedIn);
            doThrow(asReadFromTheDatabase())
                    .when(tokenAuthenticationSuccessHandler).onAuthenticationSuccess(any(), any(), any());
            MockHttpServletRequest request = signIn();

            Throwable thrown = catchThrowable(() -> controller.issueToken(request));

            verifyNoInteractions(tokenAuthenticationFailureHandler, tokenProvider);
            assertThat(request.getSession(false)).isNull();
            assertAnswered503(thrown, output);
        }

        @Test
        @DisplayName("should answer 503 when there is no key for the tokens")
        void issueAnswers503WhenTheTokensCannotBeCreated(CapturedOutput output) throws Exception {
            when(authenticationManager.authenticate(any())).thenReturn(signedIn);
            when(tokenProvider.createTokenPair(any(), any(), any())).thenThrow(unavailable);
            MockHttpServletRequest request = signIn();

            Throwable thrown = catchThrowable(() -> controller.issueToken(request));

            verifyNoInteractions(tokenAuthenticationFailureHandler);
            assertThat(request.getSession(false)).isNull();
            assertAnswered503(thrown, output);
        }

        @Test
        @DisplayName("should still treat a wrong password as a failed sign-in")
        void issueStillAnswers401ForAWrongPassword() throws Exception {
            BadCredentialsException wrongPassword = new BadCredentialsException("Bad credentials");
            when(authenticationManager.authenticate(any())).thenThrow(wrongPassword);
            when(messageSource.getMessage(eq("auth.credentials.invalid"), any(), anyString(), any()))
                    .thenAnswer(invocation -> invocation.getArgument(2));
            MockHttpServletRequest request = signIn();

            assertThatThrownBy(() -> controller.issueToken(request))
                    .isInstanceOf(BadCredentialsException.class)
                    .hasMessage("Invalid username/password");

            verify(tokenAuthenticationFailureHandler).onAuthenticationFailure(request, null, wrongPassword);
        }

        @Test
        @DisplayName("should answer 503 when the failure handler needs the key after a wrong password")
        void issueAnswers503WhenTheFailureHandlerNeedsTheKey(CapturedOutput output) throws Exception {
            when(authenticationManager.authenticate(any())).thenThrow(new BadCredentialsException("Bad credentials"));
            doThrow(new ServletException("Could not count the failed sign-in", asReadFromTheDatabase()))
                    .when(tokenAuthenticationFailureHandler).onAuthenticationFailure(any(), any(), any());

            Throwable thrown = catchThrowable(() -> controller.issueToken(signIn()));

            assertAnswered503(thrown, output);
        }

        @Test
        @DisplayName("should pass any other error of the failure handler on as it is")
        void issueStillPassesOtherErrorsOfTheFailureHandlerOn() throws Exception {
            ServletException other = new ServletException("Could not count the failed sign-in");
            when(authenticationManager.authenticate(any())).thenThrow(new BadCredentialsException("Bad credentials"));
            doThrow(other).when(tokenAuthenticationFailureHandler).onAuthenticationFailure(any(), any(), any());

            assertThatThrownBy(() -> controller.issueToken(signIn())).isSameAs(other);
        }

        @Test
        @DisplayName("should pass any other error of the token creation on as it is")
        void issueStillPassesOtherErrorsOn() throws Exception {
            IllegalStateException other = new IllegalStateException("JWE encrypter not initialized");
            when(authenticationManager.authenticate(any())).thenReturn(signedIn);
            when(tokenProvider.createTokenPair(any(), any(), any())).thenThrow(other);

            assertThatThrownBy(() -> controller.issueToken(signIn())).isSameAs(other);

            verifyNoInteractions(tokenAuthenticationFailureHandler);
        }

        @Test
        @DisplayName("should answer 503 for a refresh when the account cannot be read")
        void refreshAnswers503WhenTheAccountCannotBeRead(CapturedOutput output) throws Exception {
            SimpliXAuthTokenController refreshing = controllerWithTokens(mock(TokenBlacklistService.class));
            when(userDetailsService.loadUserByUsername("testuser")).thenThrow(asReadFromTheDatabase());

            Throwable thrown = catchThrowable(() -> refreshing.refreshToken(refreshRequest));

            assertAnswered503(thrown, output);
        }

        @Test
        @DisplayName("should not load the account again after the old refresh token was blacklisted")
        void theRefreshEndpointLoadsTheAccountOnce() throws Exception {
            TokenBlacklistService blacklistService = mock(TokenBlacklistService.class);
            SimpliXAuthTokenController refreshing = controllerWithTokens(blacklistService);
            UserDetails account = User.withUsername("testuser").password("pass").authorities("ROLE_USER").build();
            when(userDetailsService.loadUserByUsername("testuser")).thenReturn(account);

            refreshing.refreshToken(refreshRequest);

            InOrder order = inOrder(userDetailsService, blacklistService);
            order.verify(userDetailsService).loadUserByUsername("testuser");
            order.verify(blacklistService).blacklist(anyString(), any(Duration.class));
            verifyNoMoreInteractions(userDetailsService);
            SecurityContext inSession = (SecurityContext) refreshRequest.getSession(false)
                    .getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
            assertThat(inSession.getAuthentication().getPrincipal()).isSameAs(account);
            assertThat(inSession.getAuthentication())
                    .isSameAs(SecurityContextHolder.getContext().getAuthentication());
        }

        /** The controller with a token provider that reads the accounts and the blacklist. */
        private SimpliXAuthTokenController controllerWithTokens(TokenBlacklistService blacklistService)
                throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            StaticJweKeyProvider keyProvider = new StaticJweKeyProvider();
            keyProvider.initialize(generator.generateKeyPair());
            properties.getToken().setEnableBlacklist(true);

            SimpliXJweTokenProvider tokens = new SimpliXJweTokenProvider(properties, messageSource,
                    userDetailsService, blacklistService, keyProvider, auditPublisherProvider);
            tokens.init();
            refreshRequest = new MockHttpServletRequest();
            refreshRequest.addHeader("X-Refresh-Token",
                    tokens.createTokenPair("testuser", "127.0.0.1", null).getRefreshToken());
            return new SimpliXAuthTokenController(tokens, authenticationManager, messageSource, properties,
                    userDetailsService, tokenAuthenticationSuccessHandler, tokenAuthenticationFailureHandler,
                    logoutHandlerProvider, auditPublisherProvider);
        }
    }
}
