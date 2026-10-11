package com.kola.backend.modules.transaction.service;

import com.kola.backend.common.enums.Currency;
import com.kola.backend.common.enums.Role;
import com.kola.backend.common.enums.TransactionStatus;
import com.kola.backend.common.enums.TransactionType;
import com.kola.backend.common.enums.UserStatus;
import com.kola.backend.common.enums.WalletType;
import com.kola.backend.common.util.PhoneNumbers;
import com.kola.backend.common.util.Tokens;
import com.kola.backend.config.AuthProperties;
import com.kola.backend.exception.BadRequestException;
import com.kola.backend.exception.ConflictException;
import com.kola.backend.exception.ForbiddenException;
import com.kola.backend.exception.ResourceNotFoundException;
import com.kola.backend.modules.transaction.dto.BillPaymentRequest;
import com.kola.backend.modules.transaction.dto.CashOutRequest;
import com.kola.backend.modules.transaction.dto.FeeAggregate;
import com.kola.backend.modules.transaction.dto.FeeQuoteRequest;
import com.kola.backend.modules.transaction.dto.FeeQuoteResponse;
import com.kola.backend.modules.transaction.dto.MerchantPaymentRequest;
import com.kola.backend.modules.transaction.dto.TransactionAggregate;
import com.kola.backend.modules.transaction.dto.TransferRequest;
import com.kola.backend.modules.transaction.entity.Transaction;
import com.kola.backend.modules.transaction.repository.TransactionRepository;
import com.kola.backend.modules.transaction.repository.TransactionSpecifications;
import com.kola.backend.modules.user.entity.User;
import com.kola.backend.modules.user.service.UserService;
import com.kola.backend.modules.wallet.entity.Wallet;
import com.kola.backend.modules.wallet.service.WalletService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Runs the outgoing money movements of KOLA.md 4.1 — P2P transfer, merchant payment,
 * cash-out — and writes the trace for each one.
 *
 * <p>Each operation is one transaction: the wallet debit, the matching credit (or external
 * payout) and the saved {@link Transaction} row either all happen or none do. Money moves
 * only through {@link WalletService}; users are resolved only through {@link UserService}.
 * A refused move (insufficient funds, KYC limit, frozen wallet) rolls the whole thing back
 * and surfaces as a 4xx — the {@code FAILED} trace status is produced by the scheduler
 * (KOLA.md 4.6), not this path.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TransactionService {

    private final TransactionRepository transactionRepository;
    private final WalletService walletService;
    private final UserService userService;
    private final FeeCalculator feeCalculator;
    private final KycLimitPolicy kycLimitPolicy;
    private final ExternalTransferGateway externalTransferGateway;
    private final AuthProperties authProperties;
    private final TransactionEventBroadcaster eventBroadcaster;
    private final RecipientDirectory recipientDirectory;
    private final TransactionTemplate requiresNewTransaction;

    /** The key column holds 120 characters; the caller's id and a separator take 37 of them. */
    private static final int MAX_CLIENT_KEY_LENGTH = 80;

    // --- Fee preview ---------------------------------------------------

    @Transactional(readOnly = true)
    public FeeQuoteResponse quote(UUID userId, FeeQuoteRequest request) {
        User user = userService.getById(userId);
        BigDecimal fee = feeCalculator.feeFor(
                request.type(), request.amount(), request.currency(), user.getKycTier());
        return new FeeQuoteResponse(
                request.currency(), request.amount(), fee, request.amount().add(fee));
    }

    // --- Cash-in (KOLA.md 5.3.A) --------------------------------------

    /**
     * Credits the wallet and writes the matching {@code CASH_IN} trace — free by default
     * (spec: a deliberate acquisition strategy), still routed through {@link FeeCalculator}
     * so a configured {@code app.fees.cash-in-percent} is honoured if one is ever set.
     */
    @Transactional
    public Transaction cashIn(UUID ownerId, Currency currency, BigDecimal amount) {
        User owner = userService.getById(ownerId);
        // The balance ceiling of the tier, checked before the money lands rather than after: the
        // answer to hitting it is "raise your KYC level", which only makes sense as a refusal.
        // Summed over the user's wallets in this currency only — there is no FX source to pool
        // currencies with, and pretending otherwise would compare unrelated numbers.
        kycLimitPolicy.checkResultingBalance(owner.getKycTier(), heldIn(ownerId, currency), amount);
        Wallet wallet = walletService.deposit(ownerId, currency, amount);
        BigDecimal fee = feeCalculator.feeFor(TransactionType.CASH_IN, amount, currency, owner.getKycTier());

        return complete(Transaction.builder()
                .reference(newReference())
                .type(TransactionType.CASH_IN)
                .currency(currency)
                .amount(amount)
                .fee(fee)
                .recipientId(ownerId)
                .destinationWalletId(wallet.getId())
                .counterparty("EXTERNAL")
                .description("Cash-in"));
    }

    // --- Cash-in through a payment provider ------------------------------

    /**
     * Opens the ledger row of a provider-paid cash-in, before the provider is called: a crash after
     * the customer paid then leaves a visible PENDING row to settle, not money with no trace here.
     * Nothing is credited yet — that waits for the provider's confirmation in {@link #settleProviderCashIn}.
     */
    @Transactional
    public Transaction openProviderCashIn(UUID ownerId, Currency currency, BigDecimal amount, String provider) {
        User owner = userService.getById(ownerId);
        // Checked now, while "raise your KYC level" is still an answer: once the customer has paid,
        // the money is theirs and is credited whatever the ceiling says.
        kycLimitPolicy.checkResultingBalance(owner.getKycTier(), heldIn(ownerId, currency), amount);
        Wallet wallet = walletService.getWallet(ownerId, currency);

        Transaction tx = Transaction.builder()
                .reference(newReference())
                .type(TransactionType.CASH_IN)
                .currency(currency)
                .amount(amount)
                .fee(BigDecimal.ZERO)
                .recipientId(ownerId)
                .destinationWalletId(wallet.getId())
                .counterparty(provider)
                .description("Dépôt Mobile Money")
                .build();
        tx.setStatus(TransactionStatus.PENDING);
        return transactionRepository.save(tx);
    }

    /**
     * Stores the provider's payment on the row. When two retries of the same request both reached
     * the provider, the first link stored wins and is handed to both; the other payment is never
     * shown to anyone and expires unpaid.
     */
    @Transactional
    public Transaction attachProviderPayment(UUID transactionId, String providerReference, String paymentUrl) {
        Transaction tx = transactionRepository.findByIdForUpdate(transactionId)
                .orElseThrow(() -> new ResourceNotFoundException("Transaction not found: " + transactionId));
        if (tx.getProviderReference() == null) {
            tx.setProviderReference(providerReference);
            tx.setPaymentUrl(paymentUrl);
        }
        return tx;
    }

    /** Closes a provider cash-in that never got paid. Guarded by status, so a replay changes nothing. */
    @Transactional
    public void failProviderCashIn(UUID transactionId, String reason) {
        transactionRepository.findByIdForUpdate(transactionId)
                .filter(tx -> tx.getStatus() == TransactionStatus.PENDING)
                .ifPresent(tx -> {
                    tx.setStatus(TransactionStatus.FAILED);
                    tx.setFailureReason(reason);
                    eventBroadcaster.publish(tx);
                });
    }

    /**
     * Credits a provider cash-in the provider has confirmed as paid — once. The row is locked, so a
     * webhook and the reconciliation job arriving together queue; whoever comes second finds it no
     * longer PENDING and does nothing.
     *
     * <p>The paid amount and currency must match what was opened. A mismatch is not credited either
     * way: it stays PENDING and is logged for a human, because guessing which figure is right is
     * how money gets created or lost.
     *
     * @return true when this call credited the wallet
     */
    @Transactional
    public boolean settleProviderCashIn(String providerReference, BigDecimal paidAmount, String paidCurrency) {
        Optional<Transaction> found = transactionRepository.findByProviderReferenceForUpdate(providerReference);
        if (found.isEmpty() || found.get().getStatus() != TransactionStatus.PENDING) {
            return false;
        }
        Transaction tx = found.get();
        if (paidAmount == null || paidAmount.compareTo(tx.getAmount()) != 0
                || !tx.getCurrency().name().equalsIgnoreCase(paidCurrency)) {
            log.error("Provider payment {} does not match {}: paid {} {}, expected {} {} — left PENDING",
                    providerReference, tx.getReference(), paidAmount, paidCurrency, tx.getAmount(), tx.getCurrency());
            return false;
        }

        walletService.credit(tx.getDestinationWalletId(), tx.getAmount());
        tx.setStatus(TransactionStatus.COMPLETED);
        tx.setCompletedAt(Instant.now());
        eventBroadcaster.publish(tx);
        log.info("Provider cash-in {} settled ({} {})", tx.getReference(), tx.getAmount(), tx.getCurrency());
        return true;
    }

    @Transactional(readOnly = true)
    public Optional<Transaction> findByProviderReference(String providerReference) {
        return transactionRepository.findByProviderReference(providerReference);
    }

    /** Provider cash-ins still PENDING that were opened before {@code before}, for the reconciliation job. */
    @Transactional(readOnly = true)
    public List<Transaction> pendingProviderCashIns(Instant before) {
        return transactionRepository.findByTypeAndStatusAndCreatedAtBefore(
                TransactionType.CASH_IN, TransactionStatus.PENDING, before);
    }

    // --- P2P transfer -------------------------------------------------

    @Transactional
    public Transaction transfer(UUID senderId, TransferRequest request) {
        User sender = activeUser(senderId);
        Currency currency = request.currency();
        BigDecimal amount = request.amount();
        String recipientPhone = normalize(request.recipientPhone());

        Wallet source = walletService.getWallet(senderId, currency);
        Optional<User> recipient = userService.findByPhone(recipientPhone);
        if (recipient.isPresent() && recipient.get().getId().equals(senderId)) {
            throw new BadRequestException("You cannot transfer to yourself");
        }
        Optional<Wallet> destination = recipient.map(r -> walletInCurrency(r.getId(), currency,
                "Recipient has no " + currency + " wallet"));
        // Locked before the limit check: two parallel sends queue here, so the second one counts
        // the first against the daily ceiling instead of both slipping under it.
        walletService.lockInOrder(source.getId(), destination.map(Wallet::getId).orElse(source.getId()));

        BigDecimal fee = feeCalculator.feeFor(
                TransactionType.P2P_TRANSFER, amount, currency, sender.getKycTier());
        kycLimitPolicy.checkSendLimits(senderId, sender.getKycTier(), currency, amount);

        String reference = newReference();
        Transaction.TransactionBuilder trace = Transaction.builder()
                .reference(reference)
                .type(TransactionType.P2P_TRANSFER)
                .currency(currency)
                .amount(amount)
                .fee(fee)
                .senderId(senderId)
                .sourceWalletId(source.getId())
                .counterparty(recipientPhone)
                .description(request.description());

        if (recipient.isPresent()) {
            User r = recipient.get();
            // Stamped now, not resolved at read time: the history must keep naming who was paid
            // even after that person renames their account.
            trace.counterpartyName(recipientDirectory.displayName(r));
            UUID destinationId = destination.orElseThrow().getId();
            walletService.debit(source.getId(), amount.add(fee));
            walletService.credit(destinationId, amount);
            trace.recipientId(r.getId()).destinationWalletId(destinationId);
        } else {
            // Unknown number -> pay it out through Mobile Money.
            walletService.debit(source.getId(), amount.add(fee));
            externalTransferGateway.payout(recipientPhone, amount, currency, reference);
        }
        return complete(trace);
    }

    // --- Merchant payment -------------------------------------------

    @Transactional
    public Transaction payMerchant(UUID payerId, MerchantPaymentRequest request) {
        User payer = activeUser(payerId);
        Currency currency = request.currency();
        BigDecimal amount = request.amount();

        User merchant = userService.findByPhone(normalize(request.merchantCode()))
                .filter(u -> u.getRole() == Role.MERCHANT)
                .orElseThrow(() -> new BadRequestException(
                        "No registered merchant for code " + request.merchantCode()));
        if (merchant.getId().equals(payerId)) {
            throw new BadRequestException("You cannot pay yourself");
        }

        Wallet source = walletService.getWallet(payerId, currency);
        Wallet destination = walletInCurrency(merchant.getId(), currency,
                "Merchant has no " + currency + " wallet");
        walletService.lockInOrder(source.getId(), destination.getId());
        BigDecimal fee = feeCalculator.feeFor(
                TransactionType.MERCHANT_PAYMENT, amount, currency, payer.getKycTier());
        kycLimitPolicy.checkSendLimits(payerId, payer.getKycTier(), currency, amount);

        walletService.debit(source.getId(), amount.add(fee));
        walletService.credit(destination.getId(), amount);

        return complete(Transaction.builder()
                .reference(newReference())
                .type(TransactionType.MERCHANT_PAYMENT)
                .currency(currency)
                .amount(amount)
                .fee(fee)
                .senderId(payerId)
                .sourceWalletId(source.getId())
                .recipientId(merchant.getId())
                .destinationWalletId(destination.getId())
                .counterparty(request.merchantCode())
                .description(request.description()));
    }

    // --- Cash-out --------------------------------------------------

    @Transactional
    public Transaction cashOut(UUID userId, CashOutRequest request) {
        User user = activeUser(userId);
        Currency currency = request.currency();
        BigDecimal amount = request.amount();
        String phone = normalize(request.phoneNumber());

        Wallet source = walletService.getWallet(userId, currency);
        walletService.lockInOrder(source.getId());
        BigDecimal fee = feeCalculator.feeFor(
                TransactionType.CASH_OUT, amount, currency, user.getKycTier());
        kycLimitPolicy.checkSendLimits(userId, user.getKycTier(), currency, amount);

        String reference = newReference();
        walletService.debit(source.getId(), amount.add(fee));
        externalTransferGateway.payout(phone, amount, currency, reference);

        return complete(Transaction.builder()
                .reference(reference)
                .type(TransactionType.CASH_OUT)
                .currency(currency)
                .amount(amount)
                .fee(fee)
                .senderId(userId)
                .sourceWalletId(source.getId())
                .counterparty(request.provider() == null ? phone : request.provider() + ":" + phone)
                .description("Cash-out"));
    }

    // --- Bill payment (KOLA.md 4.6.1) ------------------------------

    @Transactional
    public Transaction payBill(UUID payerId, BillPaymentRequest request) {
        User payer = activeUser(payerId);
        Currency currency = request.currency();
        BigDecimal amount = request.amount();

        Wallet source = walletService.getWallet(payerId, currency);
        walletService.lockInOrder(source.getId());
        BigDecimal fee = feeCalculator.feeFor(
                TransactionType.BILL_PAYMENT, amount, currency, payer.getKycTier());
        kycLimitPolicy.checkSendLimits(payerId, payer.getKycTier(), currency, amount);

        String reference = newReference();
        walletService.debit(source.getId(), amount.add(fee));
        externalTransferGateway.payout(request.billerReference(), amount, currency, reference);

        return complete(Transaction.builder()
                .reference(reference)
                .type(TransactionType.BILL_PAYMENT)
                .currency(currency)
                .amount(amount)
                .fee(fee)
                .senderId(payerId)
                .sourceWalletId(source.getId())
                .counterparty(request.billerReference())
                .description(request.description() == null ? "Bill payment" : request.description()));
    }

    // --- Traces for movements owned by other modules ------------

    /**
     * Records the trace of a movement another module already made through {@link WalletService}:
     * a vault deposit or withdrawal (KOLA.md 4.2), a loan disbursement or repayment (4.3).
     *
     * <p>The wallet sits on the side the money actually moved. A repayment leaves the wallet for
     * Kola, so it has a source and no recipient; recording it as arriving made scoring count every
     * repayment as income.
     */
    @Transactional
    public Transaction recordVaultMovement(TransactionType type, UUID ownerId, UUID walletId,
                                           Currency currency, BigDecimal amount, String label) {
        boolean leavesWallet = type == TransactionType.VAULT_DEPOSIT || type == TransactionType.LOAN_REPAYMENT;
        return complete(Transaction.builder()
                .reference(newReference())
                .type(type)
                .currency(currency)
                .amount(amount)
                .fee(BigDecimal.ZERO)
                .senderId(type == TransactionType.LOAN_DISBURSEMENT ? null : ownerId)
                .recipientId(type == TransactionType.LOAN_REPAYMENT ? null : ownerId)
                .sourceWalletId(leavesWallet ? walletId : null)
                .destinationWalletId(leavesWallet ? null : walletId)
                .counterparty(label)
                .description(switch (type) {
                    case VAULT_DEPOSIT -> "Vault deposit";
                    case VAULT_WITHDRAWAL -> "Vault withdrawal";
                    case LOAN_DISBURSEMENT -> "Loan disbursement";
                    case LOAN_REPAYMENT -> "Loan repayment";
                    default -> label;
                }));
    }

    /** Everything the user holds in one currency, spendable and locked alike. */
    private BigDecimal heldIn(UUID ownerId, Currency currency) {
        return walletService.listWallets(ownerId).stream()
                .filter(w -> w.getCurrency() == currency)
                .map(w -> w.getAvailableBalance().add(w.getLockedBalance()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    // --- Idempotency ------------------------------------------------

    /**
     * Runs a money movement at most once for a given key.
     *
     * <p>A payment request arrives twice for reasons nobody controls: a phone that lost the
     * response and retried, a scheduler that restarted mid-run, a user who tapped twice on a slow
     * connection. Without a key the second arrival is indistinguishable from a genuine second
     * payment, and the money leaves twice.
     *
     * <p>The guarantee is the unique index on {@code idempotency_key}, not the lookup below: the
     * lookup is only the fast path, and the constraint is what covers two servers racing on the
     * same key. The movement runs in its own transaction through a {@code TransactionTemplate}
     * rather than an annotation, because a constraint violation marks its transaction
     * rollback-only — the losing caller has to be <em>outside</em> that transaction before it can
     * read back the winner's row. Losing the race therefore still returns a success, which is what
     * a retrying client needs: the payment did happen, once.
     *
     * <p>A null or blank key means no replay protection was asked for, and simply runs.
     *
     * <p>The key is stored prefixed with the caller's id. Kept global, a key another user had
     * already sent returned that user's transaction and silently skipped this payment.
     */
    public Transaction executeIdempotent(UUID userId, String clientKey, Supplier<Transaction> movement) {
        if (clientKey == null || clientKey.isBlank()) {
            return movement.get();
        }
        if (clientKey.length() > MAX_CLIENT_KEY_LENGTH) {
            throw new BadRequestException(
                    "Idempotency-Key must be at most " + MAX_CLIENT_KEY_LENGTH + " characters");
        }
        String key = scopedKey(userId, clientKey);

        Optional<Transaction> alreadyDone = findByKey(key);
        if (alreadyDone.isPresent()) {
            log.info("Idempotent replay of key {} -> transaction {}",
                    key, alreadyDone.get().getReference());
            return alreadyDone.get();
        }

        try {
            return requiresNewTransaction.execute(status -> {
                Transaction executed = movement.get();
                executed.setIdempotencyKey(key);
                return transactionRepository.saveAndFlush(executed);
            });
        } catch (DataIntegrityViolationException ex) {
            return findByKey(key).orElseThrow(() -> ex);
        }
    }

    /** Whether this caller's key already produced a movement, so a retry can skip its side effects. */
    public boolean alreadyExecuted(UUID userId, String clientKey) {
        return findByKey(scopedKey(userId, clientKey)).isPresent();
    }

    private static String scopedKey(UUID userId, String clientKey) {
        return userId + ":" + clientKey;
    }

    private Optional<Transaction> findByKey(String key) {
        return requiresNewTransaction.execute(status ->
                transactionRepository.findByIdempotencyKey(key));
    }

    // --- Savings account --------------------------------------------

    /**
     * Moves money from the current account into the savings account that secures loans.
     *
     * <p>Without this the savings wallet was provisioned at sign-up and could never be funded: no
     * route reached it, so {@code CreditService} — which requires a minimum collateral — refused
     * every borrower, and the savings-discipline axis of the score, worth 30 points, was
     * structurally stuck at zero.
     *
     * <p>Free and not outgoing. The user is not spending, they are putting money aside; charging a
     * commission or counting it against the KYC send ceiling would penalise the exact behaviour
     * the product is built to encourage. Both wallet ids are recorded, which is what lets
     * {@code ScoringDataCollector} recognise it as an internal move and count it as savings rather
     * than as new income.
     */
    @Transactional
    public Transaction depositToSavings(UUID userId, Currency currency, BigDecimal amount) {
        activeUser(userId);
        Wallet current = walletService.getWallet(userId, currency);
        Wallet savings = walletService.getWallet(userId, currency, WalletType.SAVINGS);

        walletService.lockInOrder(current.getId(), savings.getId());
        walletService.debit(current.getId(), amount);
        walletService.credit(savings.getId(), amount);

        return complete(Transaction.builder()
                .reference(newReference())
                .type(TransactionType.SAVINGS_DEPOSIT)
                .currency(currency)
                .amount(amount)
                .fee(BigDecimal.ZERO)
                .senderId(userId)
                .recipientId(userId)
                .sourceWalletId(current.getId())
                .destinationWalletId(savings.getId())
                .counterparty("Compte épargne")
                .description("Versement sur l'épargne"));
    }

    /**
     * Moves money back from savings to the current account.
     *
     * <p>A running loan needs no special case here: it freezes the collateral by moving the whole
     * savings balance into {@code lockedBalance}, and {@link WalletService#debit} only ever spends
     * the available side. The refusal is therefore structural rather than a rule someone has to
     * remember to write — which is the same reason the two accounts are one entity with a type.
     */
    @Transactional
    public Transaction withdrawFromSavings(UUID userId, Currency currency, BigDecimal amount) {
        activeUser(userId);
        Wallet savings = walletService.getWallet(userId, currency, WalletType.SAVINGS);
        Wallet current = walletService.getWallet(userId, currency);

        walletService.lockInOrder(current.getId(), savings.getId());
        walletService.debit(savings.getId(), amount);
        walletService.credit(current.getId(), amount);

        return complete(Transaction.builder()
                .reference(newReference())
                .type(TransactionType.SAVINGS_WITHDRAWAL)
                .currency(currency)
                .amount(amount)
                .fee(BigDecimal.ZERO)
                .senderId(userId)
                .recipientId(userId)
                .sourceWalletId(savings.getId())
                .destinationWalletId(current.getId())
                .counterparty("Compte épargne")
                .description("Retrait de l'épargne"));
    }

    /**
     * Persists a {@code FAILED} trace for a due item the scheduler could not execute
     * (KOLA.md 4.6.3 step 4: "la transaction est marquée en échec, l'utilisateur est
     * notifié").
     *
     * <p>Runs in its own transaction: the failed execution attempt is rolled back by its
     * caller, but the trace has to survive so the user's dashboard and any retry can see it —
     * same reason {@code UserService.registerFailedPinAttempt} uses {@code REQUIRES_NEW}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Transaction recordFailed(FailedTransactionCommand command) {
        Transaction tx = Transaction.builder()
                .reference(newReference())
                .type(command.type())
                .currency(command.currency())
                .amount(command.amount())
                .fee(command.fee() == null ? BigDecimal.ZERO : command.fee())
                .senderId(command.senderId())
                .sourceWalletId(command.sourceWalletId())
                .recipientId(command.recipientId())
                .destinationWalletId(command.destinationWalletId())
                .counterparty(command.counterparty())
                .description(command.description())
                .build();
        tx.setStatus(TransactionStatus.FAILED);
        tx.setFailureReason(command.failureReason());
        Transaction saved = transactionRepository.save(tx);
        eventBroadcaster.publish(saved);
        return saved;
    }

    // --- History -------------------------------------------------

    @Transactional(readOnly = true)
    public Page<Transaction> history(UUID userId, Pageable pageable) {
        return history(userId, null, null, null, null, pageable);
    }

    /** Same as {@link #history(UUID, Pageable)}, narrowed by type/status/date window (any {@code null} is ignored). */
    @Transactional(readOnly = true)
    public Page<Transaction> history(UUID userId, TransactionType type, TransactionStatus status,
                                     Instant from, Instant to, Pageable pageable) {
        return transactionRepository.findAll(
                TransactionSpecifications.forUser(userId, type, status, from, to),
                withNewestFirst(pageable));
    }

    /** The old JPQL carried its own ORDER BY; a specification does not, so it is added here. */
    private static Pageable withNewestFirst(Pageable pageable) {
        if (pageable.getSort().isSorted()) {
            return pageable;
        }
        return PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
                Sort.by(Sort.Direction.DESC, "createdAt"));
    }

    /**
     * Reads a transaction by its id, with no ownership check: for modules acting on behalf of the
     * platform rather than a user — the disputes module resolving a chargeback, for instance.
     */
    @Transactional(readOnly = true)
    public Transaction getById(UUID transactionId) {
        return transactionRepository.findById(transactionId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Transaction introuvable : " + transactionId));
    }

    @Transactional(readOnly = true)
    public Transaction getForUser(UUID userId, String reference) {
        Transaction tx = transactionRepository.findByReference(reference)
                .orElseThrow(() -> new ResourceNotFoundException("Transaction not found: " + reference));
        if (!userId.equals(tx.getSenderId()) && !userId.equals(tx.getRecipientId())) {
            throw new ResourceNotFoundException("Transaction not found: " + reference);
        }
        return tx;
    }

    // --- Chargeback (KOLA.md 4.5) --------------------------------

    /** The trace behind a public reference, for the back-office. */
    @Transactional(readOnly = true)
    public Transaction getByReference(String reference) {
        return transactionRepository.findByReference(reference)
                .orElseThrow(() -> new ResourceNotFoundException("Transaction not found: " + reference));
    }

    /** What a reversal did: the counter-entry, and what could not be taken back from the beneficiary. */
    public record Reversal(Transaction chargeback, BigDecimal shortfall) {
    }

    /**
     * Undoes a completed movement and writes the counter-entry (KOLA.md 4.5).
     *
     * <p>The payer is made whole for what they actually parted with — amount <em>and</em> fee. The
     * beneficiary gives back what they still hold, up to the amount they received; what they already
     * spent is the shortfall, absorbed by the platform. Holding the refund until the beneficiary is
     * solvent again would make the victim carry the fraud.
     *
     * <p>Two rows come out of it: the original flips to {@code REVERSED} and a new
     * {@code CHARGEBACK} trace records the money going the other way. Editing the original alone
     * would erase the fact that it ever completed, and the customer's history would lose a movement
     * that really happened.
     */
    @Transactional
    public Reversal reverse(Transaction original, String description) {
        if (original.getStatus() != TransactionStatus.COMPLETED) {
            throw new ConflictException("Only a completed transaction can be reversed; this one is "
                    + original.getStatus().name().toLowerCase());
        }
        if (original.getType() == TransactionType.CHARGEBACK) {
            throw new ConflictException("A chargeback cannot itself be charged back");
        }

        UUID beneficiaryWallet = original.getDestinationWalletId();
        UUID payerWallet = original.getSourceWalletId();
        walletService.lockInOrder(Stream.of(beneficiaryWallet, payerWallet)
                .filter(Objects::nonNull).toArray(UUID[]::new));

        BigDecimal recovered = BigDecimal.ZERO;
        if (beneficiaryWallet != null) {
            recovered = walletService.getById(beneficiaryWallet).getAvailableBalance().min(original.getAmount());
            if (recovered.signum() > 0) {
                walletService.debit(beneficiaryWallet, recovered);
            }
        }
        if (payerWallet != null) {
            walletService.credit(payerWallet, original.getTotalDebited());
        }

        original.setStatus(TransactionStatus.REVERSED);
        transactionRepository.save(original);

        // Sides swapped: the money travels back the way it came.
        Transaction chargeback = complete(Transaction.builder()
                .reference(newReference())
                .type(TransactionType.CHARGEBACK)
                .currency(original.getCurrency())
                .amount(original.getTotalDebited())
                .fee(BigDecimal.ZERO)
                .senderId(original.getRecipientId())
                .sourceWalletId(beneficiaryWallet)
                .recipientId(original.getSenderId())
                .destinationWalletId(payerWallet)
                .counterparty(original.getReference())
                .description(description));
        return new Reversal(chargeback, original.getAmount().subtract(recovered));
    }

    // --- Admin aggregates (KOLA.md 4.5) --------------------------

    /**
     * Transaction volume and fees collected, one row per currency. Read-only
     * metric for kola-admin — go through this method, never
     * {@code TransactionRepository} directly.
     */
    @Transactional(readOnly = true)
    public List<TransactionAggregate> aggregateByCurrency(TransactionStatus status) {
        return transactionRepository.aggregateByCurrency(status);
    }

    /** Commission collected per movement type — the revenue breakdown of BACKEND.md 8. */
    @Transactional(readOnly = true)
    public List<FeeAggregate> aggregateFeesByType(TransactionStatus status) {
        return transactionRepository.aggregateFeesByType(status);
    }

    // --- Helpers -----------------------------------------------

    private Transaction complete(Transaction.TransactionBuilder trace) {
        Transaction tx = trace.build();
        tx.setStatus(TransactionStatus.COMPLETED);
        tx.setCompletedAt(Instant.now());
        Transaction saved = transactionRepository.save(tx);
        eventBroadcaster.publish(saved);
        return saved;
    }

    /** A suspended or closed account moves no money, whether the request comes from the app or a schedule. */
    private User activeUser(UUID userId) {
        User user = userService.getById(userId);
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new ForbiddenException("This account is " + user.getStatus().name().toLowerCase()
                    + "; no money can leave it");
        }
        return user;
    }

    private Wallet walletInCurrency(UUID ownerId, Currency currency, String messageIfMissing) {
        try {
            return walletService.getWallet(ownerId, currency);
        } catch (ResourceNotFoundException ex) {
            throw new BadRequestException(messageIfMissing);
        }
    }

    private String normalize(String rawPhone) {
        try {
            return PhoneNumbers.normalize(rawPhone, authProperties.getDefaultCallingCode());
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException(ex.getMessage());
        }
    }

    private String newReference() {
        return "TXN-" + com.kola.backend.common.util.Tokens.numericCode(10);
    }
}
