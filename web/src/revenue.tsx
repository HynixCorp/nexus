import { currentLanguage } from "./i18n";
import { useLanguage } from "./language";
import { useState } from "react";
import { timestampFromDate } from "@bufbuild/protobuf/wkt";
import { economy, growth, mockMode } from "./api";
import { Empty, Notice } from "./components";
import { type GrowthRevenueDay } from "./gen/nexus/v1/growth_pb";
import { useQuery } from "./hooks";
import { displayLabel, formatMoney } from "./store-model";

const dayMs = 86_400_000;
const amounts = (currency: string, amountMinor: bigint) => formatMoney({ currency, amountMinor });

function revenueTotals(rows: GrowthRevenueDay[]) {
  const groups = new Map<string, { day: string; currency: string; gross: bigint; refunded: bigint }>();
  for (const row of rows) {
    const key = `${row.currency}/${row.day}`;
    const group = groups.get(key) ?? { day: row.day, currency: row.currency, gross: 0n, refunded: 0n };
    group.gross += row.grossMinor;
    group.refunded += row.refundedMinor;
    groups.set(key, group);
  }
  return [...groups.values()].sort((a, b) => a.currency.localeCompare(b.currency) || a.day.localeCompare(b.day));
}

function productTotals(rows: GrowthRevenueDay[]) {
  const groups = new Map<string, { productId: string; currency: string; purchases: bigint; gross: bigint; refunded: bigint }>();
  for (const row of rows) {
    const key = `${row.currency}/${row.productId}`;
    const group = groups.get(key) ?? { productId: row.productId, currency: row.currency, purchases: 0n, gross: 0n, refunded: 0n };
    group.purchases += row.purchaseCount;
    group.gross += row.grossMinor;
    group.refunded += row.refundedMinor;
    groups.set(key, group);
  }
  return [...groups.values()].sort((a, b) => a.currency.localeCompare(b.currency)
    || (a.gross === b.gross ? a.productId.localeCompare(b.productId) : a.gross > b.gross ? -1 : 1));
}

function DailyRevenue({ rows }: { rows: GrowthRevenueDay[] }) {
  const { t } = useLanguage();
  const days = revenueTotals(rows);
  const maxByCurrency = new Map<string, bigint>();
  for (const { gross, currency } of days) if (gross > (maxByCurrency.get(currency) ?? 0n)) maxByCurrency.set(currency, gross);
  return <div className="card table-wrap" tabIndex={0} role="region" aria-label={t("Daily revenue")}>
    <table>
      <caption className="sr-only">{t("Daily revenue, with gross bars scaled independently for each currency")}</caption>
      <thead><tr><th scope="col">{t("Date (UTC)")}</th><th scope="col">{t("Gross")}</th><th scope="col">{t("Refunded")}</th><th scope="col">{t("Net")}</th></tr></thead>
      <tbody>{days.map(({ day, currency, gross, refunded }) => {
        const max = maxByCurrency.get(currency);
        return <tr key={`${day}/${currency}`}><th scope="row">{day}</th>
          <td>{amounts(currency, gross)}<div className="revenue-bar" aria-hidden="true"><div style={{ width: `${max ? Number(gross * 100n / max) : 0}%` }} /></div></td>
          <td>{amounts(currency, refunded)}</td><td>{amounts(currency, gross - refunded)}</td></tr>;
      })}</tbody>
    </table>
  </div>;
}

const demoFunnel = { visits: 12840n, signIns: 3482n, activeSubscriptions: 137n, chargebacks: 2n };

export function Revenue() {
  const { t } = useLanguage();
  const [days, setDays] = useState(7);
  const end = Math.floor(Date.now() / dayMs) * dayMs + dayMs;
  const from = new Date(end - days * dayMs);
  const until = new Date(end);
  const fromDay = from.toISOString().slice(0, 10);
  const untilDay = until.toISOString().slice(0, 10);
  const analytics = useQuery((signal) => growth.getGrowthAnalytics({ fromDay, untilDay }, { signal }), [fromDay, untilDay]);
  const payouts = useQuery((signal) => economy.getCreatorPayouts({ from: timestampFromDate(from), until: timestampFromDate(until) }, { signal }), [fromDay, untilDay]);
  const catalog = useQuery((signal) => economy.listCatalog({ includeUnavailable: true }, { signal }), []);
  const rows = analytics.data?.revenue ?? [];
  const sales = productTotals(rows);
  const checkouts = analytics.data?.days.reduce((sum, day) => sum + day.checkoutPlayers, 0n);
  const purchases = analytics.data && sales.reduce((sum, product) => sum + product.purchases, 0n);
  const creatorRows = [...(payouts.data?.payouts ?? [])].sort((a, b) => a.currency.localeCompare(b.currency)
    || (a.grossMinor === b.grossMinor ? a.creatorCode.localeCompare(b.creatorCode) : a.grossMinor > b.grossMinor ? -1 : 1));
  const refundRows = rows.filter((row) => row.refundedMinor > 0n);
  const productName = (id: string) => catalog.data?.products.find((product) => product.id === id)?.displayName ?? displayLabel(id);
  const stats = [
    ["Visits", mockMode ? demoFunnel.visits * BigInt(days) / 7n : undefined],
    ["Sign-ins", mockMode ? demoFunnel.signIns * BigInt(days) / 7n : undefined],
    ["Checkout players", checkouts],
    ["Purchases", purchases],
  ] as const;
  return <>
    <div className="page-heading"><div><h1>{t("Revenue")}</h1><p>{t("Store performance from")} {fromDay} {t("through")} {new Date(end - dayMs).toISOString().slice(0, 10)} {t("UTC.")}</p></div>
      <label className="filter-label">{t("Date range")}<select value={days} onChange={(event) => setDays(Number(event.target.value))}>
        <option value={7}>{t("Last 7 days")}</option><option value={30}>{t("Last 30 days")}</option><option value={90}>{t("Last 90 days")}</option>
      </select></label>
    </div>
    {mockMode && <p className="checkout-message">{t("Demo reports use sample transactions.")}</p>}
    <Notice>{analytics.error && <>{analytics.error} <button className="text-link" onClick={analytics.reload}>{t("Retry analytics")}</button></>}</Notice>
    {analytics.loading && <p role="status">{t("Loading analytics…")}</p>}
    <section>
      <div className="page-heading"><div><h2>{t("Conversion funnel")}</h2><p>{t("Checkout counts use daily unique players. Purchases count transactions.")}</p></div></div>
      <dl className="revenue-steps stat-grid">{stats.map(([label, count]) => <div className="card stat" key={label}><dt>{t(label)}</dt><dd>{count?.toLocaleString(currentLanguage()) ?? "—"}</dd></div>)}</dl>
      {!mockMode && <p className="muted">{t("Visit and sign-in counts are unavailable.")}</p>}
    </section>
    <section className="feature-section">
      <div className="page-heading"><h2>{t("Active subscriptions")}</h2></div>
      <div className="card stat"><p>{mockMode ? `${demoFunnel.activeSubscriptions} active subscriptions` : t("Subscription totals are unavailable.")}</p></div>
    </section>
    <section className="feature-section">
      <div className="page-heading"><h2>{t("Revenue by day")}</h2></div>
      {rows.length > 0 ? <DailyRevenue rows={rows} /> : analytics.data && <Empty title={t("No revenue in this period")} />}
    </section>
    {!!sales.length && <section className="feature-section">
      <div className="page-heading"><h2>{t("Revenue by product")}</h2></div>
      <div className="card table-wrap" tabIndex={0} role="region" aria-label={t("Revenue by product")}><table>
        <thead><tr><th scope="col">{t("Product")}</th><th scope="col">{t("Purchases")}</th><th scope="col">{t("Gross")}</th><th scope="col">{t("Refunded")}</th><th scope="col">{t("Net")}</th></tr></thead>
        <tbody>{sales.map((row) => <tr key={`${row.productId}/${row.currency}`}><th scope="row">{productName(row.productId)}</th><td>{row.purchases.toLocaleString(currentLanguage())}</td>
          <td>{amounts(row.currency, row.gross)}</td><td>{amounts(row.currency, row.refunded)}</td><td>{amounts(row.currency, row.gross - row.refunded)}</td></tr>)}</tbody>
      </table></div>
    </section>}
    <section className="feature-section">
      <div className="page-heading"><div><h2>{t("Creator attribution and payouts")}</h2><p>{t("Creator codes ranked by attributed gross sales within each currency.")}</p></div></div>
      <Notice>{payouts.error && <>{payouts.error} <button className="text-link" onClick={payouts.reload}>{t("Retry payouts")}</button></>}</Notice>
      {payouts.loading && <p role="status">{t("Loading creator payouts…")}</p>}
      {payouts.data && !creatorRows.length && <Empty title={t("No creator activity in this period")} />}
      {!!creatorRows.length && <div className="card table-wrap" tabIndex={0} role="region" aria-label={t("Creator payout report")}><table>
        <thead><tr><th scope="col">{t("Creator code")}</th><th scope="col">{t("Attributed gross")}</th><th scope="col">{t("Refunded")}</th><th scope="col">{t("Payout")}</th></tr></thead>
        <tbody>{creatorRows.map((row) => <tr key={`${row.creatorCode}/${row.currency}`}><th scope="row">{row.creatorCode}</th><td>{amounts(row.currency, row.grossMinor)}</td>
          <td>{amounts(row.currency, row.refundedMinor)}</td><td>{amounts(row.currency, row.payoutMinor)}</td></tr>)}</tbody>
      </table></div>}
    </section>
    <section className="feature-section">
      <div className="page-heading"><h2>{t("Refunds and chargebacks")}</h2></div>
      <p className="muted">{mockMode ? `${demoFunnel.chargebacks} chargebacks in the demo ledger.` : t("Separate chargeback counts are unavailable.")}</p>
      {analytics.data && (refundRows.length ? <div className="card table-wrap feature-section"><table>
        <thead><tr><th scope="col">{t("Product")}</th><th scope="col">{t("Day (UTC)")}</th><th scope="col">{t("Refunded")}</th></tr></thead>
        <tbody>{refundRows.map((row) => <tr key={`${row.day}/${row.productId}/${row.currency}`}><th scope="row">{productName(row.productId)}</th>
          <td>{row.day}</td><td>{amounts(row.currency, row.refundedMinor)}</td></tr>)}</tbody>
      </table></div> : <p className="muted">{t("No refunds were reported in this period.")}</p>)}
    </section>
  </>;
}
