"use client";

import { Suspense, useState } from "react";
import Link from "next/link";
import { useRouter, useSearchParams } from "next/navigation";
import { useSession } from "@/lib/session";
import { describeActionError } from "@/lib/use-resource";
import { Alert, Button, Field, Input } from "@/components/ui/primitives";
import { PasswordInput } from "@/components/ui/password-input";

/**
 * Connexion : numéro de téléphone + PIN, comme sur le mobile.
 *
 * Le numéro est envoyé tel que saisi — `90000000`, `+228 90 00 00 00` et
 * `0022890000000` désignent le même compte, c'est le backend qui normalise
 * (`PhoneNumbers`). Le valider ici en rejetterait des formes qu'il accepte.
 */
export default function LoginPage() {
  return (
    /* `useSearchParams` impose une frontière de suspense : sans elle, Next
       refuse de pré-rendre la page. */
    <Suspense fallback={null}>
      <LoginForm />
    </Suspense>
  );
}

function LoginForm() {
  const { login } = useSession();
  const router = useRouter();
  const searchParams = useSearchParams();

  const [phone, setPhone] = useState("");
  const [pin, setPin] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setError(null);
    setSubmitting(true);

    try {
      await login(phone.trim(), pin);
      /* Retour à la page demandée avant la redirection. `startsWith("/")`
         écarte une destination absolue : sans ce contrôle, un lien
         `?suite=https://…` transformerait cet écran en tremplin de
         redirection vers un site tiers. */
      const next = searchParams.get("suite");
      router.replace(next && next.startsWith("/") ? next : "/mon-compte");
    } catch (caught) {
      setError(describeActionError(caught));
      setSubmitting(false);
    }
  };

  return (
    <div className="rise">
      <h1 className="font-display text-3xl font-semibold tracking-tight text-ink-950">
        Bon retour
      </h1>
      <p className="mt-2 text-ink-500">
        Connectez-vous pour accéder à votre compte Kola.
      </p>

      <form onSubmit={handleSubmit} className="mt-8 space-y-4" noValidate>
        {error ? <Alert tone="danger">{error}</Alert> : null}

        <Field label="Numéro de téléphone" htmlFor="phone">
          <Input
            id="phone"
            type="tel"
            inputMode="tel"
            autoComplete="tel"
            required
            value={phone}
            onChange={(event) => setPhone(event.target.value)}
            placeholder="+228 90 00 00 00"
          />
        </Field>

        <Field label="Code PIN" htmlFor="pin" hint="4 à 6 chiffres">
          <PasswordInput
            id="pin"
            inputMode="numeric"
            autoComplete="current-password"
            maxLength={6}
            required
            value={pin}
            onChange={(event) => setPin(event.target.value.replace(/\D/g, ""))}
            placeholder="••••"
          />
        </Field>

        <Button type="submit" size="lg" full loading={submitting}>
          Se connecter
        </Button>
      </form>

      {/* Le verrouillage après plusieurs PIN erronés est une règle du backend
          (`app.security.auth.max-pin-attempts`) : l'annoncer évite de la
          découvrir au moment où le compte se ferme. */}
      <p className="mt-6 text-xs text-ink-400">
        Après plusieurs codes PIN erronés, votre compte est verrouillé
        temporairement.
      </p>

      <p className="mt-8 border-t border-line pt-6 text-sm text-ink-600">
        Pas encore de compte ?{" "}
        <Link href="/inscription" className="font-semibold text-kola-600 hover:underline">
          Créer un compte
        </Link>
      </p>
    </div>
  );
}
