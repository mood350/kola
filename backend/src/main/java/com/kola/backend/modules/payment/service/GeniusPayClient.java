package com.kola.backend.modules.payment.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.kola.backend.config.GeniusPayProperties;
import com.kola.backend.exception.ServiceUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.util.Map;

/**
 * GeniusPay's merchant API (https://geniuspay.ci/docs/api): open a payment, read it back.
 *
 * <p>No {@code payment_method} is sent, so GeniusPay answers with its hosted checkout page and the
 * customer picks Wave, Orange Money, MTN, Moov or a card there. That is the documented default and
 * the one path that needs no per-operator authorisation on the merchant account.
 *
 * <p>Plain HTTP rather than GeniusPay's Java SDK: the SDK is not published to any Maven repository
 * (it is built and installed locally), and two calls do not justify vendoring it.
 */
@Slf4j
@Component
public class GeniusPayClient {

    private final GeniusPayProperties properties;
    private final RestClient restClient;

    public GeniusPayClient(GeniusPayProperties properties) {
        this.properties = properties;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) properties.getTimeout().toMillis());
        factory.setReadTimeout((int) properties.getTimeout().toMillis());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /** What Kola needs back from a payment: whose it is, where to pay it, and where it stands. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Payment(String reference,
                          BigDecimal amount,
                          String currency,
                          String status,
                          @JsonProperty("checkout_url") String checkoutUrl,
                          @JsonProperty("payment_url") String paymentUrl) {

        /** The checkout page when GeniusPay returned one, else the direct gateway link. */
        public String payUrl() {
            return checkoutUrl != null && !checkoutUrl.isBlank() ? checkoutUrl : paymentUrl;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Envelope(boolean success, Payment data) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Customer(String name, String phone, String country) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record CreatePayment(BigDecimal amount,
                         String currency,
                         String description,
                         Customer customer,
                         @JsonProperty("success_url") String successUrl,
                         @JsonProperty("error_url") String errorUrl,
                         Map<String, String> metadata) {
    }

    /**
     * Opens a checkout for {@code amount}. {@code kolaReference} travels in the metadata so a
     * payment seen in the GeniusPay dashboard can be traced back to its ledger row.
     */
    public Payment createPayment(BigDecimal amount, String currency, String description,
                                 String customerName, String customerPhone, String customerCountry,
                                 String kolaReference, String successUrl, String errorUrl) {
        CreatePayment body = new CreatePayment(amount, currency, description,
                new Customer(customerName, customerPhone, customerCountry),
                successUrl, errorUrl,
                Map.of("kola_reference", kolaReference));
        return call("create payment", () -> restClient.post()
                .uri(properties.getBaseUrl() + "/payments")
                .headers(h -> {
                    h.set("X-API-Key", properties.getApiKey());
                    h.set("X-API-Secret", properties.getApiSecret());
                })
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(new ParameterizedTypeReference<Envelope>() { }));
    }

    /** The payment as GeniusPay sees it now — the only source a settlement trusts. */
    public Payment getPayment(String reference) {
        return call("get payment " + reference, () -> restClient.get()
                .uri(properties.getBaseUrl() + "/payments/{reference}", reference)
                .headers(h -> {
                    h.set("X-API-Key", properties.getApiKey());
                    h.set("X-API-Secret", properties.getApiSecret());
                })
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .body(new ParameterizedTypeReference<Envelope>() { }));
    }

    private Payment call(String what, java.util.function.Supplier<Envelope> request) {
        Envelope envelope;
        try {
            envelope = request.get();
        } catch (RestClientResponseException ex) {
            // The keys travel in headers, never in this message: safe to log.
            log.error("GeniusPay {} refused: HTTP {} {}", what, ex.getStatusCode().value(),
                    ex.getResponseBodyAsString());
            throw new ServiceUnavailableException("Le paiement Mobile Money est momentanément indisponible.");
        } catch (RestClientException ex) {
            log.error("GeniusPay {} failed: {}", what, ex.getMessage());
            throw new ServiceUnavailableException("Le paiement Mobile Money est momentanément indisponible.");
        }
        if (envelope == null || !envelope.success() || envelope.data() == null) {
            log.error("GeniusPay {} answered without data", what);
            throw new ServiceUnavailableException("Le paiement Mobile Money est momentanément indisponible.");
        }
        return envelope.data();
    }
}
