package com.starnoh.kraAppBackend.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.starnoh.kraAppBackend.config.KraConfig;
import com.starnoh.kraAppBackend.controller.FileNillReturnController;
import com.starnoh.kraAppBackend.dto.FileReturnsDto;
import java.time.Clock;
import java.time.Instant;
import okhttp3.Credentials;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(OutputCaptureExtension.class)
@Isolated("Temporarily enables RestTemplate debug logging")
class KraPrivacyTests {
    private static final String KEY = "synthetic-consumer-key";
    private static final String SECRET = "synthetic-consumer-secret";
    private static final String TOKEN = "synthetic-bearer-token";
    private static final String PIN = "synthetic-taxpayer-pin";
    private static final String AUTH = Credentials.basic(KEY, SECRET);
    private static final String TOKEN_JSON = """
            {"access_token":"%s","expires_in":3600}
            """.formatted(TOKEN);
    private static final String URL = "https://sbx.kra.go.ke/dtd/return/v1/nil";

    private int tokenRequests;
    private final RestTemplate http = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
    private final Logger logger = (Logger) LoggerFactory.getLogger(RestTemplate.class);
    private final ListAppender<ILoggingEvent> events = new ListAppender<>();
    private Level previousLevel;

    @BeforeEach
    void captureHttpDebugLogs() {
        previousLevel = logger.getLevel();
        events.start();
        logger.addAppender(events);
        logger.setLevel(Level.DEBUG);
    }

    @AfterEach
    void restoreHttpLogger() {
        logger.setLevel(previousLevel);
        logger.detachAppender(events);
        events.stop();
    }

    @Test
    void sendsCredentialsAndPinOnlyToTheirIntendedEndpoints(CapturedOutput output) {
        server.expect(requestTo(URL))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(content().json("""
                        {"TAXPAYERDETAILS":{"TaxpayerPIN":"%s","ObligationCode":"1","Month":"12","Year":"2025"}}
                        """.formatted(PIN), JsonCompareMode.STRICT))
                .andRespond(withSuccess("receipt", MediaType.TEXT_PLAIN));

        assertThat(service(200, TOKEN_JSON).fileReturns(request())).isEqualTo("receipt");
        server.verify();
        assertFilingLogRedacted();
        assertRedacted(output.getAll());
    }

    @Test
    void hidesRejectedTokenResponseAndDoesNotSubmit(CapturedOutput output) {
        assertSafeFailure(service(401, "private-upstream-detail " + SECRET), output);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "private-upstream-detail",
            "{\"access_token\":\"%s\",\"expires_in\":3600} {}",
            "{\"access_token\":\"%s\",\"expires_in\":3600} trailing",
            "{'access_token':'%s','expires_in':3600}",
            "{\"access_token\":\"%s\",\"expires_in\":3600,\"expires_in\":120}",
            "{\"access_token\":\"%s\"}",
            "{\"access_token\":\"%s\",\"expires_in\":0}",
            "{\"access_token\":\"%s\",\"expires_in\":10.5}",
            "{\"access_token\":\"%s\",\"expires_in\":\"1.5\"}",
            "{\"access_token\":\"%s\",\"expires_in\":true}",
            "{\"access_token\":\"%s\",\"expires_in\":9223372036854775807}",
            "{\"access_token\":\"%s\\n\",\"expires_in\":3600}"
    })
    void hidesMalformedTokenResponseAndDoesNotSubmit(String body, CapturedOutput output) {
        assertSafeFailure(service(200, body.formatted(TOKEN)), output);
        server.verify();
    }

    @Test
    void hidesFilingErrorBodyFromLogsAndCaller(CapturedOutput output) throws Exception {
        server.expect(requestTo(URL))
                .andRespond(withBadRequest().body("private-upstream-detail " + PIN));
        var controller = new FileNillReturnController(service(200, TOKEN_JSON));
        var response = MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/api/v1/nil-returns").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taxPayerPIN\":\"" + PIN + "\",\"year\":\"2025\"}"))
                .andExpect(status().isBadGateway())
                .andReturn().getResponse();
        assertRedacted(response.getContentAsString() + response.getErrorMessage());
        assertFilingLogRedacted();
        assertRedacted(output.getAll());
        server.verify();
    }

    @Test
    void refreshesOnlyOnTheNextRequestAfterUnauthorized(CapturedOutput output) {
        server.expect(requestTo(URL)).andRespond(
                org.springframework.test.web.client.response.MockRestResponseCreators
                        .withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo(URL)).andRespond(withSuccess("receipt", MediaType.TEXT_PLAIN));
        var filing = service(200, TOKEN_JSON);
        assertSafeFailure(filing, output);
        assertThat(tokenRequests).isOne();
        assertThat(filing.fileReturns(request())).isEqualTo("receipt");
        assertThat(tokenRequests).isEqualTo(2);
        server.verify();
    }

    @Test
    void acceptsWholeSecondsEncodedAsADecimalString() {
        server.expect(requestTo(URL)).andRespond(withSuccess("receipt", MediaType.TEXT_PLAIN));
        var filing = service(200, TOKEN_JSON.replace("3600", "\"3600\""));
        assertThat(filing.fileReturns(request())).isEqualTo("receipt");
        server.verify();
    }

    @Test
    void reusesShortLivedTokensWhileTheyAreFresh() {
        server.expect(requestTo(URL)).andRespond(withSuccess("first", MediaType.TEXT_PLAIN));
        server.expect(requestTo(URL)).andRespond(withSuccess("second", MediaType.TEXT_PLAIN));
        var filing = service(200, TOKEN_JSON.replace("3600", "30"));
        assertThat(filing.fileReturns(request())).isEqualTo("first");
        assertThat(filing.fileReturns(request())).isEqualTo("second");
        assertThat(tokenRequests).isOne();
        server.verify();
    }

    @Test
    void missingEnvironmentCredentialsStopBeforeAnyHttpCall() throws Exception {
        var defaults = new java.util.Properties();
        try (var input = getClass().getResourceAsStream("/application.properties")) {
            defaults.load(input);
        }
        var sources = new org.springframework.core.env.MutablePropertySources();
        var environment = new org.springframework.core.env.PropertySourcesPropertyResolver(sources);
        var config = new KraConfig() {
            @Override public String getConsumerKey() {
                return environment.resolveRequiredPlaceholders(defaults.getProperty("kra.consumer.key"));
            }
            @Override public String getConsumerSecret() {
                return environment.resolveRequiredPlaceholders(defaults.getProperty("kra.consumer.secret"));
            }
        };
        var auth = new KraAuthService(config, request -> {
            throw new AssertionError("Authentication attempted without configured credentials");
        });
        var error = catchThrowableOfType(IllegalStateException.class, auth::getAccessToken);
        assertThat(error).hasMessage("KRA credentials not configured");
    }

    @Test
    void expiredOnArrivalTokenIsNeitherSentNorCached(CapturedOutput output) {
        var clock = org.mockito.Mockito.mock(Clock.class);
        Instant start = Instant.parse("2025-01-01T00:00:00Z");
        org.mockito.Mockito.when(clock.instant()).thenReturn(start, start.plusSeconds(30));
        var filing = service(200, TOKEN_JSON.replace("3600", "30"), clock);

        assertSafeFailure(filing, output);
        server.verify();
        server.reset();
        server.expect(requestTo(URL)).andRespond(withSuccess("receipt", MediaType.TEXT_PLAIN));
        assertThat(filing.fileReturns(request())).isEqualTo("receipt");
        assertThat(tokenRequests).isEqualTo(2);
        server.verify();
    }

    @Test
    void authenticationHasAnOverallDeadlineEvenWithContinuousNetworkActivity() {
        var auth = new KraAuthService(new KraConfig());
        var client = (OkHttpClient) org.springframework.test.util.ReflectionTestUtils
                .getField(auth, "client");
        assertThat(client.callTimeoutMillis()).isEqualTo(30_000);
    }

    private void assertFilingLogRedacted() {
        var messages = events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(messages).anyMatch(message -> message.contains("NilReturn[redacted]"));
        messages.forEach(this::assertRedacted);
    }

    private void assertSafeFailure(FileNillReturnsService service, CapturedOutput output) {
        ResponseStatusException failure = catchThrowableOfType(ResponseStatusException.class,
                () -> service.fileReturns(request()));
        assertRedacted(output.getAll());
        assertThat(failure).isNotNull().hasNoCause();
        assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertRedacted(failure.getMessage());
    }

    private void assertRedacted(String text) {
        assertThat(text).doesNotContain(KEY, SECRET, AUTH, TOKEN, PIN, "private-upstream-detail");
    }

    private FileReturnsDto request() {
        FileReturnsDto request = new FileReturnsDto();
        request.setTaxPayerPIN(PIN);
        request.setYear("2025");
        return request;
    }

    private FileNillReturnsService service(int status, String body) {
        return service(status, body, Clock.systemUTC());
    }

    private FileNillReturnsService service(int status, String body, Clock clock) {
        KraConfig config = new KraConfig() {
            @Override public String getConsumerKey() { return KEY; }
            @Override public String getConsumerSecret() { return SECRET; }
        };
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
            tokenRequests++;
            assertThat(chain.request().url().encodedPath()).isEqualTo("/v1/token/generate");
            assertThat(chain.request().header("Authorization")).isEqualTo(AUTH);
            return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("test")
                    .body(ResponseBody.create(body, okhttp3.MediaType.get("application/json")))
                    .build();
        }).build();
        return new FileNillReturnsService(new KraAuthService(config, client, clock), http);
    }
}
