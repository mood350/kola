import { apiFetch, queryString, readTokens } from "@/lib/api";
import type {
  AppNotification,
  AuthTokens,
  Beneficiary,
  CurrentUser,
  DepositResponse,
  Loan,
  LoanCapacity,
  Merchant,
  MobileNetwork,
  Page,
  PaymentMethods,
  ScheduleFrequency,
  ScheduledTransfer,
  ScoreBreakdown,
  Transaction,
  UserResponse,
  Vault,
  Wallet,
  WalletResponse,
} from "@/lib/types";

/**
 * Surface d'API de l'application.
 *
 * Un module par domaine du backend, une fonction par endpoint, aucun appel
 * `apiFetch` ailleurs dans le code. L'intérêt est vérifiable : quand un chemin
 * change côté Spring, il ne se corrige qu'ici, et un endpoint qui n'apparaît
 * pas dans ce fichier n'est utilisé nulle part.
 *
 * Les corps de requête reprennent NOM POUR NOM les DTOs Java — `firstname` en
 * un mot à l'inscription mais `firstName` à la mise à jour du profil, par
 * exemple : cette incohérence est celle du backend, la reproduire est ce qui
 * fait que les requêtes passent.
 */

/* ---------------------------------------------------------------------------
   Authentification — /api/auth/**
   ------------------------------------------------------------------------ */

export const authApi = {
  /** POST /auth/login {phone, pin} → jetons (+ profil, non conservé ici). */
  login(phone: string, pin: string) {
    return apiFetch<AuthTokens>("/auth/login", {
      method: "POST",
      body: { phone, pin },
      anonymous: true,
    });
  },

  /**
   * POST /auth/register → 202 Accepted, SANS corps.
   *
   * Aucune session n'est ouverte : le compte reste désactivé jusqu'à la saisie
   * du code à 6 chiffres reçu par e-mail. C'est le même contrat que sur mobile
   * (`AuthProvider.register` laisse volontairement l'état à « non connecté »),
   * et l'écran d'inscription redirige donc vers la confirmation, pas vers
   * l'accueil.
   */
  register(input: {
    firstname: string;
    lastname: string;
    email: string;
    phoneNumber: string;
    countryCode: string;
    password: string;
  }) {
    return apiFetch<void>("/auth/register", {
      method: "POST",
      body: input,
      anonymous: true,
    });
  },

  /**
   * POST /auth/confirm — le code voyage dans le CORPS.
   *
   * Il transitait autrefois en paramètre d'URL ; or ce code active le compte, et
   * une URL finit dans les journaux du serveur et l'historique du navigateur
   * (cf. le commentaire de `ConfirmAccountRequest`). Ne pas le remettre en
   * query string « pour faire un lien cliquable ».
   */
  confirm(token: string) {
    return apiFetch<void>("/auth/confirm", {
      method: "POST",
      body: { token },
      anonymous: true,
    });
  },

  forgotPassword(email: string) {
    return apiFetch<void>("/auth/forgot-password", {
      method: "POST",
      body: { email },
      anonymous: true,
    });
  },

  resetPassword(token: string, newPassword: string) {
    return apiFetch<void>("/auth/reset-password", {
      method: "POST",
      body: { token, newPassword },
      anonymous: true,
    });
  },

  /** POST /auth/logout {refreshToken} — révoque ce refresh token ; le retrait local reste au client. */
  logout() {
    const refreshToken = readTokens()?.refreshToken;
    return apiFetch<void>("/auth/logout", {
      method: "POST",
      body: { refreshToken },
      anonymous: true,
    });
  },
};

/* ---------------------------------------------------------------------------
   Profil — /api/users/**
   ------------------------------------------------------------------------ */

export const userApi = {
  /** GET /users/me, ramené à la forme `CurrentUser` que lisent les écrans. */
  async me(signal?: AbortSignal): Promise<CurrentUser> {
    const u = await apiFetch<UserResponse>("/users/me", { signal });
    return {
      id: u.id,
      firstName: u.firstName,
      lastName: u.lastName,
      email: u.email,
      phoneNumber: u.phone,
      countryCode: u.country ?? "",
      kycLevel: u.kycTier,
      avatar: null,
      lastKnownIp: null,
      lastKnownUserAgent: null,
      createdAt: u.createdAt,
    };
  },

  updateProfile(input: {
    firstName: string;
    lastName: string;
    phoneNumber: string;
    avatar?: string | null;
  }) {
    return apiFetch<CurrentUser>("/users/me", { method: "PUT", body: input });
  },

  updateAvatar(avatar: string) {
    return apiFetch<CurrentUser>("/users/me/avatar", {
      method: "PUT",
      body: { avatar },
    });
  },

  changePassword(currentPassword: string, newPassword: string) {
    return apiFetch<void>("/users/me/password", {
      method: "POST",
      body: { currentPassword, newPassword },
    });
  },
};

/* ---------------------------------------------------------------------------
   Wallets — /api/wallets/**
   ------------------------------------------------------------------------ */

export const walletApi = {
  /**
   * GET /wallets, compte courant en tête : c'est lui que les opérations
   * créditent et débitent, l'épargne ne sert que de garantie aux prêts.
   */
  async list(signal?: AbortSignal): Promise<Wallet[]> {
    const raw = await apiFetch<WalletResponse[]>("/wallets", { signal });
    return raw
      .map((w) => ({
        id: w.id,
        type: w.type,
        currency: w.currency,
        balance: w.totalBalance,
        lockedBalance: w.lockedBalance,
        availableBalance: w.availableBalance,
        active: w.status === "ACTIVE",
      }))
      .sort((a, b) => (a.type === b.type ? 0 : a.type === "CURRENT" ? -1 : 1));
  },

  get(id: string, signal?: AbortSignal) {
    return apiFetch<Wallet>(`/wallets/${id}`, { signal });
  },

  create(currency = "XOF") {
    return apiFetch<Wallet>("/wallets", { method: "POST", body: { currency } });
  },
};

/* ---------------------------------------------------------------------------
   Transactions — /api/transactions/**
   ------------------------------------------------------------------------ */

export const transactionApi = {
  deposit(input: {
    walletId: string;
    amount: number;
    externalReference?: string;
    idempotencyKey: string;
  }) {
    return apiFetch<Transaction>("/transactions/deposit", {
      method: "POST",
      body: input,
    });
  },

  /**
   * POST /transactions/deposit/mobile-money → 202, écriture EN ATTENTE.
   *
   * Le wallet n'est PAS crédité : la demande part sur le téléphone du client,
   * qui la valide par son code Mobile Money, et c'est le webhook du prestataire
   * qui créditera.
   */
  depositByMobileMoney(input: {
    walletId: string;
    amount: number;
    mode: string;
    phoneNumber: string;
    idempotencyKey: string;
  }) {
    return apiFetch<Transaction>("/transactions/deposit/mobile-money", {
      method: "POST",
      body: input,
    });
  },

  /**
   * POST /transactions/withdraw/mobile-money → 202, écriture EN ATTENTE.
   *
   * Le wallet EST débité immédiatement — sinon la somme resterait dépensable
   * pendant le traitement — mais l'argent n'est pas encore arrivé. Un échec
   * recrédite le montant et les frais.
   */
  withdrawByMobileMoney(input: {
    walletId: string;
    amount: number;
    mode: string;
    phoneNumber: string;
    idempotencyKey: string;
  }) {
    return apiFetch<Transaction>("/transactions/withdraw/mobile-money", {
      method: "POST",
      body: input,
    });
  },

  withdraw(input: {
    walletId: string;
    amount: number;
    idempotencyKey: string;
  }) {
    return apiFetch<Transaction>("/transactions/withdraw", {
      method: "POST",
      body: input,
    });
  },

  transfer(input: {
    sourceWalletId: string;
    beneficiaryId: number;
    amount: number;
    description?: string;
    idempotencyKey: string;
  }) {
    return apiFetch<Transaction>("/transactions/transfer", {
      method: "POST",
      body: input,
    });
  },

  payMerchant(input: {
    sourceWalletId: string;
    merchantCode: string;
    amount: number;
    idempotencyKey: string;
  }) {
    return apiFetch<Transaction>("/transactions/pay-merchant", {
      method: "POST",
      body: input,
    });
  },

  /** GET /transactions/wallet/{id} — pagination Spring Data (page, size). */
  history(
    walletId: string,
    page: number,
    size: number,
    signal?: AbortSignal
  ) {
    return apiFetch<Page<Transaction>>(
      `/transactions/wallet/${walletId}${queryString({ page, size })}`,
      { signal }
    );
  },

  /** GET /transactions/{reference} — la référence, jamais l'identifiant technique. */
  byReference(reference: string, signal?: AbortSignal) {
    return apiFetch<Transaction>(`/transactions/${reference}`, { signal });
  },
};

/* ---------------------------------------------------------------------------
   Moyens de paiement — /api/payments/**
   ------------------------------------------------------------------------ */

export const paymentApi = {
  /**
   * POST /payments/deposits → 202, écriture EN ATTENTE, rien n'est crédité.
   *
   * La réponse porte `checkoutUrl`, la page GeniusPay où le client choisit son
   * opérateur et paie ; le compte courant est crédité à la confirmation.
   */
  deposit(input: { currency: string; amount: number; idempotencyKey: string }) {
    return apiFetch<DepositResponse>("/payments/deposits", {
      method: "POST",
      body: { currency: input.currency, amount: input.amount },
      headers: { "Idempotency-Key": input.idempotencyKey },
    });
  },

  /** Opérateurs disponibles. Sans `country`, ceux du pays de l'utilisateur. */
  methods(country?: string, signal?: AbortSignal) {
    return apiFetch<PaymentMethods>(`/payments/methods${queryString({ country })}`, {
      signal,
    });
  },
};

/* ---------------------------------------------------------------------------
   Coffres — /api/vaults/**
   ------------------------------------------------------------------------ */

export const vaultApi = {
  list(signal?: AbortSignal) {
    return apiFetch<Vault[]>("/vaults", { signal });
  },

  get(id: number, signal?: AbortSignal) {
    return apiFetch<Vault>(`/vaults/${id}`, { signal });
  },

  create(input: {
    walletId: string;
    name: string;
    purpose?: string;
    targetAmount?: number;
    initialAmount: number;
    /** Format AAAA-MM-JJ : le backend attend une `LocalDate`, pas un instant. */
    unlockDate?: string;
  }) {
    return apiFetch<Vault>("/vaults", { method: "POST", body: input });
  },

  addFunds(vaultId: number, amount: number) {
    return apiFetch<Vault>(`/vaults/${vaultId}/add-funds`, {
      method: "POST",
      body: { amount },
    });
  },

  /** Déblocage à échéance — refusé par le backend avant la date (`VaultLockedException`). */
  unlock(vaultId: number) {
    return apiFetch<Vault>(`/vaults/${vaultId}/unlock`, { method: "POST" });
  },

  /** Fermeture anticipée : possible avant l'échéance, avec la pénalité prévue côté backend. */
  closeEarly(vaultId: number) {
    return apiFetch<Vault>(`/vaults/${vaultId}/close`, { method: "POST" });
  },
};

/* ---------------------------------------------------------------------------
   Bénéficiaires — /api/beneficiaries/**
   ------------------------------------------------------------------------ */

export const beneficiaryApi = {
  list(signal?: AbortSignal) {
    return apiFetch<Beneficiary[]>("/beneficiaries", { signal });
  },

  create(input: {
    alias: string;
    phoneNumber: string;
    countryCode: string;
    network: MobileNetwork;
  }) {
    return apiFetch<Beneficiary>("/beneficiaries", {
      method: "POST",
      body: input,
    });
  },

  /**
   * DELETE /beneficiaries/{id} — désactivation, jamais suppression réelle.
   *
   * Politique assumée côté backend (cf. `User.java`) : un bénéficiaire ayant
   * servi à un virement reste référencé par le grand livre. L'interface dit
   * donc « retirer », pas « supprimer définitivement ».
   */
  remove(id: number) {
    return apiFetch<void>(`/beneficiaries/${id}`, { method: "DELETE" });
  },
};

/* ---------------------------------------------------------------------------
   Marchands — /api/merchants/**
   ------------------------------------------------------------------------ */

export const merchantApi = {
  /** GET /merchants/{code} — aucun solde exposé, juste de quoi confirmer qui l'on paie. */
  byCode(code: string, signal?: AbortSignal) {
    return apiFetch<Merchant>(`/merchants/${encodeURIComponent(code)}`, {
      signal,
    });
  },
};

/* ---------------------------------------------------------------------------
   Crédit — /api/credit/**
   ------------------------------------------------------------------------ */

export const creditApi = {
  /** GET /credit/score — recalculé paresseusement par le backend si le cache a expiré. */
  score(signal?: AbortSignal) {
    return apiFetch<ScoreBreakdown>("/credit/score", { signal });
  },

  scoreHistory(signal?: AbortSignal) {
    return apiFetch<ScoreBreakdown[]>("/credit/score/history", { signal });
  },

  /**
   * GET /credit/capacity — le MONTANT, par durée.
   *
   * Séparé du score à dessein : le score dit si l'on prête et à quel taux, la
   * capacité dit combien. C'est cette route que l'écran de demande interroge.
   */
  capacity(signal?: AbortSignal) {
    return apiFetch<LoanCapacity>("/credit/capacity", { signal });
  },

  loans(signal?: AbortSignal) {
    return apiFetch<Loan[]>("/credit/loans", { signal });
  },

  loan(id: number, signal?: AbortSignal) {
    return apiFetch<Loan>(`/credit/loans/${id}`, { signal });
  },

  apply(input: {
    walletId: string;
    requestedAmount: number;
    durationMonths: number;
    purpose?: string;
  }) {
    return apiFetch<Loan>("/credit/loans", { method: "POST", body: input });
  },

  /** Remboursement intégral : le backend débite le wallet et met le score à jour. */
  repay(loanId: number) {
    return apiFetch<Loan>(`/credit/loans/${loanId}/repay`, { method: "POST" });
  },
};

/* ---------------------------------------------------------------------------
   Virements programmés — /api/scheduled-transfers/**
   ------------------------------------------------------------------------ */

export const scheduledTransferApi = {
  list(signal?: AbortSignal) {
    return apiFetch<ScheduledTransfer[]>("/scheduled-transfers", { signal });
  },

  create(input: {
    walletId: string;
    targetVaultId?: number;
    frequency: ScheduleFrequency;
    executionDay: number;
    amount: number;
    description?: string;
  }) {
    return apiFetch<ScheduledTransfer>("/scheduled-transfers", {
      method: "POST",
      body: input,
    });
  },

  pause(id: number) {
    return apiFetch<ScheduledTransfer>(`/scheduled-transfers/${id}/pause`, {
      method: "POST",
    });
  },

  resume(id: number) {
    return apiFetch<ScheduledTransfer>(`/scheduled-transfers/${id}/resume`, {
      method: "POST",
    });
  },

  remove(id: number) {
    return apiFetch<void>(`/scheduled-transfers/${id}`, { method: "DELETE" });
  },
};

/* ---------------------------------------------------------------------------
   Notifications — /api/notifications/**
   ------------------------------------------------------------------------ */

export const notificationApi = {
  list(page: number, size: number, signal?: AbortSignal) {
    return apiFetch<Page<AppNotification>>(
      `/notifications${queryString({ page, size })}`,
      { signal }
    );
  },

  /** Réponse `{ "count": n }` — le nombre n'arrive pas nu. */
  unreadCount(signal?: AbortSignal) {
    return apiFetch<{ count: number }>("/notifications/unread-count", { signal });
  },

  markAsRead(id: number) {
    return apiFetch<void>(`/notifications/${id}/read`, { method: "POST" });
  },

  markAllAsRead() {
    return apiFetch<void>("/notifications/read-all", { method: "POST" });
  },
};
