package com.kola.backend.modules.wallet.service;

import com.kola.backend.common.enums.Currency;
import com.kola.backend.common.enums.WalletType;
import com.kola.backend.exception.BadRequestException;
import com.kola.backend.exception.ConflictException;
import com.kola.backend.exception.InsufficientFundsException;
import com.kola.backend.exception.ResourceNotFoundException;
import com.kola.backend.modules.user.service.UserService;
import com.kola.backend.modules.wallet.dto.WalletAggregate;
import com.kola.backend.modules.wallet.entity.Wallet;
import com.kola.backend.modules.wallet.entity.WalletStatus;
import com.kola.backend.modules.wallet.repository.WalletRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Stream;
import java.util.UUID;

/**
 * Owns the {@link Wallet} aggregate and every balance movement (KOLA.md 4.1).
 *
 * <p>The transaction, vault, credit and scheduling modules move money only through
 * {@link #credit}, {@link #debit}, {@link #lock} and {@link #unlock} — they never touch
 * {@link WalletRepository} or mutate a balance themselves. Each of those methods re-reads
 * the wallet under a {@code PESSIMISTIC_WRITE} lock, so a movement always sees the balance
 * left by the previous one.
 *
 * <p>Balances are never negative: any move that would break that is rejected with
 * {@link InsufficientFundsException} and the caller's transaction rolls back.
 */
@Service
@RequiredArgsConstructor
public class WalletService {

    private final WalletRepository walletRepository;
    private final UserService userService;
    private final EntityManager entityManager;

    // --- Wallet lifecycle ---------------------------------------------------

    /** Creates the everyday account. */
    @Transactional
    public Wallet createWallet(UUID ownerId, Currency currency) {
        return createWallet(ownerId, currency, WalletType.CURRENT);
    }

    @Transactional
    public Wallet createWallet(UUID ownerId, Currency currency, WalletType type) {
        userService.getById(ownerId); // 404s if the owner does not exist
        if (walletRepository.existsByOwnerIdAndCurrencyAndType(ownerId, currency, type)) {
            throw new ConflictException(
                    "A " + type + " " + currency + " wallet already exists for this user");
        }
        Wallet wallet = Wallet.builder()
                .ownerId(ownerId)
                .currency(currency)
                .type(type)
                .availableBalance(BigDecimal.ZERO)
                .lockedBalance(BigDecimal.ZERO)
                .status(WalletStatus.ACTIVE)
                .build();
        return walletRepository.save(wallet);
    }

    /**
     * Same as {@link #createWallet}, but silent when the wallet is already there. Used by the
     * sign-up listener, which must not fail a registration over a wallet that already exists.
     */
    @Transactional
    public Wallet provision(UUID ownerId, Currency currency, WalletType type) {
        return walletRepository.findByOwnerIdAndCurrencyAndType(ownerId, currency, type)
                .orElseGet(() -> createWallet(ownerId, currency, type));
    }

    @Transactional(readOnly = true)
    public List<Wallet> listWallets(UUID ownerId) {
        return walletRepository.findByOwnerId(ownerId);
    }

    /** The everyday account. */
    @Transactional(readOnly = true)
    public Wallet getWallet(UUID ownerId, Currency currency) {
        return getWallet(ownerId, currency, WalletType.CURRENT);
    }

    @Transactional(readOnly = true)
    public Wallet getWallet(UUID ownerId, Currency currency, WalletType type) {
        return walletRepository.findByOwnerIdAndCurrencyAndType(ownerId, currency, type)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "No " + type + " " + currency + " wallet for this user"));
    }

    /** The collateral account a loan is secured against (KOLA.md 4.3). */
    @Transactional(readOnly = true)
    public Wallet getSavingsWallet(UUID ownerId, Currency currency) {
        return getWallet(ownerId, currency, WalletType.SAVINGS);
    }

    @Transactional(readOnly = true)
    public List<Wallet> listWallets(UUID ownerId, WalletType type) {
        return walletRepository.findByOwnerIdAndType(ownerId, type);
    }

    @Transactional(readOnly = true)
    public Wallet getById(UUID walletId) {
        return walletRepository.findById(walletId)
                .orElseThrow(() -> new ResourceNotFoundException("Wallet not found: " + walletId));
    }

    // --- Public operations ------------------------------------------------

    /** Cash-in (KOLA.md 5.3.A) — free, credits the available balance. */
    @Transactional
    public Wallet deposit(UUID ownerId, Currency currency, BigDecimal amount) {
        Wallet wallet = getWallet(ownerId, currency);
        return credit(wallet.getId(), amount);
    }

    // --- Balance movements (called by the other modules) -----------------

    /** Incoming money: cash-in, received transfer, loan disbursement. Allowed while frozen. */
    @Transactional
    public Wallet credit(UUID walletId, BigDecimal amount) {
        Wallet wallet = lockForUpdate(walletId);
        requirePositive(amount);
        requireNotClosed(wallet);
        wallet.setAvailableBalance(wallet.getAvailableBalance().add(amount));
        return wallet;
    }

    /** Outgoing money: sent transfer, merchant payment, cash-out, fee, loan repayment. */
    @Transactional
    public Wallet debit(UUID walletId, BigDecimal amount) {
        Wallet wallet = lockForUpdate(walletId);
        requirePositive(amount);
        requireActive(wallet);
        if (wallet.getAvailableBalance().compareTo(amount) < 0) {
            throw new InsufficientFundsException("Available balance is too low for this operation");
        }
        wallet.setAvailableBalance(wallet.getAvailableBalance().subtract(amount));
        return wallet;
    }

    /** Vault deposit (KOLA.md 4.2): move money out of the spendable balance into the locked balance. */
    @Transactional
    public Wallet lock(UUID walletId, BigDecimal amount) {
        Wallet wallet = lockForUpdate(walletId);
        requirePositive(amount);
        requireActive(wallet);
        if (wallet.getAvailableBalance().compareTo(amount) < 0) {
            throw new InsufficientFundsException("Available balance is too low to lock this amount");
        }
        wallet.setAvailableBalance(wallet.getAvailableBalance().subtract(amount));
        wallet.setLockedBalance(wallet.getLockedBalance().add(amount));
        return wallet;
    }

    /** Vault withdrawal or forced closure (KOLA.md 4.5): release locked money back to spendable. */
    @Transactional
    public Wallet unlock(UUID walletId, BigDecimal amount) {
        Wallet wallet = lockForUpdate(walletId);
        requirePositive(amount);
        requireNotClosed(wallet);
        if (wallet.getLockedBalance().compareTo(amount) < 0) {
            throw new InsufficientFundsException("Locked balance is too low to release this amount");
        }
        wallet.setLockedBalance(wallet.getLockedBalance().subtract(amount));
        wallet.setAvailableBalance(wallet.getAvailableBalance().add(amount));
        return wallet;
    }

    /**
     * Locks several wallets up front, always in id order. Two opposite transfers (A to B and B to A)
     * that each locked their own side first would wait on each other forever.
     */
    @Transactional
    public void lockInOrder(UUID... walletIds) {
        Stream.of(walletIds).distinct().sorted().forEach(this::lockForUpdate);
    }

    // --- Admin aggregates (KOLA.md 4.5) --------------------------

    /**
     * Wallet count and total available/locked balance, one row per currency
     * ("solde global"). Read-only metric for kola-admin — go through this
     * method, never {@code WalletRepository} directly.
     */
    @Transactional(readOnly = true)
    public List<WalletAggregate> aggregateByCurrency() {
        return walletRepository.aggregateByCurrency();
    }

    // --- Guards ---------------------------------------------------------

    /**
     * A refresh, not a locking query: when the wallet was already read earlier in this transaction,
     * a query hands back that stale copy, and the move would then fail on its version instead of
     * waiting for the previous one and seeing its balance. Flushed first, or a refresh would throw
     * away this transaction's own pending writes (a wallet created a moment ago, an earlier move).
     */
    private Wallet lockForUpdate(UUID walletId) {
        Wallet wallet = walletRepository.findById(walletId)
                .orElseThrow(() -> new ResourceNotFoundException("Wallet not found: " + walletId));
        entityManager.flush();
        entityManager.refresh(wallet, LockModeType.PESSIMISTIC_WRITE);
        return wallet;
    }

    private void requirePositive(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new BadRequestException("Amount must be greater than zero");
        }
    }

    private void requireActive(Wallet wallet) {
        if (wallet.getStatus() != WalletStatus.ACTIVE) {
            throw new BadRequestException(
                    "Wallet is " + wallet.getStatus().name().toLowerCase() + "; debits are blocked");
        }
    }

    private void requireNotClosed(Wallet wallet) {
        if (wallet.getStatus() == WalletStatus.CLOSED) {
            throw new BadRequestException("Wallet is closed");
        }
    }
}
