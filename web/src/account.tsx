import { useState } from "react";
import { Link, NavLink } from "react-router-dom";
import { Gem, UserRound } from "lucide-react";
import { economy } from "./api";
import { Empty, Notice } from "./components";
import { EconomyCurrency } from "./gen/nexus/v1/economy_pb";
import { useAction, useQuery } from "./hooks";
import { useSession } from "./session";
import { dateLabel, displayLabel, equipRequest, formatMoney, virtualPrice } from "./store-model";

export function AccountNav() {
  const links = [["/account", "Wallet"], ["/account/inventory", "Inventory"], ["/account/purchases", "Purchase history"], ["/servers", "My servers"], ["/plans", "Hosting plans"]];
  return <nav className="subnav" aria-label="Account navigation">
    {links.map(([path, label]) => <NavLink key={path} to={path} end={path !== "/servers"}>{label}</NavLink>)}
  </nav>;
}

export function Wallet({ uuid }: { uuid: string }) {
  const { session } = useSession();
  const query = useQuery(async (signal) => {
    const [wallet, entitlements] = await Promise.all([
      economy.getWallet({}, { signal }), economy.getEntitlements({}, { signal }),
    ]);
    return { wallet: wallet.wallet, entitlements: entitlements.entitlements };
  }, [uuid]);
  const { wallet, entitlements } = query.data ?? {};
  return <>
    <div className="page-heading"><div><h1>Wallet</h1><p>Manage your Nexus balance and see your active perks.</p></div>
      <Link className="button" to={`/players/${encodeURIComponent(uuid)}`}><UserRound size={17} aria-hidden="true" /> {session?.player?.name}’s profile</Link></div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">Loading wallet…</p>}
    {wallet && <dl className="card-grid stat-grid">
      <div className="card stat"><dt>Coins</dt><dd>{wallet.coins.toLocaleString()}</dd></div>
      <div className="card stat"><dt>Gems</dt><dd>{wallet.gems.toLocaleString()}</dd></div>
      <div className="card stat"><dt>Supporter rank</dt><dd>{entitlements?.supporter?.displayName || "Free"}</dd></div>
    </dl>}
    {!!wallet?.creatorCode && <p className="muted">Creator code · {wallet.creatorCode}</p>}
    {!!entitlements?.premiumSeasonIds.length && <p className="muted">Premium Battle Pass · {entitlements.premiumSeasonIds.map(displayLabel).join(", ")}</p>}
    <div className="actions feature-section"><Link className="button primary" to="/store/gems"><Gem size={17} aria-hidden="true" /> Get gems</Link>
      <Link className="button" to="/store/ranks">Compare ranks</Link></div>
  </>;
}

export function Inventory({ uuid }: { uuid: string }) {
  const query = useQuery(async (signal) => {
    const [inventory, loadout, catalog] = await Promise.all([
      economy.getInventory({}, { signal }), economy.getLoadout({}, { signal }),
      economy.listCatalog({ includeUnavailable: true }, { signal }),
    ]);
    if (!loadout.loadout) throw new Error("Nexus did not return a cosmetic loadout.");
    return { items: inventory.items, equipped: loadout.loadout.equipped, products: catalog.products };
  }, [uuid]);
  const action = useAction();
  const [updated, setUpdated] = useState<Record<string, string>>();
  const [message, setMessage] = useState("");
  const equipped = updated ?? query.data?.equipped ?? {};
  return <>
    <div className="page-heading"><div><h1>Inventory</h1><p>Choose one cosmetic per slot. Equipping another item in that slot replaces your current choice.</p></div></div>
    <Notice>{query.error || action.error}</Notice>
    {query.loading && <p role="status">Loading inventory…</p>}
    <p className="sr-only" role="status">{message}</p>
    {query.data?.items.length === 0 && <Empty title="Your inventory is empty"><Link className="button" to="/store/cosmetics">Browse cosmetics</Link></Empty>}
    {!!query.data?.items.length && <div className="card-grid">
      {query.data.items.map((item) => {
        const name = query.data?.products.find(({ id }) => id === item.itemId)?.displayName || displayLabel(item.itemId);
        const command = equipRequest(item, equipped);
        const active = command.method === "unequipItem";
        return <article className="card feature inventory-card" key={item.itemId}>
          <div className="actions"><span className="pill">{displayLabel(item.slot)}</span>{active && <span className="pill active-pill">Equipped</span>}</div>
          <h2>{name}</h2>
          <button className="button" aria-label={`${active ? "Unequip" : "Equip"} ${name}`} disabled={action.busy}
            onClick={() => void action.run(async () => {
              const response = command.method === "unequipItem" ? await economy.unequipItem(command.input) : await economy.equipItem(command.input);
              if (!response.loadout) throw new Error("Nexus did not return the updated loadout.");
              setUpdated(response.loadout.equipped);
              setMessage(`${name} ${active ? "unequipped" : "equipped"}.`);
            })}>{active ? "Unequip" : "Equip"}</button>
        </article>;
      })}
    </div>}
  </>;
}

export function PurchaseHistory({ uuid }: { uuid: string }) {
  const [pages, setPages] = useState([""]);
  const token = pages[pages.length - 1];
  const catalog = useQuery((signal) => economy.listCatalog({ includeUnavailable: true }, { signal }), []);
  const query = useQuery((signal) => economy.listEconomyPurchases({ pageSize: 20, pageToken: token }, { signal }), [uuid, token], token ? 0 : 10_000);
  return <>
    <div className="page-heading"><div><h1>Purchase history</h1><p>Review payments, gifts and refunds on your Nexus account.</p></div>
      <button className="button" onClick={query.reload}>Refresh purchases</button></div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">Loading purchases…</p>}
    {query.data?.purchases.length === 0 && <Empty title="No purchases found"><Link className="button" to="/store">Browse the store</Link></Empty>}
    {!!query.data?.purchases.length && <div className="card table-wrap" tabIndex={0} role="region" aria-label="Purchase history">
      <table><thead><tr><th scope="col">Product</th><th scope="col">Date (UTC)</th><th scope="col">Status</th><th scope="col">Payment</th></tr></thead>
        <tbody>{query.data.purchases.map((purchase) => {
          const name = catalog.data?.products.find(({ id }) => id === purchase.productId)?.displayName || displayLabel(purchase.productId);
          const money = purchase.realMoney;
          const status = purchase.reversed ? "Reversed" : purchase.refundedMinor > 0n ? "Partially refunded" : "Completed";
          return <tr key={purchase.id}>
            <th scope="row">{name}<small className="muted detail-line">Order {purchase.id}</small>{purchase.recipientUuid && purchase.recipientUuid !== uuid && <small className="success detail-line">Gift sent</small>}</th>
            <td>{dateLabel(purchase.purchasedAt)}</td><td>{status}{money && purchase.refundedMinor > 0n && <small className="detail-line">{formatMoney({ currency: money.currency, amountMinor: purchase.refundedMinor })} refunded</small>}</td>
            <td>{money ? formatMoney(money) : purchase.currency === EconomyCurrency.UNSPECIFIED ? "—" : virtualPrice(purchase.amount, purchase.currency)}</td>
          </tr>;
        })}</tbody>
      </table>
    </div>}
    <div className="actions more">
      {pages.length > 1 && <button className="button" onClick={() => setPages(pages.slice(0, -1))}>Previous page</button>}
      {!!query.data?.nextPageToken && !pages.includes(query.data.nextPageToken) && <button className="button" onClick={() => setPages([...pages, query.data!.nextPageToken])}>Next page</button>}
    </div>
  </>;
}
