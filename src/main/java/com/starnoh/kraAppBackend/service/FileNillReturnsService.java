package com.starnoh.kraAppBackend.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.starnoh.kraAppBackend.dto.FileReturnsDto;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.time.Year;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

@Service
public class FileNillReturnsService {

    private static final JsonMapper RECEIPTS = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final KraAuthService kraAuthService;
    private final RestTemplate restTemplate;

    @Autowired
    public FileNillReturnsService(KraAuthService kraAuthService) {
        this(kraAuthService, filingClient());
    }

    private static RestTemplate filingClient() {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(30_000);
        return new RestTemplate(factory);
    }

    FileNillReturnsService(KraAuthService kraAuthService, RestTemplate restTemplate) {
        this.kraAuthService = kraAuthService;
        this.restTemplate = restTemplate;
    }

    public String fileReturns(FileReturnsDto request) {
        return fileReturnsResponse(request).getBody();
    }

    public ResponseEntity<String> fileReturnsResponse(FileReturnsDto request) {
        String taxPayerPIN = request.getTaxPayerPIN();
        String year = request.getYear();
        if (taxPayerPIN == null
                || taxPayerPIN.codePoints().anyMatch(c -> Character.isISOControl(c)
                        || Character.getType(c) == Character.FORMAT)
                || taxPayerPIN.codePoints().allMatch(c -> Character.isSpaceChar(c)
                        || Character.isWhitespace(c))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A taxpayer PIN is required");
        }
        if (year == null || !year.matches("[1-9][0-9]{3}")
                || Integer.parseInt(year) > Year.now(ZoneId.of("Africa/Nairobi")).getValue()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Provide a four-digit filing year that is not in the future");
        }

        try {
            String accessToken = kraAuthService.getAccessToken();

            String url = "https://sbx.kra.go.ke/dtd/return/v1/nil";
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth(accessToken);
            headers.setContentType(MediaType.APPLICATION_JSON);

            /*

              For now , we want to create an application that files nill returns for individual resident with no income
              taxPayerPIN = KRA PIN

              obligationCode = Obligation unique identifier tied to a certain tax obligation.
                Possible Values:
                "1" - Income Tax - Individual Resident
                "2" - Income Tax - Individual Non-Resident
                "3" - Income Tax - Individual Partnership
                "4" - Income Tax - Company
                "5" - Value Added Tax (VAT)
                "6" - Income Tax - PAYE
                "7" - Excise
                "8" - Income Tax - Rent Income (MRI)



                month = Month of the respective monthly return for which taxpayer wants to file NIL return (in two digit format e.g. "01" for January)

                NOTE - For annual returns, indicate the month as per the accounting period e.g. For Individual Returns the value should be "12" for December

                year = Year of the respective monthly return for which taxpayer wants to file NIL return (in four digit format e.g. "2025")



            * */


            String obligationCode = "1";
            String month = "12";

            Map<String, String> body = new HashMap<>();
            body.put("TaxpayerPIN" , taxPayerPIN);
            body.put("ObligationCode" , obligationCode);
            body.put("Month" , month);
            body.put("Year" , year);

            HttpEntity<NilReturn> entity = new HttpEntity<>(new NilReturn(body), headers);
            ResponseEntity<String> response;
            try {
                response = restTemplate.postForEntity(url, entity, String.class);
            } catch (HttpClientErrorException ex) {
                if (ex.getStatusCode().value() == 401) {
                    kraAuthService.invalidateIfCurrent(accessToken);
                }
                throw ex;
            }
            if (!response.getStatusCode().is2xxSuccessful()) {
                throw new RestClientException("KRA rejected the request");
            }
            String confirmation = response.getBody();
            if (!hasConfirmation(confirmation, response.getHeaders().getContentType())) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "No confirmation from KRA; check filing status before resubmitting");
            }
            // Rebuild the response so upstream cookies and credentials never propagate.
            MediaType type = response.getHeaders().getContentType();
            var result = ResponseEntity.status(response.getStatusCode())
                    .cacheControl(org.springframework.http.CacheControl.noStore());
            if (type != null && MediaType.APPLICATION_JSON.isCompatibleWith(type)) {
                result.contentType(MediaType.APPLICATION_JSON);
            }
            return result.body(confirmation);
        } catch (RestClientException | IllegalStateException e) {
            // KRA errors may echo the PIN or credentials. Do not propagate the raw exception.
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "KRA request failed");
        }
    }

    private static boolean hasConfirmation(String body, MediaType type) {
        if (body == null || body.isBlank()) return false;
        if (type == null || !MediaType.APPLICATION_JSON.isCompatibleWith(type)) return true;
        try {
            var value = RECEIPTS.readTree(body);
            if (value == null || value.isNull() || value.isMissingNode()) return false;
            if (value.isString()) return !value.asString().isBlank();
            return !value.isContainer() || !value.isEmpty();
        } catch (JacksonException ignored) {
            // Keep the raw response out of logs and exception messages.
            return false;
        }
    }

    private record NilReturn(@JsonProperty("TAXPAYERDETAILS") Map<String, String> details) {
        // RestTemplate includes the body in DEBUG logs via toString().
        @Override
        public String toString() {
            return "NilReturn[redacted]";
        }
    }
}
