import { useRef, useState } from "react";
import { Link, Navigate, NavLink, Outlet, useLocation, useNavigate, useOutletContext, useParams, useSearchParams } from "react-router-dom";
import { ArrowRight, Badge, Box, Crown, Flame, Footprints, Gem, Gift, MoveUpRight, Palette, PawPrint, Smile, Snowflake, Sparkles, Ticket, Timer, Trophy, WandSparkles } from "lucide-react";
import { Code, ConnectError } from "@connectrpc/connect";
import { auth, economy, finishDemoCheckout, progression } from "./api";
import { Empty, Notice } from "./components";
import { EconomyCurrency, EconomyProductKind as Kind, EconomyRarity, type EconomyProduct, type ListCatalogResponse, type SupporterPerks } from "./gen/nexus/v1/economy_pb";
import { BattlePassTrack, type BattlePassProgress, type ProgressionReward } from "./gen/nexus/v1/progression_pb";
import { useAction, useQuery } from "./hooks";
import { usePageMetadata } from "./page-meta";
import { useSession } from "./session";
import { availability, buildCheckout, dateLabel, displayLabel, priceOptions, seasonId, virtualPrice, type PaymentMethod } from "./store-model";
import valley from "./assets/nexus-valley.webp";

const sections = [
  { path: "ranks", title: "Ranks", icon: Crown, kind: Kind.SUPPORTER_RANK },
  { path: "gems", title: "Gems", icon: Gem, kind: Kind.GEM_PACK },
  { path: "cosmetics", title: "Cosmetics", icon: Sparkles, kind: Kind.COSMETIC },
  { path: "bundles", title: "Bundles", icon: Gift, kind: Kind.BUNDLE },
  { path: "seasonal", title: "Seasonal", icon: Timer },
  { path: "battle-pass", title: "Battle Pass", icon: Ticket, kind: Kind.BATTLE_PASS },
];

export function StoreLayout() {
  const catalog = useQuery((signal) => economy.listCatalog({ includeUnavailable: true }, { signal }), []);
  return <>
    <nav className="subnav" aria-label="Store navigation">
      <NavLink to="/store" end>Store</NavLink>
      {sections.map(({ path, title }) => <NavLink key={path} to={`/store/${path}`}>{title}</NavLink>)}
    </nav>
    <Outlet context={catalog} />
  </>;
}

function useCatalog() {
  return useOutletContext<ReturnType<typeof useQuery<ListCatalogResponse>>>();
}

function CatalogStatus() {
  const catalog = useCatalog();
  return <>
    <Notice>{catalog.error && <>{catalog.error} <button className="text-link" onClick={catalog.reload}>Retry</button></>}</Notice>
    {catalog.loading && <p role="status">Loading the store…</p>}
  </>;
}

export function productPath(id: string) {
  return `/store/product/${encodeURIComponent(id)}`;
}

const slotIcons: Record<string, typeof Sparkles> = {
  kill_effect: Flame, death_effect: Snowflake, victory: Trophy, projectile_trail: MoveUpRight, walk_trail: Footprints,
  cage: Box, chat_color: Palette, title: Badge, pet: PawPrint, gadget: WandSparkles, emote: Smile,
};

function rarityLabel(product: EconomyProduct) {
  return product.rarity ? displayLabel(EconomyRarity[product.rarity]?.toLowerCase() ?? "") : "";
}

function ProductArt({ product }: { product: EconomyProduct }) {
  const Icon = slotIcons[product.slot] ?? sections.find(({ kind }) => kind === product.kind)?.icon ?? Sparkles;
  const rarity = EconomyRarity[product.rarity]?.toLowerCase() || "unspecified";
  return <div className={`product-art rarity-${rarity}`} aria-hidden="true"><Icon size={34} strokeWidth={1.4} /></div>;
}

function ProductPrices({ product }: { product: EconomyProduct }) {
  const prices = priceOptions(product.price);
  return <p className="product-prices">{prices.map(({ label }) => label).join("  /  ") || "Price unavailable"}</p>;
}

function ProductGrid({ products }: { products: EconomyProduct[] }) {
  return <div className="card-grid">{products.map((product) => <article key={product.id} className="card product-card">
    <ProductArt product={product} />
    <div className="product-copy">
      <h3><Link to={productPath(product.id)}>{product.displayName} <ArrowRight aria-hidden="true" size={16} /></Link></h3>
      {product.kind === Kind.COSMETIC && <small className="muted">{[displayLabel(product.slot), rarityLabel(product)].filter(Boolean).join(" · ")}</small>}
      <p className="muted">{product.description}</p>
      <ProductPrices product={product} />
      {product.availableUntil && <small className="muted">Ends {dateLabel(product.availableUntil)} UTC</small>}
      {availability(product) === "upcoming" && <small className="muted">Arrives {dateLabel(product.availableFrom)} UTC</small>}
      {availability(product) === "ended" && <small className="muted">Offer ended</small>}
    </div>
  </article>)}</div>;
}

const stripeReturnKey = "nexus:economy-checkout";

function consumeCheckoutReturn() {
  try {
    const started = Number(sessionStorage.getItem(stripeReturnKey));
    sessionStorage.removeItem(stripeReturnKey);
    return started > 0 && Date.now() - started < 2 * 60 * 60 * 1000;
  } catch { return false; }
}

export function StoreHome() {
  const [params] = useSearchParams();
  const [returned] = useState(consumeCheckoutReturn);
  const status = params.get("checkout") || (returned ? "canceled" : "");
  const catalog = useCatalog();
  const featured = catalog.data?.products.filter((product) => (product.kind === Kind.BUNDLE || product.availableUntil) && availability(product) === "available").slice(0, 3);
  if (["complete", "success", "cancel", "canceled"].includes(status)) {
    return <Navigate replace to={`/store/checkout?status=${status}`} />;
  }
  return <>
    <section className="store-hero" style={{ backgroundImage: `linear-gradient(90deg, #0b231beF, #0b231b80), url(${valley})` }}>
      <h1>Nexus Store</h1>
      <p>Customize your wins, collect cosmetics and support the network.</p>
      <div className="actions"><Link className="button primary" to="/store/ranks">Compare ranks <ArrowRight size={17} aria-hidden="true" /></Link>
        <Link className="button hero-secondary" to="/store/cosmetics">Explore cosmetics</Link></div>
    </section>
    <div className="store-categories">{sections.map(({ path, title, icon: Icon }) =>
      <Link className="card" key={path} to={`/store/${path}`}><Icon size={22} aria-hidden="true" />{title}<ArrowRight size={16} aria-hidden="true" /></Link>)}</div>
    <CatalogStatus />
    {!!featured?.length && <section className="feature-section"><div className="page-heading"><h2>Featured offers</h2></div><ProductGrid products={featured} /></section>}
  </>;
}

const headings = {
  gems: ["Gem packs", "Top up your Nexus wallet. Each pack contains a fixed number of gems."],
  cosmetics: ["Cosmetics gallery", "Browse by slot. Rarity describes the visual collection."],
  bundles: ["Cosmetic bundles", "Each bundle shows every cosmetic it includes."],
  seasonal: ["Seasonal offers", "Shop currently available offers and see what’s coming next."],
} as const;

export function StoreGroup({ group }: { group: keyof typeof headings }) {
  const catalog = useCatalog();
  const [slot, setSlot] = useState("");
  const kind = sections.find(({ path }) => path === group)?.kind;
  const products = catalog.data?.products.filter((product) => availability(product) !== "ended" && (
    group === "seasonal" ? !!(product.availableUntil || product.availableFrom || product.seasonId) : product.kind === kind));
  const slots = [...new Set(products?.map((product) => product.slot).filter(Boolean))].sort();
  const shown = products?.filter((product) => group !== "cosmetics" || !slot || slot === product.slot);
  return <>
    <div className="page-heading"><div><h1>{headings[group][0]}</h1><p>{headings[group][1]}</p></div>
      {group === "cosmetics" && slots.length > 0 && <label className="filter-label">Cosmetic slot
        <select value={slot} onChange={(event) => setSlot(event.target.value)}>
          <option value="">All slots</option>{slots.map((id) => <option value={id} key={id}>{displayLabel(id)}</option>)}
        </select></label>}
    </div>
    <CatalogStatus />
    {shown?.length ? <ProductGrid products={shown} /> : shown && <Empty title="No offers here right now" />}
  </>;
}

const perks: { label: string; value: (perk?: SupporterPerks) => string }[] = [
  { label: "Chat prefix · Cosmetic", value: (perk) => perk?.prefix?.replace(/<[^>]*>/g, "") || perk?.displayName || "—" },
  { label: "Chat color · Cosmetic", value: (perk) => perk?.chatColor ? displayLabel(perk.chatColor) : "—" },
  { label: "Monthly gems · Cosmetic currency", value: (perk) => perk?.monthlyGems.toLocaleString() || "—" },
  { label: "Queue priority", value: (perk) => perk?.queuePriority ? "Casual and ranked" : "—" },
  { label: "Private game slots added to your plan", value: (perk) => perk?.extraPrivateGameSlots ? `+${perk.extraPrivateGameSlots}` : "—" },
  { label: "Extra saved kit layouts · Convenience", value: (perk) => String(perk?.extraSavedKitLayouts ?? 0) },
];

export function RankComparison() {
  const catalog = useCatalog();
  const ranks = catalog.data?.products.filter((product) => product.kind === Kind.SUPPORTER_RANK && availability(product) === "available");
  return <>
    <div className="page-heading"><div><h1>Supporter ranks</h1><p>Compare cosmetic perks and conveniences for your time on Nexus.</p></div></div>
    <CatalogStatus />
    {ranks?.some((rank) => rank.supporter?.queuePriority) && <p>Priority tickets move ahead in the same queue. Players who reach the wait limit join the priority group in arrival order. Ranked rating and party-size rules still apply.</p>}
    {ranks?.length === 0 && <Empty title="Supporter ranks are currently unavailable" />}
    {!!ranks?.length && <div className="card table-wrap" tabIndex={0} role="region" aria-label="Supporter rank comparison">
      <table className="comparison"><caption className="sr-only">Supporter perks and prices</caption>
        <thead><tr><th scope="col">Perk</th><th scope="col">Free</th>{ranks.map((rank) => <th scope="col" key={rank.id}><Link className="text-link" to={productPath(rank.id)}>{rank.displayName}</Link></th>)}</tr></thead>
        <tbody>
          <tr><th scope="row">Price</th><td>Free</td>{ranks.map((rank) => <td key={rank.id}><ProductPrices product={rank} /></td>)}</tr>
          {perks.map(({ label, value }) => <tr key={label}><th scope="row">{label}</th><td>{value()}</td>{ranks.map((rank) => <td key={rank.id}>{value(rank.supporter)}</td>)}</tr>)}
        </tbody>
      </table>
    </div>}
  </>;
}

function Reward({ reward, itemName }: { reward?: ProgressionReward; itemName: (id: string) => string }) {
  const items = [
    ...(reward?.itemIds.map(itemName) ?? []),
    ...(reward?.coins ? [virtualPrice(reward.coins, EconomyCurrency.COINS)] : []),
    ...(reward?.gems ? [virtualPrice(reward.gems, EconomyCurrency.GEMS)] : []),
  ];
  return <>{items.join(", ") || "—"}</>;
}

function PassTiers({ pass, claim }: { pass: BattlePassProgress; claim?: (tier: number, track: BattlePassTrack) => void }) {
  const catalog = useCatalog();
  const itemName = (id: string) => catalog.data?.products.find((product) => product.id === id)?.displayName ?? displayLabel(id);
  return <div className="card table-wrap" tabIndex={0} role="region" aria-label="Battle pass rewards"><table>
    <caption className="sr-only">Fixed rewards by tier</caption>
    <thead><tr><th scope="col">Tier</th><th scope="col">Free track</th><th scope="col">Premium track</th></tr></thead>
    <tbody>{pass.tiers.map((entry) => <tr key={entry.tier}>
      <th scope="row">{entry.tier}<small className="muted detail-line">{entry.requiredXp.toLocaleString()} XP</small></th>
      <td><Reward reward={entry.freeReward} itemName={itemName} />{entry.freeClaimed ? <small className="success detail-line">Claimed</small> :
        entry.freeReward && claim && pass.xp >= entry.requiredXp && <button className="button detail-line" onClick={() => claim(entry.tier, BattlePassTrack.FREE)}>Claim free tier {entry.tier}</button>}</td>
      <td><Reward reward={entry.premiumReward} itemName={itemName} />{entry.premiumClaimed ? <small className="success detail-line">Claimed</small> :
        entry.premiumReward && claim && pass.premiumUnlocked && pass.xp >= entry.requiredXp && <button className="button detail-line" onClick={() => claim(entry.tier, BattlePassTrack.PREMIUM)}>Claim premium tier {entry.tier}</button>}</td>
    </tr>)}</tbody>
  </table></div>;
}

function usePass(season = seasonId, enabled = true) {
  const { session } = useSession();
  return useQuery(async (signal) => {
    if (!enabled) return;
    try {
      return (await progression.getBattlePass({ seasonId: season }, { signal })).progress;
    } catch (error) {
      if (!session?.player && error instanceof ConnectError && error.code === Code.Unauthenticated) return;
      throw error;
    }
  }, [season, enabled, session?.player?.uuid]);
}

export function BattlePass() {
  const catalog = useCatalog();
  const pass = usePass();
  const { session } = useSession();
  const action = useAction();
  const product = catalog.data?.products.find((product) => product.kind === Kind.BATTLE_PASS && product.seasonId === seasonId && availability(product) === "available");
  return <>
    <div className="page-heading"><div><h1>{pass.data?.season?.displayName || "Season 1"} Battle Pass</h1><p>Play to earn seasonal XP and unlock fixed rewards on the free and premium tracks.</p></div>
      {product && !pass.data?.premiumUnlocked && <Link className="button primary" to={productPath(product.id)}>View premium pass <ArrowRight size={16} aria-hidden="true" /></Link>}</div>
    <CatalogStatus />
    <Notice>{action.error || pass.error}</Notice>
    {session?.player ? <p className="checkout-message">{pass.data ? `${pass.data.xp.toLocaleString()} season XP · ${pass.data.premiumUnlocked ? "Premium unlocked" : "Free track"}` : "Your season progress will appear here."}</p>
      : <p className="checkout-message"><Link className="text-link" to="/login" state={{ from: "/store/battle-pass" }}>Sign in</Link> to see your progress and claim rewards.{!pass.loading && !pass.data && !pass.error && " The server requires sign-in to preview this season’s tiers."}</p>}
    {pass.loading && <p role="status">Loading pass rewards…</p>}
    {pass.data && <PassTiers pass={pass.data} claim={session?.player && !action.busy ? (tier, track) => void action.run(async () => {
      await progression.claimBattlePassReward({ seasonId, tier, track });
      pass.reload();
    }) : undefined} />}
  </>;
}

function CheckoutForm({ product, playerUuid, stripeEnabled }: { product: EconomyProduct; playerUuid: string; stripeEnabled: boolean }) {
  const catalog = useCatalog();
  const wallet = useQuery(async (signal) => (await economy.getWallet({}, { signal })).wallet, [playerUuid]);
  const prices = priceOptions(product.price);
  const enabled = prices.filter(({ method }) => method !== "stripe" || stripeEnabled);
  const [selected, setSelected] = useState<PaymentMethod>();
  const method = selected ?? enabled[0]?.method;
  const [code, setCode] = useState<string>();
  const [recipient, setRecipient] = useState("");
  const [result, setResult] = useState("");
  const action = useAction();
  const attempts = useRef(new Map<string, string>());
  const canGift = product.giftable && method !== "stripe" && !product.price?.monthlySubscription;
  const buttonPrice = enabled.find((option) => option.method === method)?.label;

  function checkout() {
    if (method === undefined || !wallet.data) return;
    const creatorCode = code ?? wallet.data.creatorCode;
    const recipientName = canGift ? recipient.trim() : "";
    const intent = JSON.stringify([method, creatorCode.trim().toLowerCase(), recipientName.toLowerCase()]);
    const storageKey = `nexus:purchase-attempt:${playerUuid}:${product.id}:${intent}`;
    function clearAttempt() {
      attempts.current.delete(intent);
      try { sessionStorage.removeItem(storageKey); } catch { /* In-memory retries remain available. */ }
    }
    void action.run(async () => {
      let idempotencyKey = attempts.current.get(intent);
      try {
        const saved = sessionStorage.getItem(storageKey);
        if (saved) {
          const [key, since] = saved.split("/");
          if (key && Date.now() - Number(since) < 2 * 60 * 60 * 1000) idempotencyKey = key;
        }
      } catch { /* In-memory retries remain available. */ }
      if (!idempotencyKey) {
        idempotencyKey = crypto.randomUUID();
        attempts.current.set(intent, idempotencyKey);
        try { sessionStorage.setItem(storageKey, `${idempotencyKey}/${Date.now()}`); } catch { /* In-memory retries remain available. */ }
      }
      const input = await buildCheckout({ product, idempotencyKey, method, creatorCode,
        currentCreatorCode: wallet.data!.creatorCode, recipient: recipientName, playerUuid },
      async (name) => (await auth.resolveMinecraftPlayer({ name })).player?.uuid);
      if (input.referral) await economy.setCreatorCode(input.referral);
      if (input.method === "createEconomyCheckout") {
        const { checkoutUrl } = await economy.createEconomyCheckout(input.request);
        if (!checkoutUrl) throw new Error("Checkout could not start.");
        const target = new URL(checkoutUrl, window.location.origin);
        if (!(finishDemoCheckout && target.origin === window.location.origin) && target.protocol !== "https:") throw new Error("Checkout returned an invalid payment address.");
        if (!finishDemoCheckout) {
          try { sessionStorage.setItem(stripeReturnKey, String(Date.now())); } catch { /* Stripe can return with an explicit status. */ }
        }
        window.location.assign(target.href);
        clearAttempt();
        return;
      }
      if (input.method === "giftProduct") await economy.giftProduct(input.request);
      else {
        try {
          await economy.purchaseProduct(input.request);
        } catch (error) {
          if (error instanceof ConnectError && error.code === Code.FailedPrecondition) catalog.reload();
          throw error;
        }
      }
      clearAttempt();
      setResult(input.method === "giftProduct" ? `Gift sent to ${recipientName}.` : "Purchase complete.");
      wallet.reload();
    });
  }

  if (!enabled.length) return <p className="muted">Checkout is currently unavailable.</p>;
  return <form className="card form-stack purchase-form" onSubmit={(event) => { event.preventDefault(); checkout(); }}>
    <h2>Checkout</h2>
    <Notice>{action.error || wallet.error}</Notice>
    {result ? <p className="checkout-message" role="status">{result} <Link className="text-link" to="/account/purchases">View purchase history</Link></p> : <>
      <label>Payment method<select disabled={action.busy} value={method} onChange={(event) => {
        setSelected(event.target.value === "stripe" ? "stripe" : Number(event.target.value) as PaymentMethod);
      }}>{enabled.map(({ method, label }) => <option key={method} value={method}>{label}</option>)}</select></label>
      <label><span>Creator code <span className="muted">(optional)</span></span><input disabled={action.busy || !wallet.data} value={code ?? wallet.data?.creatorCode ?? ""} onChange={(event) => setCode(event.target.value)} maxLength={64} autoCapitalize="none" spellCheck={false} /></label>
      {canGift && <label><span>Gift to a Minecraft player <span className="muted">(optional)</span></span>
        <input disabled={action.busy} value={recipient} onChange={(event) => setRecipient(event.target.value)} autoCapitalize="none" spellCheck={false} maxLength={16} pattern="[A-Za-z0-9_]{1,16}" />
      </label>}
      {wallet.data && <p className="muted">Balance · {wallet.data.coins.toLocaleString()} coins · {wallet.data.gems.toLocaleString()} gems</p>}
      <p className="muted">By continuing, you agree to the <Link className="text-link" to="/terms">terms of sale</Link>. See the <Link className="text-link" to="/refunds">refund policy</Link>.</p>
      <button className="button primary" disabled={action.busy || !wallet.data || !buttonPrice}>
        {action.busy ? "Preparing checkout…" : method === "stripe" ? `Continue to Stripe · ${buttonPrice}` : `Confirm ${canGift && recipient.trim() ? "gift" : "purchase"} · ${buttonPrice}`}
      </button>
    </>}
  </form>;
}

export function ProductDetail() {
  const { id } = useParams();
  const location = useLocation();
  const catalog = useCatalog();
  const { session } = useSession();
  const product = catalog.data?.products.find((product) => product.id === id);
  const pass = usePass(product?.seasonId || seasonId, product?.kind === Kind.BATTLE_PASS);
  const state = product && availability(product);
  usePageMetadata(product ? {
    title: product.displayName, description: product.description, indexable: state === "available",
  } : undefined);

  if (!product) return <><CatalogStatus />{catalog.data && <Empty title="Product unavailable"><Link className="button" to="/store">Back to the store</Link></Empty>}</>;
  const productName = (id: string) => catalog.data?.products.find((entry) => entry.id === id)?.displayName ?? displayLabel(id);
  const isPass = product.kind === Kind.BATTLE_PASS;
  const passReady = !isPass || !!pass.data?.tiers.length;
  return <>
    <div className={`product-layout${isPass ? " pass-product-layout" : ""}`}>
      <article className="card product-card product-detail">
        <ProductArt product={product} />
        <div className="product-copy">
          <h1>{product.displayName}</h1><p>{product.description}</p><ProductPrices product={product} />
          {product.kind === Kind.COSMETIC && <p className="muted">{[displayLabel(product.slot), rarityLabel(product), "Cosmetic"].filter(Boolean).join(" · ")}</p>}
          {product.kind === Kind.GEM_PACK && <p>Includes {product.packGems.toLocaleString()} gems.</p>}
          {!!product.itemIds.length && <><h2>Included cosmetics</h2><ul className="contents-list">{product.itemIds.map((item) => <li key={item}>{productName(item)}</li>)}</ul></>}
          {product.supporter && <dl className="perk-list">{perks.map(({ label, value }) => <div key={label}><dt>{label}</dt><dd>{value(product.supporter)}</dd></div>)}</dl>}
          {product.requirements?.supporterRankId && <p>Requires {displayLabel(product.requirements.supporterRankId)} rank.</p>}
          {!!product.requirements?.ownedItemIds.length && <p>Requires {product.requirements.ownedItemIds.map(productName).join(", ")}.</p>}
          {product.availableFrom && <p className="muted">Available from {dateLabel(product.availableFrom)} UTC</p>}
          {product.availableUntil && <p className="muted">Available until {dateLabel(product.availableUntil)} UTC</p>}
          {product.price?.monthlySubscription && <p>Renews monthly until canceled. Review the billing terms in Stripe before paying.</p>}
        </div>
      </article>
      {isPass && <section className="pass-product-tiers">
        <div className="page-heading"><h2>Included premium reward track</h2></div>
        <Notice>{pass.error}</Notice>
        {pass.loading && <p role="status">Loading pass rewards…</p>}
        {pass.data && <PassTiers pass={pass.data} />}
        {!pass.loading && !pass.data && !pass.error && <p className="muted">Sign in to preview the available reward tiers.</p>}
      </section>}
      <div>
        {state !== "available" ? <Empty title={state === "upcoming" ? "Coming soon" : "Offer ended"} /> :
          !session?.player ? <div className="card purchase-form"><Link className="button primary" to="/login" state={{ from: location.pathname }}>Sign in to purchase</Link></div> :
          passReady ? <CheckoutForm key={product.id + session.player.uuid} product={product} playerUuid={session.player.uuid} stripeEnabled={!!catalog.data?.checkoutEnabled} /> :
          <Empty title="Pass rewards are unavailable"><p>Checkout will be available once the reward details load.</p></Empty>}
      </div>
    </div>
  </>;
}

export function CheckoutStatus() {
  const [params] = useSearchParams();
  const navigate = useNavigate();
  const action = useAction();
  const status = params.get("status") ?? params.get("checkout") ?? "";
  const key = params.get("key");
  const canceled = status === "cancel" || status === "canceled";
  const completed = status === "success" || status === "complete";
  const demo = status === "demo" && finishDemoCheckout && key;

  function finishDemo(complete: boolean) {
    const finish = finishDemoCheckout;
    if (!key || !finish) return;
    void action.run(async () => {
      const outcome = finish(key, complete);
      navigate(`/store/checkout?status=${outcome}`, { replace: true });
    });
  }

  return <section className="card empty">
    <h1>{demo ? "Demo checkout" : canceled ? "Checkout canceled" : completed ? "Checkout complete" : "Checkout status"}</h1>
    <Notice>{action.error}</Notice>
    <p role="status">{demo ? "Simulate the payment outcome to test the store. This checkout uses demo data." : canceled ? "You can return to the store and start a new checkout." : "Nexus adds your purchase to your account after payment confirmation. Check your purchase history to see its status."}</p>
    <div className="actions">{demo ? <>
      <button className="button primary" disabled={action.busy} onClick={() => finishDemo(true)}>Complete demo payment</button>
      <button className="button" disabled={action.busy} onClick={() => finishDemo(false)}>Cancel checkout</button>
    </> : <><Link className="button primary" to="/account/purchases">Purchase history</Link><Link className="button" to="/store">Back to store</Link></>}</div>
  </section>;
}
