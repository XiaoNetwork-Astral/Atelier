package me.bluefunny.atelier.subscription;

import java.io.IOException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

record SubscriptionLogin(String id, String hostId, SubscriptionRegistrations.Registration registration,
        String nonce, String label, OpenAiOAuth.Credentials credentials) {
    static SubscriptionLogin parse(String text, String host, List<SubscriptionRegistrations.Registration> accounts)
            throws IOException {
        var json = OpenAiIdentity.parseObject(text);
        String id = OpenAiIdentity.string(json, "login_id");
        String client = OpenAiIdentity.string(json, "client_id");
        String subjectHash = OpenAiIdentity.string(json, "subject_hash");
        String nonce = OpenAiIdentity.string(json, "nonce");
        String label = OpenAiIdentity.string(json, "label");
        if (id == null || !id.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
                || host == null || !host.equals(OpenAiIdentity.string(json, "host_id"))
                || nonce == null || !nonce.matches("[A-Za-z0-9_-]{43}")
                || (json.has("label") && (label == null || label.isBlank() || !label.equals(label.strip())
                        || label.matches("(?s).*[\\p{Cc}\\p{Cf}§].*")))) {
            throw new IOException("Invalid stored ChatGPT login");
        }

        var registration = accounts.stream().filter(account -> account.clientId().equals(client)
                && OpenAiIdentity.constantTimeEquals(account.subjectHash(), subjectHash)).findFirst()
                .orElseThrow(() -> new IOException("Invalid stored ChatGPT registration"));
        var scopes = new HashSet<String>();
        for (var entry : json.getAsJsonArray("scopes")) {
            if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()
                    || !scopes.add(entry.getAsString())) {
                throw new IOException("Invalid stored ChatGPT scopes");
            }
        }
        var expiresAt = Instant.parse(OpenAiIdentity.string(json, "expires_at"));
        var refreshAt = Instant.parse(OpenAiIdentity.string(json, "refresh_at"));
        String access = OpenAiIdentity.string(json, "access_token");
        String refresh = OpenAiIdentity.string(json, "refresh_token");
        if (!tokenValue(access)
                || ((json.has("refresh_token") || scopes.contains("offline_access")) && !tokenValue(refresh))
                || refreshAt.isAfter(expiresAt) || refreshAt.isBefore(expiresAt.minusSeconds(60))) {
            throw new IOException("Invalid stored ChatGPT credentials");
        }
        return new SubscriptionLogin(id, host, registration, nonce, label,
                new OpenAiOAuth.Credentials(access, refresh, Set.copyOf(scopes), expiresAt, refreshAt));
    }

    private static boolean tokenValue(String token) {
        return token != null && token.length() <= 32_768 && token.matches("[A-Za-z0-9._~+/-]+=*");
    }

    String format() {
        var json = new JsonObject();
        json.addProperty("login_id", id);
        json.addProperty("host_id", hostId);
        json.addProperty("client_id", registration.clientId());
        json.addProperty("subject_hash", registration.subjectHash());
        json.addProperty("nonce", nonce);
        if (label != null) {
            json.addProperty("label", label);
        }
        json.addProperty("access_token", credentials.accessToken());
        if (credentials.refreshToken() != null) {
            json.addProperty("refresh_token", credentials.refreshToken());
        }
        json.addProperty("expires_at", credentials.expiresAt().toString());
        json.addProperty("refresh_at", credentials.refreshAt().toString());
        var scopes = new JsonArray();
        credentials.scopes().forEach(scopes::add);
        json.add("scopes", scopes);
        return json.toString();
    }

    SignIn.Account account() {
        var account = registration.account();
        return label == null ? account : new SignIn.Account(account.id(), label);
    }

    SubscriptionLogin withCredentials(OpenAiOAuth.Credentials updated) {
        return new SubscriptionLogin(id, hostId, registration, nonce, label, updated);
    }

    @Override
    public String toString() {
        return "Saved ChatGPT login";
    }
}
