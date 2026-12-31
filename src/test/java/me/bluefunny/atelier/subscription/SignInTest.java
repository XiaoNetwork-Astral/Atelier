package me.bluefunny.atelier.subscription;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import me.bluefunny.atelier.AtelierPaths;
import me.bluefunny.atelier.bridge.PrivateFile;

final class SignInTest {
    private static final String FIRST_CLIENT = "oaiapp_synthetic_one";
    private static final String SECOND_CLIENT = "oaiapp_synthetic_two";
    private static final String SUBJECT = "synthetic-private-subject";
    private static final String SCOPES = "openid profile email offline_access resource.invoke" +
            " chatgpt.tokens.use.direct";
    private static final String CODE = "synthetic-callback-code";
    private static final String LOGIN_FILE = "chatgpt-login.json";
    private static KeyPair signingKey;

    @TempDir
    private static Path temporaryDirectory;

    private Path directory;

    @BeforeAll
    static void generateSigningKey() throws GeneralSecurityException {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        signingKey = generator.generateKeyPair();
    }

    @BeforeEach
    void createRegistrationDirectory() throws IOException {
        directory = Files.createTempDirectory(temporaryDirectory, "registration-");
    }

    @Test
    void verifiesCallbackBeforeExchangeAndReusesTheSavedRegistration() throws Exception {
        Path home = directory;
        directory = Files.createDirectories(home.resolve(".axiom-atelier/chatgpt"));
        var provider = new Provider();
        String hostId;
        SignIn.Account account;
        try (var signIn = provider.signIn(directory)) {
            var attempt = signIn.begin(null, false);
            var authorize = form(attempt.uri().getRawQuery());
            hostId = authorize.get("ext_agent_host_id");
            assertTrue(hostId.startsWith("urn:uuid:"));
            assertEquals("https://auth.openai.com/api/accounts/authorize", attempt.uri().toString().split("\\?")[0]);
            assertEquals("dynamic_agent_client", authorize.get("client_id"));
            assertEquals("Atelier", authorize.get("agent_name_hint"));
            assertEquals("S256", authorize.get("code_challenge_method"));
            assertEquals(SCOPES, authorize.get("scope"));
            assertFalse(authorize.containsKey("ext_device_token"));
            assertFalse(attempt.toString().contains(authorize.get("state")));

            var wrongState = callback(authorize, "state=unrelated&code=" + CODE + "&client_id=" + FIRST_CLIENT);
            assertEquals(400, wrongState.statusCode());
            assertFalse(wrongState.body().contains(CODE));
            assertEquals(0, provider.codeCalls.get());
            assertFalse(attempt.completion().isDone());
            assertEquals(400, callback(authorize, "state=" + authorize.get("state") + "&state=duplicate").statusCode());

            provider.token = asToken(clientClaims(FIRST_CLIENT, authorize.get("nonce"), SUBJECT));
            assertEquals(200, success(authorize, FIRST_CLIENT).statusCode());
            account = await(attempt.completion());
            assertEquals(account, signIn.activeAccount());
            assertTrue(signIn.hasPlanAccess());
            assertFalse(signIn.needsPlanConsent());
            assertEquals("synthetic-access", await(signIn.accessToken()));
            assertEquals(FIRST_CLIENT, provider.codeForm.get("client_id"));
            assertEquals("authorization_code", provider.codeForm.get("grant_type"));
            assertEquals(authorize.get("resource"), provider.codeForm.get("resource"));
            assertEquals(authorize.get("redirect_uri"), provider.codeForm.get("redirect_uri"));
            assertEquals(authorize.get("code_challenge"),
                    OpenAiIdentity.base64(OpenAiIdentity.sha256(provider.codeForm.get("code_verifier"))));
            assertFalse(provider.codeForm.containsKey("client_secret"));
            assertEquals(1, provider.codeCalls.get());
            assertTrue(await(signIn.signOut()));
            assertEquals("synthetic-refresh", provider.revokeForm.get("token"));
            assertEquals(FIRST_CLIENT, provider.revokeForm.get("client_id"));
            assertEquals("refresh_token", provider.revokeForm.get("token_type_hint"));
            assertNull(signIn.activeAccount());
        }

        String persisted = Files.readString(directory.resolve("chatgpt-registrations.json"));
        assertFalse(persisted.contains(SUBJECT));
        assertFalse(persisted.contains("synthetic-access"));
        assertFalse(persisted.contains("synthetic-refresh"));
        assertFalse(persisted.contains(provider.token));
        try (var restarted = provider.signIn(AtelierPaths.registrations(home))) {
            assertEquals(account, restarted.accounts().getFirst());
            assertNull(restarted.restore());
            assertNull(restarted.activeAccount());
            var attempt = restarted.begin(account.id(), true);
            var authorize = form(attempt.uri().getRawQuery());
            assertEquals(FIRST_CLIENT, authorize.get("client_id"));
            assertEquals(hostId, authorize.get("ext_agent_host_id"));
            assertEquals("consent", authorize.get("prompt"));
            assertFalse(authorize.containsKey("agent_name_hint"));
            assertFalse(authorize.containsKey("id_token_hint"));
            assertFalse(authorize.containsKey("login_hint"));
            provider.token = asToken(clientClaims(FIRST_CLIENT, authorize.get("nonce"), SUBJECT));
            assertEquals(200, success(authorize, null).statusCode());
            assertEquals(account, await(attempt.completion()));
        }

        assertFalse(Files.exists(home.resolve(".atelier")));
    }

    @Test
    void restoresTheLastAuthorizedAccountRatherThanTheLastRegisteredAccount() throws Exception {
        var provider = new Provider();
        SignIn.Account selected;
        try (var signIn = provider.signIn(directory)) {
            var first = login(signIn, provider, null, FIRST_CLIENT, SUBJECT);
            assertTrue(await(signIn.signOut()));
            login(signIn, provider, null, SECOND_CLIENT, "another-subject");
            assertTrue(await(signIn.signOut()));

            provider.displayName = "Example";
            selected = login(signIn, provider, first.id(), FIRST_CLIENT, SUBJECT);
            assertEquals(first.id(), selected.id());
            assertEquals("Example", selected.label());
        }

        var saved = Files.readString(directory.resolve(LOGIN_FILE));
        var json = OpenAiIdentity.parseObject(saved);
        assertEquals("synthetic-access", OpenAiIdentity.string(json, "access_token"));
        assertEquals("synthetic-refresh", OpenAiIdentity.string(json, "refresh_token"));
        assertFalse(saved.contains(provider.token));
        assertFalse(saved.contains(SUBJECT));
        try (var reopened = provider.signIn(directory)) {
            assertEquals(selected, reopened.restore());
            assertNotEquals(reopened.accounts().getLast().id(), reopened.activeAccount().id());
            assertTrue(reopened.hasPlanAccess());
            assertEquals("synthetic-access", await(reopened.accessToken()));
            assertEquals(3, provider.codeCalls.get());
            assertEquals(0, provider.refreshCalls.get());
        }
    }

    @Test
    void closeAndReopenShareAnInFlightRefreshAndPersistRotatedCredentials() throws Exception {
        var provider = new Provider();
        provider.expiresIn = 10;
        provider.refresh = new CompletableFuture<>();
        try (var first = provider.signIn(directory); var second = provider.signIn(directory)) {
            var account = login(first, provider, null, FIRST_CLIENT, SUBJECT);
            provider.clock.now = provider.clock.instant().plusSeconds(15);
            var oldRequest = first.accessToken();
            first.close();
            assertFalse(provider.refresh.isCancelled());
            assertEquals(account, second.restore());
            var newRequest = second.accessToken();
            assertFalse(newRequest.isDone());
            assertEquals(1, provider.refreshCalls.get());

            provider.refresh.complete(tokenReply("rotated-access", "rotated-refresh", SCOPES, 3600, null));
            assertFailure(SignIn.Reason.SIGN_IN_REQUIRED, oldRequest);
            assertEquals("rotated-access", await(newRequest));
        }

        try (var reopened = provider.signIn(directory)) {
            assertEquals(reopened.accounts().getFirst(), reopened.restore());
            assertEquals("rotated-access", await(reopened.accessToken()));
            assertTrue(await(reopened.signOut()));
            assertEquals("rotated-refresh", provider.revokeForm.get("token"));
        }
        assertEquals(1, provider.codeCalls.get());
        assertEquals(1, provider.refreshCalls.get());
    }

    @Test
    void corruptOrMismatchedLoginIsPreservedUntilExplicitReauthorization() throws Exception {
        var provider = new Provider();
        SignIn.Account account;
        try (var first = provider.signIn(directory)) {
            account = login(first, provider, null, FIRST_CLIENT, SUBJECT);
        }

        var file = directory.resolve(LOGIN_FILE);
        var saved = OpenAiIdentity.parseObject(Files.readString(file));
        saved.addProperty("client_id", SECOND_CLIENT);
        for (var invalid : List.of(saved.toString(), "{\"access_token\":")) {
            PrivateFile.write(file, invalid);
            try (var reopened = provider.signIn(directory)) {
                var failure = assertThrows(SignIn.Failure.class, reopened::restore);
                assertEquals(SignIn.Reason.LOCAL_STORAGE, failure.reason());
                assertNull(reopened.activeAccount());
                assertEquals(invalid, PrivateFile.read(file));
                var preferred = reopened.beginPreferred(false);
                var authorize = form(preferred.uri().getRawQuery());
                assertEquals(FIRST_CLIENT, authorize.get("client_id"));
                provider.token = asToken(clientClaims(FIRST_CLIENT, authorize.get("nonce"), SUBJECT));
                assertEquals(200, success(authorize, null).statusCode());
                assertEquals(account, await(preferred.completion()));
            }
            try (var restarted = provider.signIn(directory)) {
                assertEquals(account, restarted.restore());
            }
        }
    }

    @Test
    void unreadableLoginIsPreservedAndCanBeRestoredAfterRepair() throws Exception {
        var provider = new Provider();
        provider.displayName = "Example";
        SignIn.Account account;
        try (var first = provider.signIn(directory)) {
            account = login(first, provider, null, FIRST_CLIENT, SUBJECT);
        }

        var file = directory.resolve(LOGIN_FILE);
        var saved = Files.readAllBytes(file);
        var malformed = saved.clone();
        int labelStart = new String(saved, StandardCharsets.UTF_8).indexOf("\"Example\"") + 1;
        assertTrue(labelStart > 0);
        malformed[labelStart] = (byte) 0x80;
        for (var unreadable : List.of(new byte[1024 * 1024 + 1], malformed)) {
            Files.write(file, unreadable);
            try (var reopened = provider.signIn(directory)) {
                var failure = assertThrows(SignIn.Failure.class, reopened::restore);
                assertEquals(SignIn.Reason.LOCAL_STORAGE, failure.reason());
                assertNull(reopened.activeAccount());
                assertFailure(SignIn.Reason.SIGN_IN_REQUIRED, reopened.accessToken());
                assertArrayEquals(unreadable, Files.readAllBytes(file));

                Files.write(file, saved);
                assertEquals(account, reopened.restore());
                assertEquals("synthetic-access", await(reopened.accessToken()));
            }
        }
        assertEquals(1, provider.codeCalls.get());
        assertEquals(0, provider.refreshCalls.get());
    }

    @Test
    void unreadableLoginBlocksRefreshAndSignOutUntilRepair() throws Exception {
        var provider = new Provider();
        provider.expiresIn = 10;
        provider.refresh = CompletableFuture.completedFuture(tokenReply("rotated-access", "rotated-refresh", SCOPES,
                3600, null));
        var file = directory.resolve(LOGIN_FILE);
        try (var signIn = provider.signIn(directory)) {
            var account = login(signIn, provider, null, FIRST_CLIENT, SUBJECT);
            provider.clock.now = provider.clock.instant().plusSeconds(15);
            var saved = Files.readAllBytes(file);
            var unreadable = new byte[1024 * 1024 + 1];
            Files.write(file, unreadable);

            assertFailure(SignIn.Reason.LOCAL_STORAGE, signIn.accessToken());
            assertFailure(SignIn.Reason.LOCAL_STORAGE, signIn.signOut());
            assertArrayEquals(unreadable, Files.readAllBytes(file));
            assertEquals(account, signIn.activeAccount());
            assertEquals(0, provider.refreshCalls.get());
            assertNull(provider.revokeForm);

            Files.write(file, saved);
            assertEquals("rotated-access", await(signIn.accessToken()));
            assertEquals(1, provider.refreshCalls.get());
            try (var restarted = provider.signIn(directory)) {
                assertEquals(account, restarted.restore());
                assertEquals("rotated-access", await(restarted.accessToken()));
            }

            assertTrue(await(signIn.signOut()));
            assertEquals("rotated-refresh", provider.revokeForm.get("token"));
            assertFalse(Files.exists(file));
        }
    }

    @Test
    void expiredLoginWithoutARefreshTokenIsClearedOnRestore() throws Exception {
        var provider = new Provider();
        provider.scopes = SCOPES.replace(" offline_access", "");
        provider.expiresIn = 3;
        provider.issuedRefresh = null;
        try (var first = provider.signIn(directory)) {
            login(first, provider, null, FIRST_CLIENT, SUBJECT);
        }

        provider.clock.now = provider.clock.instant().plusSeconds(5);
        try (var restarted = provider.signIn(directory)) {
            assertNull(restarted.restore());
            assertFalse(restarted.hasPlanAccess());
            assertEquals(1, restarted.accounts().size());
        }
        assertFalse(Files.exists(directory.resolve(LOGIN_FILE)));
        assertEquals(0, provider.refreshCalls.get());
    }

    @Test
    void lateRefreshCannotOverwriteAReplacementAuthorization() throws Exception {
        var provider = new Provider();
        provider.expiresIn = 3;
        provider.refresh = new CompletableFuture<>();
        try (var signIn = provider.signIn(directory)) {
            var account = login(signIn, provider, null, FIRST_CLIENT, SUBJECT);
            provider.clock.now = provider.clock.instant().plusSeconds(5);
            var oldRequest = signIn.accessToken();

            provider.expiresIn = 3600;
            provider.issuedRefresh = "replacement-refresh";
            login(signIn, provider, account.id(), FIRST_CLIENT, SUBJECT);
            provider.refresh.complete(tokenReply("late-access", "late-refresh", SCOPES, 3600, null));
            assertFailure(SignIn.Reason.SIGN_IN_REQUIRED, oldRequest);
        }

        try (var restarted = provider.signIn(directory)) {
            assertEquals(restarted.accounts().getFirst(), restarted.restore());
            assertEquals("synthetic-access", await(restarted.accessToken()));
            assertTrue(await(restarted.signOut()));
            assertEquals("replacement-refresh", provider.revokeForm.get("token"));
        }
    }

    @Test
    void rejectsAccountMismatchAndBindsEachTokenSupplierToItsSession() throws Exception {
        var provider = new Provider();
        try (var signIn = provider.signIn(directory)) {
            var first = login(signIn, provider, null, FIRST_CLIENT, SUBJECT);
            var firstTokens = signIn.tokenSupplier();
            assertEquals("synthetic-access", await(firstTokens.get()));

            var attempt = signIn.begin(first.id(), false);
            var authorize = form(attempt.uri().getRawQuery());
            provider.token = asToken(clientClaims(FIRST_CLIENT, authorize.get("nonce"), "another-subject"));
            var page = success(authorize, null);
            assertEquals(200, page.statusCode());
            assertFailure(SignIn.Reason.ACCOUNT_MISMATCH, attempt.completion());
            String result = status(page);
            assertTrue(result.contains("registered account"));
            assertTrue(result.contains("original account in your browser"));
            assertFalse(result.contains("another-subject"));
            assertEquals(first, signIn.activeAccount());
            assertEquals("synthetic-access", await(firstTokens.get()));

            attempt = signIn.begin(first.id(), false);
            authorize = form(attempt.uri().getRawQuery());
            assertEquals(200, success(authorize, SECOND_CLIENT).statusCode());
            assertFailure(SignIn.Reason.INVALID_CALLBACK, attempt.completion());
            assertEquals(2, provider.codeCalls.get());

            var switchAttempt = assertThrows(SignIn.Failure.class, () -> signIn.begin(null, false));
            assertEquals(SignIn.Reason.ACCOUNT_MISMATCH, switchAttempt.reason());
            assertEquals(first, signIn.activeAccount());
            await(signIn.signOut());
            var second = login(signIn, provider, null, SECOND_CLIENT, SUBJECT);
            assertNotEquals(first.id(), second.id());
            assertNotEquals(first.label(), second.label());
            assertEquals(second, signIn.activeAccount());
            assertEquals(2, signIn.accounts().size());
            assertFailure(SignIn.Reason.SIGN_IN_REQUIRED, firstTokens.get());
        }
    }

    @Test
    void declineNoPlanCancellationAndTimeoutDoNotAuthorizeInference() throws Exception {
        var provider = new Provider();
        try (var signIn = provider.signIn(directory)) {
            var declined = signIn.begin(null, false);
            var authorize = form(declined.uri().getRawQuery());
            assertEquals(200, callback(authorize, "state=" + authorize.get("state") + "&error=access_denied")
                    .statusCode());
            assertFailure(SignIn.Reason.DECLINED, declined.completion());
            assertEquals(0, provider.codeCalls.get());
            assertTrue(signIn.accounts().isEmpty());

            provider.scopes = "openid profile email offline_access resource.invoke";
            assertEquals(login(signIn, provider, null, FIRST_CLIENT, SUBJECT), signIn.activeAccount());
            assertFalse(signIn.hasPlanAccess());
            assertTrue(signIn.needsPlanConsent());
            assertFailure(SignIn.Reason.PLAN_REQUIRED, signIn.accessToken());

            var cancelled = signIn.begin(signIn.activeAccount().id(), true);
            signIn.cancel();
            assertFailure(SignIn.Reason.CANCELLED, cancelled.completion());
            assertEquals(1, provider.codeCalls.get());
        }

        try (var signIn = new SignIn(directory, new OpenAiOAuth(provider::send), provider.clock,
                Duration.ofMillis(50))) {
            var expired = signIn.begin(null, false);
            assertFailure(SignIn.Reason.TIMEOUT, expired.completion());
            assertEquals(1, provider.codeCalls.get());
        }
    }

    @Test
    void validatesJwtSignatureIssuerAudienceExpirationAndNonce() throws Exception {
        Instant now = Instant.now();
        var valid = clientClaims(FIRST_CLIENT, "expected-nonce", SUBJECT);
        valid.addProperty("name", "Example");
        var profile = OpenAiIdentity.verify(asToken(valid), jwks(), FIRST_CLIENT, "expected-nonce", now);
        assertEquals(SUBJECT, profile.subject());
        assertEquals("Example", profile.displayName());
        assertFalse(profile.toString().contains("Example"));

        for (var invalid : Map.of("iss", "https://example.invalid", "aud", SECOND_CLIENT, "nonce", "wrong-nonce")
                .entrySet()) {
            var claims = valid.deepCopy();
            claims.addProperty(invalid.getKey(), invalid.getValue());
            var token = asToken(claims);
            assertThrows(SignIn.Failure.class,
                    () -> OpenAiIdentity.verify(token, jwks(), FIRST_CLIENT, "expected-nonce", now));
        }

        var expired = valid.deepCopy();
        expired.addProperty("exp", now.getEpochSecond() - 1);
        expired.addProperty("iat", now.getEpochSecond() - 10);
        String expiredToken = asToken(expired);
        assertThrows(SignIn.Failure.class,
                () -> OpenAiIdentity.verify(expiredToken, jwks(), FIRST_CLIENT, "expected-nonce", now));

        String signed = asToken(valid);
        int signatureStart = signed.lastIndexOf('.') + 1;
        char replacement = signed.charAt(signatureStart) == 'A' ? 'B' : 'A';
        String tampered = signed.substring(0, signatureStart) + replacement + signed.substring(signatureStart + 1);
        var error = assertThrows(SignIn.Failure.class,
                () -> OpenAiIdentity.verify(tampered, jwks(), FIRST_CLIENT, "expected-nonce", now));
        assertEquals(SignIn.Reason.INVALID_IDENTITY, error.reason());
        assertFalse(error.toString().contains(tampered));
        assertFalse(error.toString().contains(SUBJECT));
    }

    @Test
    void refreshIsSharedAndSignOutRevokesTheRotatedToken() throws Exception {
        var provider = new Provider();
        provider.expiresIn = 10;
        provider.refresh = new CompletableFuture<>();
        try (var signIn = provider.signIn(directory)) {
            login(signIn, provider, null, FIRST_CLIENT, SUBJECT);
            provider.clock.now = Instant.now().plusSeconds(10);
            var tokens = signIn.tokenSupplier();
            var first = tokens.get();
            var second = tokens.get();
            assertEquals(1, provider.refreshCalls.get());
            assertEquals("synthetic-refresh", provider.refreshForm.get("refresh_token"));
            assertFalse(provider.refreshForm.containsKey("scope"));
            assertFalse(first.isDone());

            var signedOut = signIn.signOut();
            assertFalse(signedOut.isDone());
            assertFalse(Files.exists(directory.resolve(LOGIN_FILE)));
            try (var restarted = provider.signIn(directory)) {
                assertNull(restarted.restore());
            }
            assertFailure(SignIn.Reason.SIGN_IN_REQUIRED, tokens.get());
            provider.refresh.complete(tokenReply("rotated-access", "rotated-refresh", SCOPES, 3600, null));
            assertFailure(SignIn.Reason.SIGN_IN_REQUIRED, first);
            assertFailure(SignIn.Reason.SIGN_IN_REQUIRED, second);
            assertTrue(await(signedOut));
            assertEquals("rotated-refresh", provider.revokeForm.get("token"));
            assertFalse(Files.exists(directory.resolve(LOGIN_FILE)));
        }
    }

    @Test
    void closingDuringSignOutDoesNotCancelRevocationOrRemoveTheNextLogin() throws Exception {
        var provider = new Provider();
        provider.revokeResponse = new CompletableFuture<>();
        try (var old = provider.signIn(directory); var next = provider.signIn(directory)) {
            login(old, provider, null, FIRST_CLIENT, SUBJECT);
            var signedOut = old.signOut();
            assertEquals("synthetic-refresh", provider.revokeForm.get("token"));
            assertFalse(signedOut.isDone());
            old.close();
            assertFalse(provider.revokeResponse.isCancelled());
            assertNull(next.restore());
            var busy = assertThrows(SignIn.Failure.class, () -> next.begin(null, false));
            assertEquals(SignIn.Reason.BUSY, busy.reason());

            provider.revokeResponse.complete(new OpenAiOAuth.Reply(200, ""));
            assertTrue(await(signedOut));
            var replacement = login(next, provider, null, SECOND_CLIENT, "second-subject");
            try (var restarted = provider.signIn(directory)) {
                assertEquals(replacement, restarted.restore());
            }
        }
    }

    @Test
    void terminalRefreshStopsTheSessionAndUnsafeRevocationDiscoveryIsRejected() throws Exception {
        var provider = new Provider();
        provider.expiresIn = 3;
        provider.refresh = CompletableFuture.completedFuture(new OpenAiOAuth.Reply(400,
                "{\"error\":\"invalid_grant\",\"error_description\":\"private-synthetic-text\"}"));
        try (var signIn = provider.signIn(directory)) {
            var account = login(signIn, provider, null, FIRST_CLIENT, SUBJECT);
            provider.clock.now = Instant.now().plusSeconds(5);
            assertFailure(SignIn.Reason.SIGN_IN_REQUIRED, signIn.accessToken());
            assertFalse(signIn.hasPlanAccess());
            assertFalse(signIn.needsPlanConsent());
            assertEquals(account, signIn.activeAccount());
            assertEquals(account, signIn.accounts().getFirst());
            assertFailure(SignIn.Reason.SIGN_IN_REQUIRED, signIn.accessToken());
            assertEquals(1, provider.refreshCalls.get());
            try (var restarted = provider.signIn(directory)) {
                assertNull(restarted.restore());
                assertEquals(account, restarted.accounts().getFirst());
            }

            login(signIn, provider, account.id(), FIRST_CLIENT, SUBJECT);
            provider.revocationEndpoint = "https://example.invalid/api/accounts/oauth/revoke";
            assertFalse(await(signIn.signOut()));
            assertNull(provider.revokeForm);
            assertNull(signIn.activeAccount());
            assertFalse(Files.exists(directory.resolve(LOGIN_FILE)));
        }
    }

    @Test
    void closingClosesTheListenerAndCancelsAnExchangeInFlight() throws Exception {
        var provider = new Provider();
        try (var signIn = provider.signIn(directory)) {
            var attempt = signIn.begin(null, false);
            var authorize = form(attempt.uri().getRawQuery());
            signIn.close();
            assertFailure(SignIn.Reason.CANCELLED, attempt.completion());
            assertThrows(IOException.class, () -> success(authorize, FIRST_CLIENT));
            var error = assertThrows(SignIn.Failure.class, () -> signIn.begin(null, false));
            assertEquals(SignIn.Reason.CLOSED, error.reason());
        }

        provider.codeResponse = new CompletableFuture<>();
        try (var signIn = provider.signIn(directory)) {
            var attempt = signIn.begin(null, false);
            var authorize = form(attempt.uri().getRawQuery());
            assertEquals(200, success(authorize, FIRST_CLIENT).statusCode());
            assertTrue(provider.codeReceived.await(5, TimeUnit.SECONDS));
            signIn.close();
            assertFailure(SignIn.Reason.CANCELLED, attempt.completion());
            assertTrue(provider.codeResponse.isCancelled());
            assertEquals(0, provider.keyCalls.get());
            assertNull(signIn.activeAccount());
            assertTrue(signIn.accounts().isEmpty());
            assertFailure(SignIn.Reason.CLOSED, signIn.accessToken());
        }
    }

    @Test
    void cancelledExchangeCannotReplaceTheNextVerifiedAccount() throws Exception {
        var provider = new Provider();
        var delayed = new CompletableFuture<OpenAiOAuth.Reply>();
        provider.codeResponse = delayed;
        try (var signIn = provider.signIn(directory)) {
            var abandoned = signIn.begin(null, false);
            var authorize = form(abandoned.uri().getRawQuery());
            assertEquals(200, success(authorize, FIRST_CLIENT).statusCode());
            assertTrue(provider.codeReceived.await(5, TimeUnit.SECONDS));

            signIn.cancel();
            assertFailure(SignIn.Reason.CANCELLED, abandoned.completion());
            provider.codeResponse = null;
            var selected = login(signIn, provider, null, SECOND_CLIENT, "another-subject");
            int verified = provider.keyCalls.get();

            delayed.complete(tokenReply("old-access", "old-refresh", SCOPES, 3600,
                    asToken(clientClaims(FIRST_CLIENT, authorize.get("nonce"), SUBJECT))));
            assertEquals(selected, signIn.activeAccount());
            assertEquals(List.of(selected), signIn.accounts());
            assertEquals("synthetic-access", await(signIn.accessToken()));
            assertEquals(verified, provider.keyCalls.get());
        }
    }

    @Test
    void closeRacingWithBeginLeavesNoPendingListener() throws Exception {
        var provider = new Provider();
        try (var signIn = provider.signIn(directory)) {
            var started = new CompletableFuture<Void>();
            var opening = started.thenApplyAsync(ignored -> signIn.begin(null, false));
            var closing = started.thenRunAsync(signIn::close);
            started.complete(null);
            await(closing);
            SignIn.Attempt attempt;

            try {
                attempt = await(opening);
            } catch (ExecutionException error) {
                assertEquals(SignIn.Reason.CLOSED, ((SignIn.Failure) error.getCause()).reason());
                return;
            }

            assertFailure(SignIn.Reason.CANCELLED, attempt.completion());
            var authorize = form(attempt.uri().getRawQuery());
            assertThrows(IOException.class, () -> success(authorize, FIRST_CLIENT));
        }
    }

    @Test
    void boundsClockSkewAndVerifiesRefreshNonceWhenReturned() throws Exception {
        Instant now = Instant.now();
        for (String field : List.of("nbf", "iat")) {
            var claims = clientClaims(FIRST_CLIENT, "expected-nonce", SUBJECT);
            claims.addProperty("exp", now.getEpochSecond() + 600);
            claims.addProperty(field, now.getEpochSecond() + 60);
            assertEquals(SUBJECT,
                    OpenAiIdentity.verify(asToken(claims), jwks(), FIRST_CLIENT, "expected-nonce", now).subject());
            claims.addProperty(field, now.getEpochSecond() + 61);
            var failure = assertThrows(SignIn.Failure.class,
                    () -> OpenAiIdentity.verify(asToken(claims), jwks(), FIRST_CLIENT, "expected-nonce", now));
            assertTrue(failure.detail().contains(field));
        }

        var refresh = clientClaims(FIRST_CLIENT, "other", SUBJECT);
        assertThrows(SignIn.Failure.class,
                () -> OpenAiIdentity.verify(asToken(refresh), jwks(), FIRST_CLIENT, "original", now, true));
        refresh.remove("nonce");
        assertEquals(SUBJECT,
                OpenAiIdentity.verify(asToken(refresh), jwks(), FIRST_CLIENT, "original", now, true).subject());
        assertThrows(SignIn.Failure.class,
                () -> OpenAiIdentity.verify(asToken(refresh), jwks(), FIRST_CLIENT, "original", now));
    }

    @Test
    void refreshedSubjectCannotSwitchAccounts() throws Exception {
        var provider = new Provider();
        provider.expiresIn = 3;
        var claims = clientClaims(FIRST_CLIENT, "unused", "other-account");
        claims.remove("nonce");
        provider.refresh = CompletableFuture
                .completedFuture(tokenReply("new-access", "new-refresh", SCOPES, 3600, asToken(claims)));
        try (var signIn = provider.signIn(directory)) {
            login(signIn, provider, null, FIRST_CLIENT, SUBJECT);
            provider.clock.now = Instant.now().plusSeconds(5);
            assertFailure(SignIn.Reason.ACCOUNT_MISMATCH, signIn.accessToken());
            assertFalse(signIn.hasPlanAccess());
            assertFailure(SignIn.Reason.ACCOUNT_MISMATCH, signIn.accessToken());
            assertEquals(1, provider.refreshCalls.get());
            assertFalse(Files.exists(directory.resolve(LOGIN_FILE)));
        }
    }

    @Test
    void callbackPageShowsOnlyTheVerifiedOutcomeAndPreferredClientIsReused() throws Exception {
        var provider = new Provider();
        provider.codeResponse = new CompletableFuture<>();
        try (var signIn = provider.signIn(directory)) {
            var attempt = signIn.beginPreferred(true);
            var authorize = form(attempt.uri().getRawQuery());
            var page = success(authorize, FIRST_CLIENT);
            assertEquals(200, page.statusCode());
            assertTrue(page.body().contains("正在验证登录"));
            assertTrue(page.body().contains("history.replaceState"));
            assertTrue(
                    page.headers().firstValue("Content-Security-Policy").orElseThrow().contains("connect-src 'self'"));
            assertFalse(page.body().contains(CODE));
            assertFalse(page.body().contains(authorize.get("state")));
            assertFalse(page.body().contains("登录成功"));
            assertTrue(status(page).contains("VERIFYING"));
            provider.codeResponse.complete(tokenReply("token", "refresh", SCOPES, 600,
                    asToken(clientClaims(FIRST_CLIENT, authorize.get("nonce"), SUBJECT))));
            await(attempt.completion());
            assertTrue(status(page).contains("登录成功"));
            assertTrue(await(signIn.signOut()));
            provider.codeResponse = null;
            provider.scopes = "openid profile email offline_access resource.invoke";

            var retry = signIn.beginPreferred(false);
            var parameters = form(retry.uri().getRawQuery());
            assertEquals(FIRST_CLIENT, parameters.get("client_id"));
            provider.token = asToken(clientClaims(FIRST_CLIENT, parameters.get("nonce"), SUBJECT));
            var limited = success(parameters, null);
            await(retry.completion());
            assertTrue(status(limited).contains("LIMITED"));
        }
    }

    @Test
    void failedCallbackReportsRedactedRemoteDetailsOnlyInGame() throws Exception {
        var provider = new Provider();
        provider.codeResponse = CompletableFuture.completedFuture(new OpenAiOAuth.Reply(403,
                "{\"error\":\"access_blocked\",\"error_description\":\"permission denied for " + CODE + "\"}"));
        try (var signIn = provider.signIn(directory)) {
            var attempt = signIn.beginPreferred(false);
            var authorize = form(attempt.uri().getRawQuery());
            var page = success(authorize, FIRST_CLIENT);
            var error = assertThrows(ExecutionException.class, () -> await(attempt.completion()));
            var failure = (SignIn.Failure) error.getCause();
            assertTrue(failure.detail().contains("HTTP 403"));
            assertTrue(failure.detail().contains("access_blocked"));
            assertTrue(failure.detail().contains("permission denied"));
            assertFalse(failure.detail().contains(CODE));
            assertFalse(failure.toString().contains("permission denied"));

            String result = status(page);
            assertTrue(result.contains("FAILED"));
            assertTrue(result.contains("Authorization request failed"));
            assertTrue(result.contains("Return to the game"));
            assertFalse(result.contains("denied"));
            assertFalse(result.contains("access_blocked"));
            assertFalse(result.contains(CODE));
        }
    }

    @Test
    void browserDistinguishesIdentityFailureWithoutLeakingRawDetails() throws Exception {
        var provider = new Provider();
        try (var signIn = provider.signIn(directory)) {
            var attempt = signIn.beginPreferred(true);
            var authorize = form(attempt.uri().getRawQuery());
            provider.token = asToken(clientClaims(FIRST_CLIENT, "other-nonce", SUBJECT));
            var page = success(authorize, FIRST_CLIENT);
            assertFailure(SignIn.Reason.INVALID_IDENTITY, attempt.completion());
            var result = status(page);
            assertTrue(result.contains("FAILED") && result.contains("账户身份验证失败") && result.contains("回到游戏中"));

            for (var raw : List.of("nonce", CODE, SUBJECT, provider.token, authorize.get("state"))) {
                assertFalse(result.contains(raw));
            }
        }
    }

    @Test
    void browserReportsLocalRegistrationFailureWithoutExposingTheFile() throws Exception {
        var provider = new Provider();
        try (var signIn = provider.signIn(directory)) {
            var attempt = signIn.beginPreferred(true);
            var authorize = form(attempt.uri().getRawQuery());
            Files.writeString(directory.resolve("chatgpt-registrations.json"), "private invalid registration");
            provider.token = asToken(clientClaims(FIRST_CLIENT, authorize.get("nonce"), SUBJECT));

            var page = success(authorize, FIRST_CLIENT);
            assertEquals(200, page.statusCode());
            assertFailure(SignIn.Reason.LOCAL_STORAGE, attempt.completion());
            assertNull(signIn.activeAccount());

            String result = status(page);
            assertTrue(result.contains("无法读取或保存") && result.contains("用户主目录") && result.contains("重新登录"));
            assertFalse(result.contains("chatgpt-registrations.json"));
            assertFalse(result.contains("private invalid registration"));
        }
    }

    private static String status(HttpResponse<String> page) throws Exception {
        var match = Pattern.compile("/auth/result/[A-Za-z0-9_-]+").matcher(page.body());
        assertTrue(match.find());
        var request = HttpRequest.newBuilder(page.uri().resolve(match.group())).timeout(Duration.ofSeconds(5)).GET()
                .build();
        try (var local = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            return local.send(request, HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    private static SignIn.Account login(SignIn signIn, Provider provider, String accountId, String clientId,
            String subject) throws Exception {
        var attempt = signIn.begin(accountId, false);
        var authorize = form(attempt.uri().getRawQuery());
        var claims = clientClaims(clientId, authorize.get("nonce"), subject);
        if (provider.displayName != null) {
            claims.addProperty("name", provider.displayName);
        }
        provider.token = asToken(claims);
        assertEquals(200, success(authorize, clientId).statusCode());
        return await(attempt.completion());
    }

    private static HttpResponse<String> success(Map<String, String> authorize, String clientId) throws Exception {
        return callback(authorize, "state=" + authorize.get("state") + "&code=" + CODE
                + (clientId == null ? "" : "&client_id=" + clientId));
    }

    private static HttpResponse<String> callback(Map<String, String> authorize, String query) throws Exception {
        var uri = URI.create(authorize.get("redirect_uri") + '?' + query);
        assertEquals("127.0.0.1", uri.getHost());
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build();
        try (var local = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            return local.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }

    private static <T> T await(CompletableFuture<T> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS);
    }

    private static void assertFailure(SignIn.Reason reason, CompletableFuture<?> future) {
        var error = assertThrows(ExecutionException.class, () -> await(future));
        var failure = (SignIn.Failure) error.getCause();
        assertEquals(reason, failure.reason());
        assertFalse(failure.toString().contains("private-synthetic-text"));
    }

    private static JsonObject clientClaims(String audience, String nonce, String subject) {
        var claims = new JsonObject();
        long now = Instant.now().getEpochSecond();
        claims.addProperty("iat", now - 1);
        claims.addProperty("exp", now + 60);
        claims.addProperty("iss", OpenAiIdentity.ISSUER);
        claims.addProperty("aud", audience);
        claims.addProperty("nonce", nonce);
        claims.addProperty("sub", subject);
        return claims;
    }

    private static String asToken(JsonObject claims) throws GeneralSecurityException {
        String header = "{\"alg\":\"RS256\",\"kid\":\"synthetic-signing-key\"}";
        String segments = OpenAiIdentity.base64(header.getBytes(StandardCharsets.UTF_8)) + '.'
                + OpenAiIdentity.base64(claims.toString().getBytes(StandardCharsets.UTF_8));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signingKey.getPrivate());
        signature.update(segments.getBytes(StandardCharsets.US_ASCII));
        return segments + '.' + OpenAiIdentity.base64(signature.sign());
    }

    private static JsonObject jwks() {
        var publicKey = (RSAPublicKey) signingKey.getPublic();
        var key = new JsonObject();
        key.addProperty("kid", "synthetic-signing-key");
        key.addProperty("kty", "RSA");
        key.addProperty("use", "sig");
        key.addProperty("alg", "RS256");
        byte[] modulus = publicKey.getModulus().toByteArray();
        key.addProperty("n", OpenAiIdentity.base64(Arrays.copyOfRange(modulus, 1, modulus.length)));
        key.addProperty("e", OpenAiIdentity.base64(publicKey.getPublicExponent().toByteArray()));
        var keys = new JsonArray();
        keys.add(key);
        var result = new JsonObject();
        result.add("keys", keys);
        return result;
    }

    private static Map<String, String> form(String query) {
        var values = new HashMap<String, String>();
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            values.put(pair.substring(0, equals),
                    URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
        }

        return values;
    }

    private static String body(HttpRequest request) {
        var captured = new CompletableFuture<String>();
        var bytes = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer data) {
                var chunk = new byte[data.remaining()];
                data.get(chunk);
                bytes.writeBytes(chunk);
            }

            @Override
            public void onError(Throwable error) {
                captured.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                captured.complete(bytes.toString(StandardCharsets.UTF_8));
            }
        });
        return captured.join();
    }

    private static OpenAiOAuth.Reply tokenReply(String access, String refresh, String scope, long expiresIn,
            String idToken) {
        var reply = new JsonObject();
        reply.addProperty("access_token", access);
        if (refresh != null) {
            reply.addProperty("refresh_token", refresh);
        }
        reply.addProperty("expires_in", expiresIn);
        reply.addProperty("scope", scope);
        reply.addProperty("token_type", "Bearer");
        if (idToken != null) {
            reply.addProperty("id_token", idToken);
        }

        return new OpenAiOAuth.Reply(200, reply.toString());
    }

    private static final class Provider {
        private final TestClock clock = new TestClock();
        private final AtomicInteger codeCalls = new AtomicInteger();
        private final AtomicInteger keyCalls = new AtomicInteger();
        private final AtomicInteger refreshCalls = new AtomicInteger();
        private final CountDownLatch codeReceived = new CountDownLatch(1);
        private volatile String token;
        private volatile String displayName;
        private volatile String issuedRefresh = "synthetic-refresh";
        private volatile String scopes = SCOPES;
        private volatile int expiresIn = 3600;
        private volatile Map<String, String> codeForm;
        private volatile Map<String, String> refreshForm;
        private volatile Map<String, String> revokeForm;
        private volatile CompletableFuture<OpenAiOAuth.Reply> codeResponse;
        private volatile CompletableFuture<OpenAiOAuth.Reply> refresh;
        private volatile CompletableFuture<OpenAiOAuth.Reply> revokeResponse;
        private volatile String revocationEndpoint = OpenAiIdentity.ISSUER + "/api/accounts/oauth/revoke";

        SignIn signIn(Path path) {
            return new SignIn(path, new OpenAiOAuth(this::send), clock, Duration.ofMinutes(1));
        }

        CompletableFuture<OpenAiOAuth.Reply> send(HttpRequest request) {
            assertEquals("https", request.uri().getScheme());
            assertEquals("auth.openai.com", request.uri().getHost());
            return switch (request.uri().getPath()) {
                case "/.well-known/jwks.json" -> {
                    keyCalls.incrementAndGet();
                    yield CompletableFuture.completedFuture(new OpenAiOAuth.Reply(200, jwks().toString()));
                }

                case "/.well-known/openid-configuration" -> {
                    var document = new JsonObject();
                    document.addProperty("issuer", OpenAiIdentity.ISSUER);
                    document.addProperty("revocation_endpoint", revocationEndpoint);
                    yield CompletableFuture.completedFuture(new OpenAiOAuth.Reply(200, document.toString()));
                }

                case "/api/accounts/oauth/token" -> {
                    var form = form(body(request));
                    assertEquals("POST", request.method());
                    if ("refresh_token".equals(form.get("grant_type"))) {
                        refreshForm = form;
                        refreshCalls.incrementAndGet();
                        yield refresh;
                    }

                    var response = codeResponse;
                    codeForm = form;
                    codeCalls.incrementAndGet();
                    codeReceived.countDown();
                    if (response != null) {
                        yield response;
                    }

                    yield CompletableFuture.completedFuture(tokenReply("synthetic-access", issuedRefresh,
                            scopes, expiresIn, token));
                }
                case "/api/accounts/oauth/revoke" -> {
                    assertEquals("POST", request.method());
                    revokeForm = form(body(request));
                    var response = revokeResponse;
                    yield response != null
                            ? response
                            : CompletableFuture.completedFuture(new OpenAiOAuth.Reply(200, ""));
                }

                default -> throw new AssertionError("Unexpected synthetic request endpoint");
            };
        }
    }

    private static final class TestClock extends Clock {
        private volatile Instant now;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return now == null ? Instant.now() : now;
        }
    }
}
