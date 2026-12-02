import { useLanguage } from "./language";
import { Link } from "react-router-dom";

export const minecraftNotice = "Not an official Minecraft product, not approved by or associated with Mojang or Microsoft.";
const supportEmail = import.meta.env.VITE_NEXUS_SUPPORT_EMAIL || "";
const operator = import.meta.env.VITE_NEXUS_OPERATOR_NAME || "Nexus network operators";

function Contact() {
  return supportEmail ? <a className="text-link" href={`mailto:${supportEmail}`}>{supportEmail}</a> : <>Nexus staff in the Minecraft lobby</>;
}

export function Legal({ page }: { page: "terms" | "refunds" | "privacy" }) {
  const { locale, t } = useLanguage();
  return <article className="card legal-copy" lang="en">
    {locale !== "en-US" && <p lang={locale}>{t("This policy is available in English.")}</p>}
    {page === "terms" && <>
      <h1>Terms of sale</h1>
      <p>{operator} provide the Nexus Minecraft Java network and its store. Store entitlements apply to the selected Nexus player account.</p>
      <h2>Prices and delivery</h2>
      <p>Each listing shows its price, payment methods, included content and any eligibility or availability limits. Stripe shows the final total and any applicable tax for card payments. Nexus grants paid items and subscriptions when the payment provider confirms payment. Review the recipient’s Minecraft name before gifting.</p>
      <h2>Perks and virtual currency</h2>
      <p>Supporter perks are cosmetics and conveniences. Coins and gems can be used for eligible items on Nexus. They have no cash value and cannot be redeemed for cash or used on other networks. All store packs and bundles have fixed contents.</p>
      <h2>Subscriptions</h2>
      <p>Listings marked monthly renew until canceled. Open the billing management link for a hosting subscription or use the subscription management details in your Stripe receipt. For account or billing support, contact <Contact />.</p>
      <p><Link className="text-link" to="/account/purchases">Purchase history</Link> · <Link className="text-link" to="/refunds">Refund policy</Link></p>
    </>}
    {page === "refunds" && <>
      <h1>Refund policy</h1>
      <p>For a failed delivery, duplicate charge or unauthorized payment, contact <Contact /> with the order ID from your <Link className="text-link" to="/account/purchases">purchase history</Link> and your Minecraft name.</p>
      <h2>How requests are handled</h2>
      <p>We review payment and delivery details and apply your rights under applicable consumer law. A refund can reverse the associated item, currency or entitlement. After a refund is processed, your payment provider determines when the credit appears.</p>
      <h2>Subscription renewals</h2>
      <p>Cancel before the next renewal to stop future charges. If you need help canceling or believe a renewal was incorrect, contact <Contact />.</p>
    </>}
    {page === "privacy" && <>
      <h1>Privacy notice</h1>
      <p>{operator} are responsible for how Nexus handles your information. For privacy requests, including access or correction, contact <Contact />.</p>
      <h2>Account and gameplay</h2>
      <p>Nexus uses your Minecraft UUID and name to connect your game and web accounts. We use a session cookie to keep you signed in. Your browser stores your theme preference and temporary checkout retry data. Gameplay records support stats, rankings, guilds, moderation and server operation.</p>
      <h2>Public pages</h2>
      <p>Public information can include a player name, level, game stats, ranked badges and guild tag. Nexus uses progression privacy settings to control public player profile and leaderboard visibility.</p>
      <h2>Payments and sign-in providers</h2>
      <p>Stripe processes online payments. Nexus keeps order, payment status, entitlement and creator attribution records to deliver purchases, provide receipts and handle disputes. Microsoft processes credentials on its sign-in page and supplies the Minecraft identity used by Nexus.</p>
      <h2>Retention</h2>
      <p>Nexus keeps information as needed to operate the network, resolve disputes and meet recordkeeping obligations.</p>
    </>}
  </article>;
}
