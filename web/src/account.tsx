import { currentLanguage } from "./i18n";
import { useLanguage } from "./language";
import { useState } from "react";
import { Link, NavLink } from "react-router-dom";
import { Gem, UserRound } from "lucide-react";
import { economy, preferences } from "./api";
import { Empty, Notice } from "./components";
import { EconomyCurrency } from "./gen/nexus/v1/economy_pb";
import { useAction, useQuery } from "./hooks";
import { useSession } from "./session";
import { dateLabel, displayLabel, equipRequest, formatMoney, virtualPrice } from "./store-model";

export function AccountNav() {
  const { t } = useLanguage();
  const links = [["/account", "Wallet"], ["/account/inventory", "Inventory"], ["/account/purchases", "Purchase history"], ["/servers", "My servers"], ["/plans", "Hosting plans"]];
  return <nav className="subnav" aria-label={t("Account navigation")}>
    {links.map(([path, label]) => <NavLink key={path} to={path} end={path !== "/servers"}>{t(label)}</NavLink>)}
  </nav>;
}

export function Wallet({ uuid }: { uuid: string }) {
  const { t } = useLanguage();
  const { session } = useSession();
  const query = useQuery(async (signal) => {
    const [wallet, entitlements] = await Promise.all([
      economy.getWallet({}, { signal }), economy.getEntitlements({}, { signal }),
    ]);
    return { wallet: wallet.wallet, entitlements: entitlements.entitlements };
  }, [uuid]);
  const { wallet, entitlements } = query.data ?? {};
  return <>
    <div className="page-heading"><div><h1>{t("Wallet")}</h1><p>{t("Manage your Nexus balance and see your active perks.")}</p></div>
      <Link className="button" to={`/players/${encodeURIComponent(uuid)}`}><UserRound size={17} aria-hidden="true" /> {t("Player profile")} · {session?.player?.name}</Link></div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">{t("Loading wallet…")}</p>}
    {wallet && <dl className="card-grid stat-grid">
      <div className="card stat"><dt>{t("Coins")}</dt><dd>{wallet.coins.toLocaleString(currentLanguage())}</dd></div>
      <div className="card stat"><dt>{t("Gems")}</dt><dd>{wallet.gems.toLocaleString(currentLanguage())}</dd></div>
      <div className="card stat"><dt>{t("Supporter rank")}</dt><dd>{entitlements?.supporter?.displayName || t("Free")}</dd></div>
    </dl>}
    {!!wallet?.creatorCode && <p className="muted">{t("Creator code ·")} {wallet.creatorCode}</p>}
    {!!entitlements?.premiumSeasonIds.length && <p className="muted">{t("Premium Battle Pass ·")} {entitlements.premiumSeasonIds.map(displayLabel).join(", ")}</p>}
    <div className="actions feature-section"><Link className="button primary" to="/store/gems"><Gem size={17} aria-hidden="true" /> {t("Get gems")}</Link>
      <Link className="button" to="/store/ranks">{t("Compare ranks")}</Link></div>
    <SavedPreferences uuid={uuid} />
  </>;
}

function SavedPreferences({ uuid }: { uuid: string }) {
  const { t } = useLanguage();
  const query = useQuery((signal) => preferences.listPreferenceNamespaces({}, { signal }), [uuid]);
  const action = useAction();
  const [selection, select] = useState("");
  return <section className="feature-section" aria-labelledby="saved-preferences">
    <h2 id="saved-preferences">{t("Saved preferences")}</h2>
    <Notice>{query.error || action.error}</Notice>
    {query.loading && <p role="status">{t("Loading preferences…")}</p>}
    {query.data?.namespaces.length === 0 && <p className="muted">{t("No saved preferences.")}</p>}
    {!!query.data?.namespaces.length && <div className="card table-wrap">
      <table><tbody>{query.data.namespaces.map(({ namespace, version }) =>
        <tr key={namespace}>
          <th scope="row">{namespace}</th>
          <td><div className="actions">
            {selection === namespace ? <>
              <button className="button" disabled={action.busy} onClick={() => void action.run(async () => {
                try {
                  await preferences.clearPreferenceNamespace({ namespace, expectedVersion: version });
                  select("");
                } finally {
                  query.reload();
                }
              })}>{t("Confirm clear")}</button>
              <button className="button" disabled={action.busy} onClick={() => select("")}>{t("Cancel")}</button>
            </> : <button className="button" disabled={action.busy} onClick={() => select(namespace)}
              aria-label={t("Clear {namespace}", { namespace })}>{t("Clear")}</button>}
          </div></td>
        </tr>
      )}</tbody></table>
    </div>}
  </section>;
}

export function Inventory({ uuid }: { uuid: string }) {
  const { t } = useLanguage();
  const query = useQuery(async (signal) => {
    const [inventory, loadout, catalog] = await Promise.all([
      economy.getInventory({}, { signal }), economy.getLoadout({}, { signal }),
      economy.listCatalog({ includeUnavailable: true }, { signal }),
    ]);
    if (!loadout.loadout) throw new Error(t("Nexus did not return a cosmetic loadout."));
    return { items: inventory.items, equipped: loadout.loadout.equipped, products: catalog.products };
  }, [uuid]);
  const action = useAction();
  const [updated, setUpdated] = useState<Record<string, string>>();
  const [message, setMessage] = useState("");
  const equipped = updated ?? query.data?.equipped ?? {};
  return <>
    <div className="page-heading"><div><h1>{t("Inventory")}</h1><p>{t("Choose one cosmetic per slot. Equipping another item in that slot replaces your current choice.")}</p></div></div>
    <Notice>{query.error || action.error}</Notice>
    {query.loading && <p role="status">{t("Loading inventory…")}</p>}
    <p className="sr-only" role="status">{message}</p>
    {query.data?.items.length === 0 && <Empty title={t("Your inventory is empty")}><Link className="button" to="/store/cosmetics">{t("Browse cosmetics")}</Link></Empty>}
    {!!query.data?.items.length && <div className="card-grid">
      {query.data.items.map((item) => {
        const name = query.data?.products.find(({ id }) => id === item.itemId)?.displayName || displayLabel(item.itemId);
        const command = equipRequest(item, equipped);
        const active = command.method === "unequipItem";
        return <article className="card feature inventory-card" key={item.itemId}>
          <div className="actions"><span className="pill">{displayLabel(item.slot)}</span>{active && <span className="pill active-pill">{t("Equipped")}</span>}</div>
          <h2>{name}</h2>
          <button className="button" aria-label={`${active ? t("Unequip") : t("Equip")} ${name}`} disabled={action.busy}
            onClick={() => void action.run(async () => {
              const response = command.method === "unequipItem" ? await economy.unequipItem(command.input) : await economy.equipItem(command.input);
              if (!response.loadout) throw new Error(t("Nexus did not return the updated loadout."));
              setUpdated(response.loadout.equipped);
              setMessage(t(active ? "Unequipped {name}." : "Equipped {name}.", { name }));
            })}>{active ? t("Unequip") : t("Equip")}</button>
        </article>;
      })}
    </div>}
  </>;
}

export function PurchaseHistory({ uuid }: { uuid: string }) {
  const { t } = useLanguage();
  const [pages, setPages] = useState([""]);
  const token = pages[pages.length - 1];
  const catalog = useQuery((signal) => economy.listCatalog({ includeUnavailable: true }, { signal }), []);
  const query = useQuery((signal) => economy.listEconomyPurchases({ pageSize: 20, pageToken: token }, { signal }), [uuid, token], token ? 0 : 10_000);
  return <>
    <div className="page-heading"><div><h1>{t("Purchase history")}</h1><p>{t("Review payments, gifts and refunds on your Nexus account.")}</p></div>
      <button className="button" onClick={query.reload}>{t("Refresh purchases")}</button></div>
    <Notice>{query.error}</Notice>
    {query.loading && <p role="status">{t("Loading purchases…")}</p>}
    {query.data?.purchases.length === 0 && <Empty title={t("No purchases found")}><Link className="button" to="/store">{t("Browse the store")}</Link></Empty>}
    {!!query.data?.purchases.length && <div className="card table-wrap" tabIndex={0} role="region" aria-label={t("Purchase history")}>
      <table><thead><tr><th scope="col">{t("Product")}</th><th scope="col">{t("Date (UTC)")}</th><th scope="col">{t("Status")}</th><th scope="col">{t("Payment")}</th></tr></thead>
        <tbody>{query.data.purchases.map((purchase) => {
          const name = catalog.data?.products.find(({ id }) => id === purchase.productId)?.displayName || displayLabel(purchase.productId);
          const money = purchase.realMoney;
          const status = purchase.reversed ? t("Reversed") : purchase.refundedMinor > 0n ? t("Partially refunded") : t("Completed");
          return <tr key={purchase.id}>
            <th scope="row">{name}<small className="muted detail-line">{t("Order")} {purchase.id}</small>{purchase.recipientUuid && purchase.recipientUuid !== uuid && <small className="success detail-line">{t("Gift sent")}</small>}</th>
            <td>{dateLabel(purchase.purchasedAt)}</td><td>{status}{money && purchase.refundedMinor > 0n && <small className="detail-line">{formatMoney({ currency: money.currency, amountMinor: purchase.refundedMinor })} {t("refunded")}</small>}</td>
            <td>{money ? formatMoney(money) : purchase.currency === EconomyCurrency.UNSPECIFIED ? "—" : virtualPrice(purchase.amount, purchase.currency)}</td>
          </tr>;
        })}</tbody>
      </table>
    </div>}
    <div className="actions more">
      {pages.length > 1 && <button className="button" onClick={() => setPages(pages.slice(0, -1))}>{t("Previous page")}</button>}
      {!!query.data?.nextPageToken && !pages.includes(query.data.nextPageToken) && <button className="button" onClick={() => setPages([...pages, query.data!.nextPageToken])}>{t("Next page")}</button>}
    </div>
  </>;
}
