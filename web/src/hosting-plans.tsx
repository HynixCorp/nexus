import { Link } from "react-router-dom";
import { useLanguage } from "./language";

const standardFeatures = [
  ["Plugin slots", "0", "3", "8"],
  ["Manual restore points", "1", "5", "15"],
  ["World ZIP upload", "—", "128 MiB", "512 MiB"],
  ["Live console", "—", "Included", "Included"],
];

export function HostingPlanComparison() {
  const { t } = useLanguage();
  return <section className="card form-stack form-card">
    <h2>{t("World tools by plan")}</h2>
    <div className="table-wrap"><table>
      <thead><tr>{["Per world", "Free", "Plus", "Pro"].map((value) => <th scope="col" key={value}>{t(value)}</th>)}</tr></thead>
      <tbody>{standardFeatures.map(([feature, ...limits]) =>
        <tr key={feature}><th scope="row">{t(feature)}</th>{limits.map((limit, index) => <td key={index}>{t(limit)}</td>)}</tr>,
      )}</tbody>
    </table></div>
    <p className="muted"><Link to="/store/ranks">{t("Supporter ranks")}</Link> {t("add to these limits while active.")}</p>
    <ul>
      <li>{t("Lantern adds 1 plugin slot, 1 restore point and 64 MiB of upload capacity.")}</li>
      <li>{t("Beacon adds 2 plugin slots, 3 restore points, 128 MiB of upload capacity and console access.")}</li>
    </ul>
  </section>;
}
