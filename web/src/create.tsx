import { useLanguage } from "./language";
import { useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { ArrowLeft, ArrowRight, Box, Sword } from "lucide-react";
import { playDomain, servers, templates } from "./api";
import { Empty, Notice, visibilityOptions } from "./components";
import { useAction, useQuery } from "./hooks";
import { ServerKind, Visibility } from "./gen/nexus/v1/common_pb";
import { type Template, type TemplateOption } from "./gen/nexus/v1/template_pb";

const limits = { min: -2147483648, max: 2147483647 };
const textLimit = 4096;

function bounds(option: TemplateOption) {
  return option.min === 0 && option.max === 0 ? limits : { min: option.min, max: option.max };
}

function choicesFor(option: TemplateOption) {
  return [...new Set(option.choices.filter((choice) => choice.trim()))];
}

function initialSettings(template: Template) {
  const settings = Object.create(null) as Record<string, string>;
  for (const option of template.options) {
    const value = option.defaultValue;
    const label = option.displayName || option.key;
    if (!option.key.trim() || Object.hasOwn(settings, option.key)) throw new Error(`Invalid option key for ${label}.`);
    const choices = choicesFor(option);
    switch (option.type) {
      case "bool":
        settings[option.key] = String(value.toLowerCase() === "true");
        break;
      case "int": {
        const { min, max } = bounds(option);
        if (max < min) throw new Error(`Invalid range for ${label}.`);
        const parsed = /^[+-]?\d+$/.test(value) ? Number(value) : 0;
        const number = parsed >= limits.min && parsed <= limits.max ? parsed : 0;
        settings[option.key] = String(Math.min(max, Math.max(min, number)));
        break;
      }
      case "string":
        settings[option.key] = value.slice(0, textLimit);
        break;
      case "enum":
        if (!choices.length) throw new Error(`No choices for ${label}.`);
        settings[option.key] = choices.includes(value) ? value : choices[0];
        break;
      case "multi_enum": {
        if (!choices.length || choices.some((choice) => choice.includes(","))) throw new Error(`Invalid choices for ${label}.`);
        const selected = value.split(",").map((choice) => choice.trim());
        settings[option.key] = choices.filter((choice) => selected.includes(choice)).join(",");
        break;
      }
      default:
        throw new Error(`Unsupported option for ${label}.`);
    }
  }
  return settings;
}

function OptionField({ option, value, change }: { option: TemplateOption; value: string; change: (value: string) => void }) {
  const label = option.displayName || option.key;
  const description = option.description && <small>{option.description}</small>;
  const choices = choicesFor(option);
  if (option.type === "multi_enum") {
    const selected = value.split(",").filter(Boolean);
    return <fieldset>
      <legend>{label}</legend>{description}
      <div className="choice-group">{choices.map((choice) =>
        <label className="check-label" key={choice}><input type="checkbox" checked={selected.includes(choice)} onChange={(event) => {
          const next = event.target.checked ? [...selected, choice] : selected.filter((item) => item !== choice);
          change(choices.filter((item) => next.includes(item)).join(","));
        }} />{choice}</label>
      )}</div>
    </fieldset>;
  }
  if (option.type === "bool") {
    return <label className="check-row"><input type="checkbox" checked={value === "true"} onChange={(event) => change(String(event.target.checked))} /><span>{label}{description}</span></label>;
  }
  if (option.type === "enum") {
    return <label>{label}{description}<select value={value} onChange={(event) => change(event.target.value)}>{choices.map((choice) => <option key={choice}>{choice}</option>)}</select></label>;
  }
  if (option.type === "int") {
    return <label>{label}{description}<input type="number" step={1} {...bounds(option)} required value={value} onChange={(event) => change(event.target.value)} /></label>;
  }
  return <label>{label}{description}<input value={value} maxLength={textLimit} onChange={(event) => change(event.target.value)} /></label>;
}

export function CreateServer({ uuid }: { uuid: string }) {
  const { t } = useLanguage();
  const query = useQuery(async (signal) => (await templates.listTemplates({ viewerUuid: uuid, playerCreatableOnly: true }, { signal })).templates, [uuid]);
  const [selection, setSelection] = useState<{ template: Template; defaults: Record<string, string> }>();
  const [selectionError, setSelectionError] = useState("");
  return <>
    <Link className="back-link" to="/servers"><ArrowLeft size={16} /> {t("My servers")}</Link>
    <div className="page-heading"><div><h1>{t("Create a server")}</h1><p>{selection ? t("Name your server and set its rules.") : t("Choose the world or game you want to host.")}</p></div></div>
    <ol className="wizard-steps" aria-label={t("Setup steps")}>
      <li aria-current={selection ? undefined : "step"}><span>1</span> {t("Template")}</li>
      <li aria-current={selection ? "step" : undefined}><span>2</span> {t("Configuration")}</li>
    </ol>
    <Notice>{selectionError || query.error}</Notice>
    {query.loading && <p role="status">{t("Loading templates…")}</p>}
    {!selection && query.data?.length === 0 && <Empty title={t("No templates available on your plan")}><Link className="button" to="/plans">{t("View plans")}</Link></Empty>}
    {selection ? <Configure key={selection.template.id} {...selection} uuid={uuid} changeTemplate={() => setSelection(undefined)} /> :
      <div className="card-grid">{query.data?.map((template) => {
        const Icon = template.kind === ServerKind.PERSISTENT ? Box : Sword;
        return <button className="card template-card" key={template.id} onClick={() => {
          try {
            setSelection({ template, defaults: initialSettings(template) });
            setSelectionError("");
          } catch (error) {
            setSelectionError(error instanceof Error ? error.message : t("The template is invalid."));
          }
        }}><span className="server-icon"><Icon size={22} /></span><strong>{template.displayName}</strong>
          <span className="muted">{template.description}</span>
          <span className="template-footer">{template.defaultMaxPlayers} {t("player slots")} <ArrowRight size={18} /></span>
        </button>;
      })}</div>}
  </>;
}

function Configure({ template, defaults, uuid, changeTemplate }: {
  template: Template; defaults: Record<string, string>; uuid: string; changeTemplate: () => void;
}) {
  const { t } = useLanguage();
  const navigate = useNavigate();
  const action = useAction();
  const [settings, setSettings] = useState(defaults);
  const [name, setName] = useState("");
  const [slug, setSlug] = useState("");
  const [description, setDescription] = useState("");
  const [region, setRegion] = useState("");
  const [visibility, setVisibility] = useState<Visibility>(Visibility.PRIVATE);
  return <form className="card form-stack form-card" onSubmit={(event) => {
    event.preventDefault();
    void action.run(async () => {
      if (!name.trim()) throw new Error(t("Enter a server name."));
      const answers = { ...settings };
      for (const option of template.options) {
        if (option.type === "int") {
          const number = Number(answers[option.key]);
          const { min, max } = bounds(option);
          if (!Number.isInteger(number) || number < min || number > max) {
            throw new Error(`Enter a whole number for ${option.displayName || option.key}.`);
          }
          answers[option.key] = String(number);
        }
      }
      const { server } = await servers.createServer({
        actorUuid: uuid, templateId: template.id, displayName: name.trim(), description, slug, visibility, region: region.trim(), settings: answers,
      });
      if (!server?.id) throw new Error(t("The server could not be created."));
      navigate(`/servers/${encodeURIComponent(server.id)}`);
    });
  }}>
    <div className="split-header"><div><h2>{template.displayName}</h2><p className="muted">{template.description}</p></div><button type="button" className="button" onClick={changeTemplate} disabled={action.busy}>{t("Change template")}</button></div>
    <div className="field-grid">
      <label>{t("Server name")}<input name="name" autoComplete="off" required maxLength={128} value={name} onChange={(event) => setName(event.target.value)} /></label>
      <label>{t("Visibility")}<select value={visibility} onChange={(event) => setVisibility(Number(event.target.value) as Visibility)}>{visibilityOptions.map(([id, label]) => <option key={id} value={id}>{t(label)}</option>)}</select></label>
      <label>{t("Server slug")} <small>{t("Optional · followed by .")}{playDomain}</small><input name="slug" autoComplete="off" pattern="[a-z0-9](?:[a-z0-9\-]*[a-z0-9])?" maxLength={63} value={slug} onChange={(event) => setSlug(event.target.value.toLowerCase())} /></label>
      <label>{t("Preferred region")} <small>{t("Optional")}</small><input name="region" autoComplete="off" maxLength={63} value={region} onChange={(event) => setRegion(event.target.value)} /></label>
    </div>
    <label>{t("Description")} <small>{t("Optional")}</small><textarea rows={3} value={description} maxLength={textLimit} onChange={(event) => setDescription(event.target.value)} /></label>
    {template.options.length > 0 && <section className="form-stack rule-fields"><h3>{t("Template options")}</h3>{template.options.map((option) =>
      <OptionField key={option.key} option={option} value={settings[option.key]} change={(value) => setSettings({ ...settings, [option.key]: value })} />
    )}</section>}
    <Notice>{action.error}</Notice>
    <div className="actions"><button className="button primary" disabled={action.busy}>{action.busy ? t("Creating…") : t("Create server")} <ArrowRight size={16} /></button></div>
  </form>;
}
