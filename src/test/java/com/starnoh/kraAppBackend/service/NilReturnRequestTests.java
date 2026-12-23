package com.starnoh.kraAppBackend.service;

import com.starnoh.kraAppBackend.config.KraConfig;
import com.starnoh.kraAppBackend.controller.FileNillReturnController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.HttpURLConnection;
import java.net.URI;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class NilReturnRequestTests {
    private static final String ENDPOINT = "/api/v1/nil-returns";
    private MockMvc mvc;
    private MockRestServiceServer server;
    private int authCalls;

    @Test
    void defaultFilingClientBoundsConnectionAndReadWaits() throws Exception {
        var service = new FileNillReturnsService(new KraAuthService(new KraConfig()));
        RestTemplate template = (RestTemplate) ReflectionTestUtils.getField(service, "restTemplate");
        // Prepare the connection without connecting or sending any data.
        var connection = (HttpURLConnection) URI.create("http://localhost/").toURL().openConnection();
        ReflectionTestUtils.invokeMethod(template.getRequestFactory(), "prepareConnection",
                connection, "POST");
        assertThat(connection.getConnectTimeout()).isEqualTo(10_000);
        assertThat(connection.getReadTimeout()).isEqualTo(30_000);
    }

    @BeforeEach
    void setUp() {
        RestTemplate http = new RestTemplate();
        server = MockRestServiceServer.bindTo(http).build();
        KraAuthService auth = new KraAuthService(new KraConfig()) {
            @Override
            public String getAccessToken() {
                authCalls++;
                return "synthetic-token";
            }
        };
        var controller = new FileNillReturnController(new FileNillReturnsService(auth, http));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2023", "2025"})
    void forwardsTheSelectedYearWithoutChangingTheAnnualReturn(String year) throws Exception {
        server.expect(requestTo("https://sbx.kra.go.ke/dtd/return/v1/nil"))
                .andExpect(content().json("""
                        {"TAXPAYERDETAILS":{"TaxpayerPIN":"test-pin","ObligationCode":"1","Month":"12","Year":"%s"}}
                        """.formatted(year), JsonCompareMode.STRICT))
                .andRespond(withSuccess("receipt", MediaType.TEXT_PLAIN));

        mvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taxPayerPIN":"test-pin","year":"%s"}
                                """.formatted(year)))
                .andExpect(status().isOk());
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"\"", "\"  \"", "{", "{} null", "[]", "{}"})
    void rejectsMissingOrMalformedJsonReceipts(String body) throws Exception {
        server.expect(requestTo("https://sbx.kra.go.ke/dtd/return/v1/nil"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        var result = mvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taxPayerPIN":"test-pin","year":"2025"}
                                """))
                .andExpect(status().isBadGateway()).andReturn().getResponse();
        assertThat(result.getErrorMessage()).contains("check filing status");
        assertThat(authCalls).isOne();
        server.verify();
    }

    @Test
    void pendingFilingKeepsAcceptedStatusWithoutForwardingUpstreamHeaders() throws Exception {
        server.expect(requestTo("https://sbx.kra.go.ke/dtd/return/v1/nil"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                        .withStatus(org.springframework.http.HttpStatus.ACCEPTED)
                        .header("Set-Cookie", "upstream=synthetic")
                        .body("pending").contentType(MediaType.TEXT_PLAIN));
        var result = mvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taxPayerPIN":"test-pin","year":"2025"}
                                """))
                .andExpect(status().isAccepted()).andReturn().getResponse();
        assertThat(result.getContentAsString()).isEqualTo("pending");
        assertThat(result.getHeader("Set-Cookie")).isNull();
        assertThat(result.getHeader("Cache-Control")).contains("no-store");
        server.verify();
    }

    @Test
    void passesThroughANonemptyJsonReceipt() throws Exception {
        String receipt = "{\"receipt\":\"synthetic\"}";
        server.expect(requestTo("https://sbx.kra.go.ke/dtd/return/v1/nil"))
                .andRespond(withSuccess(receipt, MediaType.APPLICATION_JSON));
        var result = mvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taxPayerPIN":"test-pin","year":"2025"}
                                """))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(result.getContentAsString()).isEqualTo(receipt);
        assertThat(result.getContentType()).startsWith("application/json");
        assertThat(result.getHeader("Cache-Control")).contains("no-store");
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\n\t"})
    void doesNotReportSuccessWithoutAConfirmation(String body) throws Exception {
        server.expect(requestTo("https://sbx.kra.go.ke/dtd/return/v1/nil"))
                .andRespond(withSuccess(body, MediaType.TEXT_PLAIN));

        var response = mvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"taxPayerPIN":"test-pin","year":"2025"}
                                """))
                .andExpect(status().isBadGateway())
                .andReturn().getResponse();
        assertThat(response.getErrorMessage()).contains("check filing status").doesNotContain("test-pin");
        assertThat(authCalls).isEqualTo(1);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"taxPayerPIN\":\"first\",\"taxPayerPIN\":\"test-pin\",\"year\":\"2025\"}",
            "{\"taxPayerPIN\":null,\"taxPayerPIN\":\"test-pin\",\"year\":\"2025\"}",
            "{\"taxPayerPIN\":\"test-pin\",\"year\":\"2023\",\"year\":\"2025\"}",
            "{\"taxPayerPIN\":\"test-pin\",\"year\":null,\"year\":\"2025\"}",
            "{\"taxPayerPIN\":false,\"year\":\"2025\"}",
            "{\"taxPayerPIN\":12345,\"year\":\"2025\"}",
            "{\"taxPayerPIN\":true,\"year\":\"2025\"}",
            "{\"taxPayerPIN\":\"test-pin\"}",
            "{\"taxPayerPIN\":\"test-pin\",\"year\":null}",
            "{\"taxPayerPIN\":\"test-pin\",\"year\":\"\"}",
            "{\"taxPayerPIN\":\"test-pin\",\"year\":\"25\"}",
            "{\"taxPayerPIN\":\"test-pin\",\"year\":\"20XX\"}",
            "{\"taxPayerPIN\":\"test-pin\",\"year\":\"0000\"}",
            "{\"taxPayerPIN\":\"test-pin\",\"year\":\"9999\"}",
            "{\"year\":\"2025\"}",
            "{\"taxPayerPIN\":\"   \",\"year\":\"2025\"}",
            "{\"taxPayerPIN\":\"\\u00a0\",\"year\":\"2025\"}",
            "{\"taxPayerPIN\":\"\\u200b\",\"year\":\"2025\"}",
            "{\"taxPayerPIN\":\"test-pin\\n\",\"year\":\"2025\"}",
            "{\"taxPayerPIN\":\"test-pin\\u0000\",\"year\":\"2025\"}"
    })
    void rejectsInvalidRequestsBeforeAuthentication(String body) throws Exception {
        var response = mvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse();
        assertThat(response.getContentAsString() + response.getErrorMessage()).doesNotContain("test-pin");
        assertThat(authCalls).isZero();
        server.verify();
    }
}
