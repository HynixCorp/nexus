import { useLanguage } from "./language";
import { translate } from "./i18n";
import { useEffect, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { Box, Check, Sparkles, Zap } from "lucide-react";
import { billing, mockMode, players } from "./api";
import { Notice } from "./components";
import { useAction, useQuery } from "./hooks";
import { useSession } from "./session";
import { HostingPlanComparison } from "./hosting-plans";

const planNames: Record<string, string> = { free: "Free", plus: "Plus", pro: "Pro" };

const plans = [
  { id: "free", name: "Free", icon: Box, copy: "A world to call your own.", slots: "1 server", memory: "2 GiB RAM per server", domains: "Nexus server address" },
  { id: "plus", name: "Plus", icon: Zap, copy: "More room for worlds and friends.", slots: "3 servers", memory: "4 GiB RAM per server", domains: "3 custom domains" },
  { id: "pro", name: "Pro", icon: Sparkles, copy: "For communities that host regularly.", slots: "10 servers", memory: "8 GiB RAM per server", domains: "10 custom domains" },
];

export function Plans() {
  const { t } = useLanguage();
  const { session } = useSession();
  const action = useAction();
  const status = useQuery((signal) => billing.getBillingStatus({}, { signal }), []);
  const uuid = session?.player?.uuid;
  const profile = useQuery(async (signal) => {
    if (uuid) return (await players.getProfile({ uuid }, { signal })).profile;
  }, [uuid], 5000);
  const [params] = useSearchParams();
  const [result, setResult] = useState<string | null>(null);
  useEffect(() => setResult(params.get("checkout")), [params]);
  const current = profile.data?.plan || (!uuid ? "" : undefined);

  function checkout(plan: string) {
    return action.run(async () => {
      const response = await billing.createCheckout({ plan });
      if (!response.checkoutUrl) throw new Error(translate("Checkout could not start."));
      window.location.assign(response.checkoutUrl);
    });
  }

  return <>
    <div className="page-heading"><div><h1>{t("Hosting plans")}</h1><p>{t("Every plan includes persistent worlds that wake when players join.")}</p></div></div>
    {result === "complete" && <p className="checkout-message" role="status">{mockMode ? t("Demo checkout complete.") : t("Checkout complete. Your plan will update after Stripe confirms your subscription.")}</p>}
    {result === "canceled" && <p role="status" className="checkout-message">{t("Checkout canceled. Your current plan is still active.")}</p>}
    <Notice>{action.error || status.error || profile.error}</Notice>
    <div className="card-grid plan-grid">
      {plans.map(({ id, name, icon: Icon, copy, slots, memory, domains }) => <article key={id} className={`card plan-card ${id === "plus" ? "featured" : ""}`}>
        <div className="server-top"><span className="server-icon"><Icon size={22} /></span>{current === id && <span className="phase online">{t("Current plan")}</span>}</div>
        <div><h2>{name}</h2><p className="muted">{t(copy)}</p></div>
        <ul>{[slots, memory, domains].map((feature) => <li key={feature}><Check size={17} />{t(feature)}</li>)}</ul>
        {id === "free" ? <Link className="button full" to="/servers/new">{t("Create a server")}</Link>
          : uuid ? <button className={`button full ${id === "plus" ? "primary" : ""}`} disabled={!status.data?.enabled || action.busy}
              onClick={() => void checkout(current === id ? "manage" : id)}>{current === id ? t("Manage billing") : t("Choose {name}", { name })}</button>
          : <Link className="button full" to="/login" state={{ from: "/plans" }}>{t("Sign in to choose")} {name}</Link>}
      </article>)}
    </div>
    <HostingPlanComparison />
    {status.data?.enabled === false && <p className="muted">{t("Paid checkout is currently unavailable.")}</p>}
  </>;
}
