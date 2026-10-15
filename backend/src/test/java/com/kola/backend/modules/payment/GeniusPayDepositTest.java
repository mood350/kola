package com.kola.backend.modules.payment;

import com.kola.backend.common.enums.Currency;
import com.kola.backend.common.enums.KycTier;
import com.kola.backend.common.enums.TransactionStatus;
import com.kola.backend.common.enums.WalletType;
import com.kola.backend.modules.payment.service.DepositService;
import com.kola.backend.modules.payment.service.GeniusPayClient;
import com.kola.backend.modules.transaction.entity.Transaction;
import com.kola.backend.modules.transaction.service.TransactionService;
import com.kola.backend.modules.user.entity.User;
import com.kola.backend.modules.user.repository.UserRepository;
import com.kola.backend.modules.wallet.entity.Wallet;
import com.kola.backend.modules.wallet.service.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A GeniusPay deposit credits the wallet once, only when GeniusPay's API says it is paid, and only
 * the paid amount — whatever the webhook claims and however often it is delivered.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.geniuspay.api-key=pk_sandbox_test",
        "app.geniuspay.api-secret=sk_sandbox_test",
        "app.geniuspay.webhook-secret=whsec_test",
        "app.geniuspay.public-base-url=https://kola.test/",
        "app.geniuspay.reconcile-interval-ms=3600000"
})
class GeniusPayDepositTest {

    @Autowired private DepositService depositService;
    @Autowired private TransactionService transactionService;
    @Autowired private WalletService walletService;
    @Autowired private UserRepository userRepository;
    @Autowired private MockMvc mockMvc;
    @MockitoBean private GeniusPayClient client;

    @Test
    void paidDepositIsCreditedOnceAndOnlyOnTheApiVerdict() throws Exception {
        User user = userRepository.save(User.builder()
                .firstName("Ama").lastName("Koffi")
                .phone("+2289" + (int) (Math.random() * 9_000_000 + 1_000_000))
                .pinHash("x")
                .dateOfBirth(LocalDate.of(1990, 1, 1))
                .phoneVerified(true)
                .kycTier(KycTier.TIER_3)
                .privacyPolicyAcceptedAt(Instant.now())
                .build());
        Wallet wallet = walletService.provision(user.getId(), Currency.XOF, WalletType.CURRENT);
        String ref = "MTX" + UUID.randomUUID().toString().substring(0, 8);
        when(client.createPayment(any(), anyString(), anyString(), anyString(), anyString(), any(), anyString(),
                anyString(), anyString()))
                .thenReturn(new GeniusPayClient.Payment(ref, new BigDecimal("5000"), "XOF", "pending",
                        "https://pay.genius.ci/checkout/x", null));

        Transaction opened = depositService.initiate(user.getId(), Currency.XOF, new BigDecimal("5000"), "dep-1", true);
        Transaction replayed = depositService.initiate(user.getId(), Currency.XOF, new BigDecimal("5000"), "dep-1", true);
        assertThat(opened.getPaymentUrl()).isEqualTo("https://pay.genius.ci/checkout/x");
        assertThat(replayed.getReference()).isEqualTo(opened.getReference());
        // Opened from the app: GeniusPay returns to the bridge page that reopens it.
        verify(client, times(1)).createPayment(any(), anyString(), anyString(), anyString(), anyString(), any(), anyString(),
                eq("https://kola.test/api/v1/payments/retour-app?statut=succes"),
                eq("https://kola.test/api/v1/payments/retour-app?statut=echec"));
        assertThat(balance(wallet)).isEqualByComparingTo("0");

        // The webhook lies about the amount; the API is what counts. Still pending -> nothing moves.
        String body = "{\"event\":\"payment.success\",\"data\":{\"reference\":\"" + ref + "\",\"amount\":900000}}";
        when(client.getPayment(ref)).thenReturn(new GeniusPayClient.Payment(ref, new BigDecimal("5000"), "XOF", "pending", null, null));
        webhook(body, sign(body), 200);
        assertThat(balance(wallet)).isEqualByComparingTo("0");

        // Wrong signature: refused before anything is read.
        when(client.getPayment(ref)).thenReturn(new GeniusPayClient.Payment(ref, new BigDecimal("5000"), "XOF", "completed", null, null));
        webhook(body, "deadbeef", 401);
        assertThat(balance(wallet)).isEqualByComparingTo("0");

        // Signed and completed: credited the opened amount, and a redelivery credits nothing more.
        webhook(body, sign(body), 200);
        webhook(body, sign(body), 200);
        assertThat(balance(wallet)).isEqualByComparingTo("5000");
        assertThat(transactionService.findByProviderReference(ref).orElseThrow().getStatus())
                .isEqualTo(TransactionStatus.COMPLETED);
    }

    @Test
    void appReturnRedirectsToTheAppWithAFixedStatus() throws Exception {
        // A redirect, not a page: a script cannot open the app without a fresh tap.
        mockMvc.perform(get("/api/v1/payments/retour-app").param("statut", "succes"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "kola://app/depot?statut=succes"));
        mockMvc.perform(get("/api/v1/payments/retour-app").param("statut", "\"><script>"))
                .andExpect(header().string("Location", "kola://app/depot?statut=echec"));
    }

    @Test
    void amountMismatchIsNotCredited() {
        User user = userRepository.save(User.builder()
                .firstName("Kodjo").lastName("Mensah")
                .phone("+2289" + (int) (Math.random() * 9_000_000 + 1_000_000))
                .pinHash("x")
                .dateOfBirth(LocalDate.of(1990, 1, 1))
                .phoneVerified(true)
                .kycTier(KycTier.TIER_3)
                .privacyPolicyAcceptedAt(Instant.now())
                .build());
        Wallet wallet = walletService.provision(user.getId(), Currency.XOF, WalletType.CURRENT);
        Transaction tx = transactionService.openProviderCashIn(user.getId(), Currency.XOF, new BigDecimal("5000"), "GENIUSPAY");
        String ref = "MTX" + UUID.randomUUID().toString().substring(0, 8);
        transactionService.attachProviderPayment(tx.getId(), ref, "https://x");

        assertThat(transactionService.settleProviderCashIn(ref, new BigDecimal("4000"), "XOF")).isFalse();
        assertThat(balance(wallet)).isEqualByComparingTo("0");
        assertThat(transactionService.findByProviderReference(ref).orElseThrow().getStatus())
                .isEqualTo(TransactionStatus.PENDING);
    }

    private BigDecimal balance(Wallet wallet) {
        return walletService.getById(wallet.getId()).getAvailableBalance();
    }

    private void webhook(String body, String signature, int expected) throws Exception {
        mockMvc.perform(post("/api/v1/webhooks/geniuspay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Webhook-Signature", signature)
                        .header("X-Webhook-Timestamp", String.valueOf(timestamp))
                        .content(body))
                .andExpect(status().is(expected));
    }

    private final long timestamp = Instant.now().getEpochSecond();

    private String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("whsec_test".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
    }
}
