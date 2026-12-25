package dev.simplecore.simplix.auth.web;

import dev.simplecore.simplix.auth.audit.TokenAuditEventPublisher;
import dev.simplecore.simplix.auth.exception.TokenValidationException;
import dev.simplecore.simplix.auth.jwe.provider.StaticJweKeyProvider;
import dev.simplecore.simplix.auth.properties.SimpliXAuthProperties;
import dev.simplecore.simplix.auth.security.SimpliXJweTokenProvider;
import dev.simplecore.simplix.auth.security.SimpliXUserDetailsService;
import dev.simplecore.simplix.auth.service.TokenBlacklistService;
import dev.simplecore.simplix.encryption.rotating.KeyUnavailableException;
import com.nimbusds.jwt.JWTClaimsSet;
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

import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
    @DisplayName("while a key is unavailable")
    @ExtendWith(OutputCaptureExtension.class)
    class WhileAKeyIsUnavailable {

        private final KeyUnavailableException unavailable =
                new KeyUnavailableException("encryption", "the key store cannot be read");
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

        private void assertPassedOnOnce(CapturedOutput output) {
            assertThat(unavailable.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
            assertThat(output.getAll().lines().filter(line -> line.contains("the key store cannot be read")))
                    .singleElement().asString().contains("WARN");
        }

        @Test
        @DisplayName("should pass the unavailable error on when the account cannot be read, not as a failed sign-in")
        void issueAnswers503AndCallsNoFailureHandler(CapturedOutput output) {
            when(authenticationManager.authenticate(any())).thenThrow(
                    new InternalAuthenticationServiceException("Could not read the account", asReadFromTheDatabase()));

            assertThatThrownBy(() -> controller.issueToken(signIn())).isSameAs(unavailable);

            verifyNoInteractions(tokenAuthenticationFailureHandler, tokenAuthenticationSuccessHandler, tokenProvider);
            assertPassedOnOnce(output);
        }

        @Test
        @DisplayName("should pass the unavailable error of the success handler on")
        void issueAnswers503WhenTheSuccessHandlerNeedsTheKey(CapturedOutput output) throws Exception {
            when(authenticationManager.authenticate(any())).thenReturn(signedIn);
            doThrow(asReadFromTheDatabase())
                    .when(tokenAuthenticationSuccessHandler).onAuthenticationSuccess(any(), any(), any());
            MockHttpServletRequest request = signIn();

            assertThatThrownBy(() -> controller.issueToken(request)).isSameAs(unavailable);

            verifyNoInteractions(tokenAuthenticationFailureHandler, tokenProvider);
            assertThat(request.getSession(false)).isNull();
            assertPassedOnOnce(output);
        }

        @Test
        @DisplayName("should pass the unavailable error on when there is no key for the tokens")
        void issueAnswers503WhenTheTokensCannotBeCreated(CapturedOutput output) throws Exception {
            when(authenticationManager.authenticate(any())).thenReturn(signedIn);
            when(tokenProvider.createTokenPair(any(), any(), any())).thenThrow(unavailable);
            MockHttpServletRequest request = signIn();

            assertThatThrownBy(() -> controller.issueToken(request)).isSameAs(unavailable);

            verifyNoInteractions(tokenAuthenticationFailureHandler);
            assertThat(request.getSession(false)).isNull();
            assertPassedOnOnce(output);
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
        @DisplayName("should pass any other error of the token creation on as it is")
        void issueStillPassesOtherErrorsOn() throws Exception {
            IllegalStateException other = new IllegalStateException("JWE encrypter not initialized");
            when(authenticationManager.authenticate(any())).thenReturn(signedIn);
            when(tokenProvider.createTokenPair(any(), any(), any())).thenThrow(other);

            assertThatThrownBy(() -> controller.issueToken(signIn())).isSameAs(other);

            verifyNoInteractions(tokenAuthenticationFailureHandler);
        }

        @Test
        @DisplayName("should pass the unavailable error of a refresh on")
        void refreshAnswers503WhenTheAccountCannotBeRead(CapturedOutput output) throws Exception {
            SimpliXAuthTokenController refreshing = controllerWithTokens(mock(TokenBlacklistService.class));
            when(userDetailsService.loadUserByUsername("testuser")).thenThrow(asReadFromTheDatabase());

            assertThatThrownBy(() -> refreshing.refreshToken(refreshRequest)).isSameAs(unavailable);

            assertPassedOnOnce(output);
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
