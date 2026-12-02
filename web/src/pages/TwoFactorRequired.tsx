import { useState } from "react";
import { Fingerprint, ShieldCheck } from "lucide-react";
import { api } from "../lib/api";
import { passkeyPlace, passkeysUsable } from "../lib/passkeys";
import { session, useSession } from "../lib/session";
import { AddPasskeyFlow } from "../components/Passkeys";
import { TwoFactorSetupFlow } from "../components/TwoFactor";
import { Button, useLoad } from "../components/ui";

/**
 * The server's admin asks everyone with a password to use two-factor sign-in, and this person
 * hasn't set it up yet: until they do, nothing else opens (the server answers 403). The same setup
 * as Settings › Security: scan, confirm, then the recovery codes.
 */
export function TwoFactorRequired() {
  const config = useSession((s) => s.config);
  const server = config?.serverName ?? "SuperAwesomeMagicalHealth";
  const [started, setStarted] = useState<"code" | "passkey" | null>(null);
  // A passkey is a second factor too, where this browser can make one for this server.
  const passkeys = useLoad(() => api.passkeys(), []);
  const canPasskey = !!passkeys.data?.available && passkeysUsable(passkeyPlace(), passkeys.data.rpId);
  return (
    <div className="login-page">
      <div className={`login-card ${started ? "is-wide" : ""}`}>
        <span className="connect-icon" aria-hidden="true"><ShieldCheck size={36} /></span>
        <h1>Set up two-factor sign-in</h1>
        <p className="login-sub">
          {server}'s admin asks everyone who signs in with a password to add a second step: a code from an app on your phone
          {canPasskey ? ", or a passkey" : ""}. It takes a minute.
        </p>
        {started === "code" && (
          <div className="login-form">
            <TwoFactorSetupFlow onDone={() => session.setUpDone()} />
          </div>
        )}
        {started === "passkey" && passkeys.data && (
          <div className="login-form">
            <AddPasskeyFlow list={passkeys.data} onDone={() => session.setUpDone()} onCancel={() => setStarted(null)} />
          </div>
        )}
        {!started && (
          <>
            <Button variant="primary" className="wide" onClick={() => setStarted("code")}><ShieldCheck size={18} /> Set it up</Button>
            {canPasskey && <Button variant="tonal" className="wide" onClick={() => setStarted("passkey")}><Fingerprint size={18} /> Add a passkey instead</Button>}
          </>
        )}
        <button className="link-btn" onClick={() => void session.signOut()}>Sign out</button>
      </div>
    </div>
  );
}
