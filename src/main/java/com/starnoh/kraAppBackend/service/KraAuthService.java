package com.starnoh.kraAppBackend.service;

import com.starnoh.kraAppBackend.config.KraConfig;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.Clock;
import java.util.Base64;

@Service
public class KraAuthService {

    private static final JsonMapper TOKEN_JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();

    private final KraConfig kraConfig;
    private final Call.Factory client;
    private final Clock clock;
    private String accessToken;
    private Instant expiryTime;

    @Autowired
    public KraAuthService(KraConfig kraConfig) {
        // Bound the whole exchange while other requests wait for token refresh.
        this(kraConfig, new OkHttpClient.Builder()
                .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .build());
    }

    KraAuthService(KraConfig kraConfig, Call.Factory client) {
        this(kraConfig, client, Clock.systemUTC());
    }

    KraAuthService(KraConfig kraConfig, Call.Factory client, Clock clock) {
        this.clock = clock;
        this.kraConfig = kraConfig;
        this.client = client;
    }

    public synchronized String getAccessToken() {
        if (accessToken == null || !clock.instant().isBefore(expiryTime)) {
            try {
                generateNewToken();
            } catch (IOException | JacksonException | DateTimeException | ArithmeticException e) {
                // Parsing errors can include the original token response.
                throw new IllegalStateException("KRA authentication failed");
            }
        }
        return accessToken;
    }

    // A delayed 401 must not clear a newer token from a concurrent refresh.
    synchronized void invalidateIfCurrent(String rejectedToken) {
        if (rejectedToken.equals(accessToken)) {
            accessToken = null;
            expiryTime = null;
        }
    }

    private void generateNewToken() throws IOException {
        String consumerKey = kraConfig.getConsumerKey();
        String consumerSecret = kraConfig.getConsumerSecret();

        if (consumerKey == null || consumerKey.isBlank() ||
                consumerSecret == null || consumerSecret.isBlank()) {
            throw new IllegalStateException("KRA credentials not configured");
        }

        String credentials = consumerKey + ":" + consumerSecret;
        String encoded = Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));

        Request request = new Request.Builder()
                .url("https://sbx.kra.go.ke/v1/token/generate?grant_type=client_credentials")
                .header("Authorization", "Basic " + encoded)
                .get()
                .build();

        // Account conservatively for the time spent obtaining and reading the token.
        Instant requestedAt = clock.instant();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IllegalStateException("KRA authentication failed");
            }

            var json = TOKEN_JSON.readTree(response.body().string());
            if (json == null || !json.isObject() || !json.path("access_token").isString()) {
                throw new IllegalStateException("Invalid KRA token response");
            }
            String token = json.get("access_token").asString();
            if (token.isEmpty() || token.chars().anyMatch(c -> c < 33 || c > 126)) {
                throw new IllegalStateException("Invalid KRA access token");
            }
            var seconds = json.path("expires_in");
            if (!seconds.isIntegralNumber() && !seconds.isString()) {
                throw new IllegalStateException("Invalid KRA token lifetime");
            }
            String lifetime = seconds.asString();
            if (!lifetime.matches("[0-9]+")) {
                throw new IllegalStateException("Invalid KRA token lifetime");
            }
            long expiresIn;
            try {
                expiresIn = Long.parseLong(lifetime);
            } catch (NumberFormatException ex) {
                throw new IllegalStateException("Invalid KRA token lifetime");
            }
            if (expiresIn <= 0) {
                throw new IllegalStateException("Invalid KRA token lifetime");
            }

            // Publish the token only after the whole response has been validated.
            long refreshMargin = Math.min(60L, expiresIn / 10);
            Instant expiresAt = requestedAt.plusSeconds(expiresIn);
            if (!clock.instant().isBefore(expiresAt)) {
                throw new IllegalStateException("KRA access token already expired");
            }
            expiryTime = expiresAt.minusSeconds(refreshMargin);
            accessToken = token;
        }
    }
}
