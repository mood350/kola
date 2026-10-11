package com.kola.backend.modules.payment.service;

import com.kola.backend.common.enums.Currency;
import com.kola.backend.common.enums.TransactionStatus;
import com.kola.backend.config.GeniusPayProperties;
import com.kola.backend.exception.BadRequestException;
import com.kola.backend.exception.ServiceUnavailableException;
import com.kola.backend.exception.UnauthorizedException;
import com.kola.backend.modules.transaction.entity.Transaction;
import com.kola.backend.modules.transaction.service.TransactionService;
import com.kola.backend.modules.user.entity.User;
import com.kola.backend.modules.user.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

/**
 * Mobile Money cash-in through GeniusPay: open, hand over the checkout link, settle on confirmation.
 *
 * <p>Deliberately not {@code @Transactional}: the provider call is a multi-second HTTP round trip,
 * and holding a database connection across it would drain the pool under load. Each ledger step
 * runs in its own short transaction inside {@link TransactionService}.
 *
 * <p>The wallet is credited only after GeniusPay's own API says {@code completed}. The webhook is a
 * signal to go and look, never a verdict: its payload is not trusted for the amount or the status.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DepositService {

    static final String PROVIDER = "GENIUSPAY";
    private static final Duration SIGNATURE_TOLERANCE = Duration.ofMinutes(5);
    private static final Set<String> DEAD = Set.of("failed", "expired", "cancelled");

    private final GeniusPayProperties properties;
    private final GeniusPayClient client;
    private final TransactionService transactionService;
    private final UserService userService;
    private final ObjectMapper objectMapper;

    /**
     * Opens a deposit and returns its ledger row, carrying the link where the customer pays.
     * A retry with the same idempotency key returns the same row and the same link.
     */
    public Transaction initiate(UUID userId, Currency currency, BigDecimal amount, String idempotencyKey,
                                boolean fromApp) {
        if (!properties.isConfigured()) {
            throw new ServiceUnavailableException("Le dépôt Mobile Money n'est pas encore disponible.");
        }
        if (currency != Currency.XOF) {
            throw new BadRequestException("Le dépôt Mobile Money se fait en XOF uniquement.");
        }
        if (amount.compareTo(BigDecimal.valueOf(properties.getMinimumAmount())) < 0) {
            throw new BadRequestException("Le dépôt minimum est de " + properties.getMinimumAmount() + " XOF.");
        }

        // Ledger row first: a crash after the customer paid must leave a PENDING row, not nothing.
        Transaction tx = transactionService.executeIdempotent(userId, idempotencyKey,
                () -> transactionService.openProviderCashIn(userId, currency, amount, PROVIDER));
        if (tx.getPaymentUrl() != null || tx.getStatus() != TransactionStatus.PENDING) {
            return tx;
        }

        User user = userService.getById(userId);
        GeniusPayClient.Payment payment;
        try {
            payment = client.createPayment(amount, currency.name(), "Dépôt Kola " + tx.getReference(),
                    user.getFirstName() + " " + user.getLastName(), user.getPhone(),
                    // The profile holds free text; GeniusPay expects an ISO code or nothing.
                    user.getCountry() != null && user.getCountry().length() == 2 ? user.getCountry() : null,
                    tx.getReference(),
                    properties.returnUrl(fromApp, true), properties.returnUrl(fromApp, false));
        } catch (RuntimeException ex) {
            transactionService.failProviderCashIn(tx.getId(), "Paiement refusé par l'opérateur");
            throw ex;
        }
        return transactionService.attachProviderPayment(tx.getId(), payment.reference(), payment.payUrl());
    }

    /**
     * GeniusPay's notification. The signature proves it comes from GeniusPay; what it says about the
     * payment is then read back from the API, so a replayed or forged-but-signed body credits nothing
     * the API does not confirm.
     */
    public void handleWebhook(String signature, String timestamp, String rawBody) {
        verifySignature(signature, timestamp, rawBody);
        JsonNode root = objectMapper.readTree(rawBody);
        String event = root.path("event").asString("");
        String reference = root.path("data").path("reference").asString("");
        if (!event.startsWith("payment.") || reference.isBlank()) {
            log.info("Webhook GeniusPay ignoré : {}", event);
            return;
        }
        transactionService.findByProviderReference(reference)
                .ifPresentOrElse(this::reconcile,
                        () -> log.warn("Webhook GeniusPay pour un paiement inconnu : {}", reference));
    }

    /**
     * Safety net for lost webhooks: every PENDING deposit older than a minute is re-read from the
     * API. Rows that never got a provider payment (the call crashed) are closed after an hour.
     */
    @Scheduled(fixedDelayString = "${app.geniuspay.reconcile-interval-ms:120000}")
    public void reconcilePending() {
        if (!properties.isConfigured()) {
            return;
        }
        Instant now = Instant.now();
        for (Transaction tx : transactionService.pendingProviderCashIns(now.minus(Duration.ofMinutes(1)))) {
            if (!PROVIDER.equals(tx.getCounterparty())) {
                continue;
            }
            try {
                if (tx.getProviderReference() != null) {
                    reconcile(tx);
                } else if (tx.getCreatedAt().isBefore(now.minus(Duration.ofHours(1)))) {
                    transactionService.failProviderCashIn(tx.getId(), "Paiement jamais ouvert chez l'opérateur");
                }
            } catch (RuntimeException ex) {
                // One unreachable payment must not stop the others from settling.
                log.warn("Rapprochement GeniusPay de {} reporté : {}", tx.getReference(), ex.getMessage());
            }
        }
    }

    private void reconcile(Transaction tx) {
        GeniusPayClient.Payment payment = client.getPayment(tx.getProviderReference());
        String status = payment.status() == null ? "" : payment.status().toLowerCase();
        if ("completed".equals(status)) {
            transactionService.settleProviderCashIn(tx.getProviderReference(), payment.amount(), payment.currency());
        } else if (DEAD.contains(status)) {
            transactionService.failProviderCashIn(tx.getId(), "Paiement " + status + " chez l'opérateur");
        }
        // pending / processing: not a verdict, the next pass looks again.
    }

    /** {@code HMAC-SHA256(timestamp + "." + body)} in hex, compared in constant time, 5-minute window. */
    void verifySignature(String signature, String timestamp, String rawBody) {
        String secret = properties.getWebhookSecret();
        if (secret.isBlank() || signature == null || timestamp == null || rawBody == null) {
            throw new UnauthorizedException("Signature de webhook invalide");
        }
        long sentAt;
        try {
            sentAt = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException ex) {
            throw new UnauthorizedException("Signature de webhook invalide");
        }
        if (Math.abs(Instant.now().getEpochSecond() - sentAt) > SIGNATURE_TOLERANCE.toSeconds()) {
            throw new UnauthorizedException("Signature de webhook expirée");
        }
        String received = signature.startsWith("sha256=") ? signature.substring(7) : signature;
        byte[] expected = HexFormat.of().formatHex(hmac(secret, timestamp.trim() + "." + rawBody))
                .getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(expected, received.trim().toLowerCase().getBytes(StandardCharsets.US_ASCII))) {
            throw new UnauthorizedException("Signature de webhook invalide");
        }
    }

    static byte[] hmac(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
