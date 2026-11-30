import { useState } from "react";
import { ShieldCheck } from "lucide-react";
import { session, useSession } from "../lib/session";
import { TwoFactorSetupFlow } from "../components/TwoFactor";
import { Button } from "../components/ui";

/**
 * The server's admin asks everyone with a password to use two-factor sign-in, and this person
 * hasn't set it up yet: until they do, nothing else opens (the server answers 403). The same setup
 * as Settings › Security: scan, confirm, then the recovery codes.
 */
export function TwoFactorRequired() {
  const server = useSession((s) => s.config?.serverName) ?? "SuperAwesomeMagicalHealth";
  const [started, setStarted] = useState(false);
  return (
    <div className="login-page">
      <div className={`login-card ${started ? "is-wide" : ""}`}>
        <span className="connect-icon" aria-hidden="true"><ShieldCheck size={36} /></span>
        <h1>Set up two-factor sign-in</h1>
        <p className="login-sub">
          {server}'s admin asks everyone who signs in with a password to add a second step: a code from an app on your phone.
          It takes a minute.
        </p>
        {started ? (
          <div className="login-form">
            <TwoFactorSetupFlow onDone={() => session.setUpDone()} />
          </div>
        ) : (
          <Button variant="primary" className="wide" onClick={() => setStarted(true)}><ShieldCheck size={18} /> Set it up</Button>
        )}
        <button className="link-btn" onClick={() => void session.signOut()}>Sign out</button>
      </div>
    </div>
  );
}
