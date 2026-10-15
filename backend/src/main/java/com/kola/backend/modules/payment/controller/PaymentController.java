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
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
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
     * Where GeniusPay sends a customer who paid from the mobile app: GeniusPay only accepts http(s)
     * return URLs, so this route hands over to {@code kola://app/depot}. A 302, not a page: browsers
     * open an app from a redirect of a tapped navigation, but block a script doing it without a tap.
     * Public, and proves nothing — the balance moves only on GeniusPay's confirmation.
     * {@code statut} is reduced to one of two fixed values, so nothing from the query string leaks out.
     */
    @GetMapping("/api/v1/payments/retour-app")
    @Operation(summary = "Retour de paiement vers l'application mobile (redirection kola://)")
    public ResponseEntity<Void> appReturn(@RequestParam(value = "statut", required = false) String statut) {
        String target = "kola://app/depot?statut=" + ("succes".equals(statut) ? "succes" : "echec");
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, target).build();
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
