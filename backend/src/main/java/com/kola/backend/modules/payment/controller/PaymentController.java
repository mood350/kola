package com.kola.backend.modules.payment.controller;

import com.kola.backend.common.dto.ApiResponse;
import com.kola.backend.common.enums.Currency;
import com.kola.backend.modules.auth.security.CurrentUser;
import com.kola.backend.modules.payment.service.DepositService;
import com.kola.backend.modules.transaction.entity.Transaction;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

/** Mobile Money cash-in through GeniusPay, and the notification route GeniusPay calls back. */
@RestController
@RequiredArgsConstructor
@Tag(name = "Payments", description = "Dépôt Mobile Money via GeniusPay")
public class PaymentController {

    private final DepositService depositService;

    /** {@code channel = "APP"} when the mobile app asks: GeniusPay then returns to the app, not the web space. */
    public record DepositRequest(
            @NotNull Currency currency,
            @NotNull @DecimalMin(value = "0.01", message = "Le montant doit être supérieur à zéro") BigDecimal amount,
            String channel) {
    }

    /** {@code checkoutUrl} is where the customer pays; the balance moves only once GeniusPay confirms. */
    public record DepositResponse(String reference, String status, BigDecimal amount, Currency currency,
                                  String checkoutUrl) {
        static DepositResponse of(Transaction tx) {
            return new DepositResponse(tx.getReference(), tx.getStatus().name(), tx.getAmount(),
                    tx.getCurrency(), tx.getPaymentUrl());
        }
    }

    @PostMapping("/api/v1/payments/deposits")
    @Operation(summary = "Ouvrir un dépôt Mobile Money — 202, crédité à la confirmation de l'opérateur")
    public ResponseEntity<ApiResponse<DepositResponse>> deposit(
            @AuthenticationPrincipal CurrentUser currentUser,
            @Valid @RequestBody DepositRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        Transaction tx = depositService.initiate(currentUser.id(), request.currency(), request.amount(),
                idempotencyKey, "APP".equalsIgnoreCase(request.channel()));
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.ok("Dépôt ouvert", DepositResponse.of(tx)));
    }

    /**
     * Where GeniusPay sends a customer who paid from the mobile app: a browser page cannot be a
     * custom-scheme URL for GeniusPay, so this page hands over to {@code kola://app/depot}. Public,
     * and proves nothing — the balance moves only on GeniusPay's confirmation. {@code statut} is
     * reduced to one of two fixed values, so nothing from the query string reaches the page.
     */
    @GetMapping(value = "/api/v1/payments/retour-app", produces = MediaType.TEXT_HTML_VALUE)
    @Operation(summary = "Retour de paiement vers l'application mobile")
    public String appReturn(@RequestParam(value = "statut", required = false) String statut) {
        String target = "kola://app/depot?statut=" + ("succes".equals(statut) ? "succes" : "echec");
        return """
                <!doctype html><html lang="fr"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>Retour à Kola</title></head>
                <body style="font-family:sans-serif;text-align:center;padding:48px 16px">
                <p>Retour à l'application Kola…</p>
                <p><a href="%1$s" style="display:inline-block;padding:14px 22px;background:#2E32C7;color:#fff;border-radius:12px;text-decoration:none">Ouvrir Kola</a></p>
                <script>location.href = "%1$s";</script>
                </body></html>
                """.formatted(target);
    }

    /**
     * Public: the HMAC signature is the only lock. The body is taken as the raw string GeniusPay
     * signed — parsing and re-serialising it would break a genuine signature.
     */
    @PostMapping("/api/v1/webhooks/geniuspay")
    @Operation(summary = "Notification GeniusPay (signée)")
    public ResponseEntity<Void> geniusPayWebhook(
            @RequestHeader(value = "X-Webhook-Signature", required = false) String signature,
            @RequestHeader(value = "X-Webhook-Timestamp", required = false) String timestamp,
            @RequestBody String rawBody) {
        depositService.handleWebhook(signature, timestamp, rawBody);
        return ResponseEntity.ok().build();
    }
}
