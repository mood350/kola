"use client";

import { Suspense, useEffect, useState } from "react";
import { useSearchParams } from "next/navigation";
import { useSession } from "@/lib/session";
import { paymentApi } from "@/lib/services";
import { newIdempotencyKey } from "@/lib/api";
import { describeActionError } from "@/lib/use-resource";
import { Alert, Button, Card } from "@/components/ui/primitives";
import { PageHeader } from "@/components/layout/page-header";
import { AmountField, parseAmount } from "@/components/money/amount-field";
import { NoWalletNotice } from "@/components/money/wallet-picker";
import { OperationResult } from "@/components/money/operation-result";
import type { DepositResponse, Transaction } from "@/lib/types";

/** Plancher de GeniusPay (`app.geniuspay.minimum-amount`). */
const MINIMUM = 200;

/**
 * Dépôt Mobile Money via GeniusPay.
 *
 * Le client saisit un montant, le backend ouvre une écriture EN ATTENTE et
 * renvoie la page de paiement GeniusPay, où il choisit Wave, Orange Money,
 * MTN, Moov ou carte. Le compte courant n'est crédité qu'à la confirmation de
 * GeniusPay (webhook ou rapprochement) — jamais par le retour du navigateur
 * sur `?statut=succes`, qu'importe qui peut taper dans une barre d'adresse.
 *
 * ═══ LA CLÉ D'IDEMPOTENCE ═══
 *
 * Créée avec l'intention, pas à l'envoi, et renouvelée seulement après un
 * succès ou un changement de montant. Un double clic ou une réponse perdue
 * rejoue la même clé : le backend rend la même écriture et le même lien, pas un
 * second paiement.
 */
export default function DepositPage() {
  return (
    /* `useSearchParams` impose une frontière de suspense au pré-rendu. */
    <Suspense fallback={null}>
      <DepositForm />
    </Suspense>
  );
}

function DepositForm() {
  const { activeWallet, reloadWallets } = useSession();
  const returned = useSearchParams().get("statut");

  const [amount, setAmount] = useState("");
  const [idempotencyKey, setIdempotencyKey] = useState(newIdempotencyKey);
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [result, setResult] = useState<Transaction | null>(null);

  /* Retour de GeniusPay : le webhook arrive en général dans la foulée, relire
     les soldes montre le crédit sans attendre une navigation. */
  useEffect(() => {
    if (returned === "succes") void reloadWallets();
  }, [returned, reloadWallets]);

  if (!activeWallet) {
    return (
      <>
        <PageHeader title="Déposer" backHref="/mon-compte" backLabel="Accueil" />
        <NoWalletNotice />
      </>
    );
  }

  const value = parseAmount(amount, { min: MINIMUM });

  const changeAmount = (next: string) => {
    setAmount(next);
    /* Autre montant, autre intention : garder la clé ferait rendre l'ancien
       dépôt au lieu d'ouvrir celui-ci. */
    setIdempotencyKey(newIdempotencyKey());
  };

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (value === null) return;

    setError(null);
    setSubmitting(true);
    try {
      const deposit = await paymentApi.deposit({
        currency: activeWallet.currency,
        amount: value,
        idempotencyKey,
      });
      setResult(toTransaction(deposit));
    } catch (caught) {
      setError(describeActionError(caught));
    } finally {
      setSubmitting(false);
    }
  };

  const restart = () => {
    setResult(null);
    setAmount("");
    setIdempotencyKey(newIdempotencyKey());
  };

  return (
    <>
      <PageHeader
        title="Déposer de l'argent"
        description="Rechargez votre compte Kola depuis votre Mobile Money."
        backHref="/mon-compte"
        backLabel="Accueil"
      />

      {returned === "succes" && !result ? (
        <Alert tone="positive" title="Paiement transmis">
          Votre compte sera crédité dès que l&apos;opérateur aura confirmé,
          en général en quelques secondes. Suivez-le dans vos transactions.
        </Alert>
      ) : null}
      {returned === "echec" && !result ? (
        <Alert tone="warning" title="Paiement non abouti">
          Aucun montant n&apos;a été crédité. Vous pouvez recommencer.
        </Alert>
      ) : null}

      {result ? (
        <OperationResult transaction={result} onRestart={restart} restartLabel="Nouveau dépôt" />
      ) : (
        <Card>
          <form onSubmit={handleSubmit} className="space-y-5" noValidate>
            {error ? <Alert tone="danger">{error}</Alert> : null}

            <AmountField
              value={amount}
              onChange={changeAmount}
              quickAmounts={[1000, 5000, 10_000, 25_000]}
            />

            <p className="text-sm text-ink-500">
              Vous choisirez votre opérateur (Wave, Orange Money, MTN, Moov) ou la
              carte sur la page sécurisée de GeniusPay. Dépôt gratuit, minimum{" "}
              {MINIMUM} {activeWallet.currency}.
            </p>

            <Button type="submit" size="lg" full loading={submitting} disabled={value === null}>
              Continuer vers le paiement
            </Button>
          </form>
        </Card>
      )}
    </>
  );
}

/** La réponse du dépôt, sous la forme que lit `OperationResult` (lien de paiement compris). */
function toTransaction(deposit: DepositResponse): Transaction {
  return {
    id: deposit.reference,
    reference: deposit.reference,
    type: "DEPOSIT",
    status: deposit.status,
    amount: deposit.amount,
    fee: 0,
    currency: deposit.currency,
    receiverCurrency: null,
    exchangeRate: null,
    walletId: null,
    receiverPhoneNumber: null,
    receiverCountryCode: null,
    description: "Dépôt Mobile Money",
    idempotencyKey: null,
    paymentUrl: deposit.checkoutUrl,
    createdAt: new Date().toISOString(),
  };
}
