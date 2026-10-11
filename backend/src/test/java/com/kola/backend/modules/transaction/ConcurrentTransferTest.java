package com.kola.backend.modules.transaction;

import com.kola.backend.common.enums.Currency;
import com.kola.backend.common.enums.KycTier;
import com.kola.backend.common.enums.WalletType;
import com.kola.backend.exception.InsufficientFundsException;
import com.kola.backend.modules.transaction.dto.TransferRequest;
import com.kola.backend.modules.transaction.service.TransactionService;
import com.kola.backend.modules.user.entity.User;
import com.kola.backend.modules.user.repository.UserRepository;
import com.kola.backend.modules.wallet.entity.Wallet;
import com.kola.backend.modules.wallet.service.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two payments leaving one wallet at the same instant, each affordable alone, not both. Without the
 * row lock both read the same balance and both pass the funds check.
 */
@SpringBootTest
@ActiveProfiles("test")
class ConcurrentTransferTest {

    @Autowired private TransactionService transactionService;
    @Autowired private WalletService walletService;
    @Autowired private UserRepository userRepository;

    private User newUser() {
        return userRepository.save(User.builder()
                .firstName("Ama").lastName("Koffi")
                .phone("+2289" + (int) (Math.random() * 9_000_000 + 1_000_000))
                .pinHash("x")
                .dateOfBirth(LocalDate.of(1990, 1, 1))
                .phoneVerified(true)
                .kycTier(KycTier.TIER_3)
                .privacyPolicyAcceptedAt(Instant.now())
                .build());
    }

    @Test
    void twoSimultaneousTransfersCannotSpendTheSameMoneyTwice() throws Exception {
        User sender = newUser();
        Wallet wallet = walletService.provision(sender.getId(), Currency.XOF, WalletType.CURRENT);
        walletService.credit(wallet.getId(), new BigDecimal("15000"));
        User recipient = newUser();
        walletService.provision(recipient.getId(), Currency.XOF, WalletType.CURRENT);

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<?>> attempts = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            attempts.add(pool.submit(() -> {
                start.await();
                return transactionService.transfer(sender.getId(), new TransferRequest(
                        Currency.XOF, new BigDecimal("10000"), recipient.getPhone(), "course"));
            }));
        }
        start.countDown();

        int succeeded = 0;
        for (Future<?> attempt : attempts) {
            try {
                attempt.get();
                succeeded++;
            } catch (java.util.concurrent.ExecutionException ex) {
                assertThat(ex.getCause()).isInstanceOf(InsufficientFundsException.class);
            }
        }
        pool.shutdown();

        assertThat(succeeded).isEqualTo(1);
        // 10 000 + 90 de commission (TIER_3), une seule fois.
        assertThat(walletService.getById(wallet.getId()).getAvailableBalance())
                .isEqualByComparingTo("4910");
    }
}
