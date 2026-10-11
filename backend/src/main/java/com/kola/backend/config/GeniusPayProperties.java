package com.kola.backend.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * GeniusPay, the Mobile Money aggregator used for cash-in (Wave, Orange Money, MTN, Moov, card),
 * bound from {@code app.geniuspay.*}.
 *
 * <p>The keys have no default on purpose: without them the deposit route answers 503 instead of
 * half-working. Sandbox and live share one base URL — the key prefix ({@code pk_sandbox_} /
 * {@code pk_live_}) picks the environment.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.geniuspay")
public class GeniusPayProperties {

    private String baseUrl = "https://geniuspay.ci/api/v1/merchant";

    /** Public key, sent as {@code X-API-Key}. */
    private String apiKey = "";

    /** Secret key, sent as {@code X-API-Secret}. Server-side only, never shipped to a client. */
    private String apiSecret = "";

    /** {@code whsec_...}, shown once when the webhook is created in the GeniusPay dashboard. */
    private String webhookSecret = "";

    /** Where GeniusPay sends the customer back after paying, or after giving up. */
    private String successUrl = "http://localhost:3002/operations/depot?statut=succes";
    private String errorUrl = "http://localhost:3002/operations/depot?statut=echec";

    /**
     * Public root of this API ({@code https://xxxx.ngrok-free.app} in dev). When set, a deposit
     * opened by the mobile app returns to {@code /api/v1/payments/retour-app}, which reopens the app;
     * unset, the app falls back to the web return URLs above.
     */
    private String publicBaseUrl = "";

    /** GeniusPay refuses less (documented minimum). */
    private long minimumAmount = 200;

    private Duration timeout = Duration.ofSeconds(20);

    /** Where GeniusPay sends the customer back: the app's bridge page, or the web space. */
    public String returnUrl(boolean fromApp, boolean success) {
        if (fromApp && !publicBaseUrl.isBlank()) {
            return publicBaseUrl.replaceAll("/+$", "") + "/api/v1/payments/retour-app?statut="
                    + (success ? "succes" : "echec");
        }
        return success ? successUrl : errorUrl;
    }

    public boolean isConfigured() {
        return !apiKey.isBlank() && !apiSecret.isBlank();
    }
}
