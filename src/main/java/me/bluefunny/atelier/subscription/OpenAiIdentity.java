package me.bluefunny.atelier.subscription;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Instant;
import java.util.Base64;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import me.bluefunny.atelier.protocol.StrictJson;

final class OpenAiIdentity {
    static final String ISSUER = "https://auth.openai.com";
    private static final int MAX_ID_TOKEN_LENGTH = 32_768;

    private OpenAiIdentity() {
    }

    record Profile(String subject, String displayName) {
        @Override
        public String toString() {
            return "Verified ChatGPT profile";
        }
    }

    static Profile verify(String token, JsonObject jwks, String clientId, String nonce, Instant now) {
        return verify(token, jwks, clientId, nonce, now, false);
    }

    private static void require(boolean valid, String message) {
        if (!valid) {
            throw new SignIn.Failure(SignIn.Reason.INVALID_IDENTITY, message);
        }
    }

    static Profile verify(String token, JsonObject jwks, String clientId, String nonce, Instant now,
            boolean refreshing) {
        try {
            require(token != null && token.length() <= MAX_ID_TOKEN_LENGTH, "Missing or oversized id_token");
            String[] parts = token.split("\\.", -1);
            if (parts.length != 3) {
                throw new IllegalArgumentException();
            }

            JsonObject header = parseObject(utf8(decode(parts[0])));
            if (!"RS256".equals(string(header, "alg")) || header.has("crit") || header.has("b64")) {
                throw new IllegalArgumentException();
            }
            var signature = Signature.getInstance("SHA256withRSA");
            signature.initVerify(KeyFactory.getInstance("RSA").generatePublic(key(jwks, string(header, "kid"))));
            signature.update((parts[0] + '.' + parts[1]).getBytes(StandardCharsets.US_ASCII));
            require(signature.verify(decode(parts[2])), "Invalid id_token signature");

            JsonObject claims = parseObject(utf8(decode(parts[1])));
            long expiration = integer(claims, "exp");
            long issuedAt = integer(claims, "iat");
            long current = now.getEpochSecond();
            String subject = string(claims, "sub");
            require(ISSUER.equals(string(claims, "iss")), "Invalid id_token issuer (iss)");
            require(audience(claims, clientId), "Invalid id_token audience (aud or azp)");
            require(expiration > current, "Expired id_token (exp)");
            require(issuedAt < expiration, "Invalid id_token lifetime (iat >= exp)");
            require(issuedAt <= current + 60, "Invalid id_token issued-at claim (iat)");
            require(!claims.has("nbf") || integer(claims, "nbf") <= current + 60,
                    "Invalid id_token not-before claim (nbf)");
            require((refreshing && !claims.has("nonce")) || constantTimeEquals(nonce, string(claims, "nonce")),
                    "Invalid id_token nonce");
            require(subject != null && !subject.isBlank(), "Missing id_token subject (sub)");

            String name = string(claims, "name");
            if (name == null || name.isBlank()) {
                String email = string(claims, "email");
                if (email != null && email.indexOf('@') > 0) {
                    name = email.substring(0, 1) + "***" + email.substring(email.indexOf('@'));
                }
            }

            if (name != null) {
                name = name.replaceAll("[\\p{Cc}\\p{Cf}§]", "").strip();
            }
            return new Profile(subject, name);
        } catch (SignIn.Failure failure) {
            throw failure;
        } catch (GeneralSecurityException | IOException | RuntimeException invalid) {
            throw new SignIn.Failure(SignIn.Reason.INVALID_IDENTITY,
                    "Invalid id_token or signing key (" + invalid.getClass().getSimpleName() + ")");
        }
    }

    private static boolean audience(JsonObject claims, String clientId) {
        JsonElement audience = claims.get("aud");
        String authorizedParty = string(claims, "azp");
        if ((claims.has("azp") && !clientId.equals(authorizedParty)) || audience == null) {
            return false;
        }
        if (!audience.isJsonArray()) {
            return clientId.equals(string(claims, "aud"));
        }

        JsonArray values = audience.getAsJsonArray();
        if (values.size() > 1 && !clientId.equals(authorizedParty)) {
            return false;
        }
        boolean includesClient = false;
        for (JsonElement value : values) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                return false;
            }

            includesClient |= clientId.equals(value.getAsString());
        }
        return includesClient;
    }

    private static RSAPublicKeySpec key(JsonObject jwks, String keyId) {
        if (keyId == null || keyId.isBlank()) {
            throw new IllegalArgumentException();
        }
        JsonObject match = null;
        for (JsonElement element : jwks.getAsJsonArray("keys")) {
            JsonObject candidate = element.getAsJsonObject();
            if (keyId.equals(string(candidate, "kid"))) {
                if (match != null) {
                    throw new IllegalArgumentException();
                }

                match = candidate;
            }
        }
        if (match == null || !"RSA".equals(string(match, "kty")) || !"RS256".equals(string(match, "alg"))
                || !"sig".equals(string(match, "use"))) {
            throw new IllegalArgumentException();
        }

        var modulus = new BigInteger(1, decode(string(match, "n")));
        var exponent = new BigInteger(1, decode(string(match, "e")));
        if (modulus.bitLength() < 2048 || modulus.bitLength() > 8192 || exponent.bitLength() < 2
                || exponent.bitLength() > 32 || !exponent.testBit(0)) {
            throw new IllegalArgumentException();
        }

        return new RSAPublicKeySpec(modulus, exponent);
    }

    static boolean constantTimeEquals(String expected, String actual) {
        return expected != null && actual != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }

    static String base64(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private static byte[] decode(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException();
        }
        return Base64.getUrlDecoder().decode(value);
    }

    static String utf8(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString()
                : null;
    }

    static long integer(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException();
        }

        return value.getAsBigDecimal().longValueExact();
    }

    static JsonObject parseObject(String source) throws IOException {
        try (var reader = new JsonReader(new StringReader(source))) {
            StrictJson.validate(source);
            reader.setLenient(false);
            JsonObject object = readValue(reader, 0).getAsJsonObject();
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IOException();
            }

            return object;
        }
    }

    private static JsonElement readValue(JsonReader reader, int depth) throws IOException {
        if (depth > 32) {
            throw new IOException();
        }
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                var object = new JsonObject();
                reader.beginObject();

                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if (object.has(key)) {
                        throw new IOException();
                    }

                    object.add(key, readValue(reader, depth + 1));
                }
                reader.endObject();
                yield object;
            }

            case BEGIN_ARRAY -> {
                var array = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) {
                    array.add(readValue(reader, depth + 1));
                }

                reader.endArray();
                yield array;
            }
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NUMBER -> new JsonPrimitive(new BigDecimal(reader.nextString()));
            case STRING -> new JsonPrimitive(reader.nextString());
            case NULL -> {
                reader.nextNull();
                yield JsonNull.INSTANCE;
            }

            default -> throw new IOException();
        };
    }
}
