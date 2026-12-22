package com.starnoh.kraAppBackend.service;

import com.starnoh.kraAppBackend.config.KraConfig;
import com.starnoh.kraAppBackend.controller.FileNillReturnController;
import com.starnoh.kraAppBackend.dto.FileReturnsDto;
import okhttp3.Credentials;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

    private final RestTemplate http = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();

    @Test
    void sendsCredentialsAndPinOnlyToTheirIntendedEndpoints(CapturedOutput output) {
        server.expect(requestTo(URL))
                .andExpect(header("Authorization", "Bearer " + TOKEN))
                .andExpect(content().json("""
                        {"TAXPAYERDETAILS":{"TaxpayerPIN":"%s","ObligationCode":"1","Month":"12","Year":"2000"}}
                        """.formatted(PIN), JsonCompareMode.STRICT))
                .andRespond(withSuccess("receipt", MediaType.TEXT_PLAIN));

        assertThat(service(200, TOKEN_JSON).fileReturns(request())).isEqualTo("receipt");
        server.verify();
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
            "{\"access_token\":\"%s\"}",
            "{\"access_token\":\"%s\",\"expires_in\":0}",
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
                        .content("{\"taxPayerPIN\":\"" + PIN + "\"}"))
                .andExpect(status().isBadGateway())
                .andReturn().getResponse();
        assertRedacted(response.getContentAsString() + response.getErrorMessage());
        assertRedacted(output.getAll());
        server.verify();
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
        return request;
    }

    private FileNillReturnsService service(int status, String body) {
        KraConfig config = new KraConfig() {
            @Override public String getConsumerKey() { return KEY; }
            @Override public String getConsumerSecret() { return SECRET; }
        };
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain -> {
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
        return new FileNillReturnsService(new KraAuthService(config, client), http);
    }
}
