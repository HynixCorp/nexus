import { useEffect, useState } from "react";
import { createRoot, hydrateRoot } from "react-dom/client";
import { BrowserRouter } from "react-router-dom";
import { App } from "./main";
import { SessionProvider } from "./session";
import { setLanguage } from "./i18n";
import { pathLanguage, prefixes, supportedLanguage } from "./locale-selection";

function base() {
  const locale = pathLanguage(location.pathname);
  return locale ? "/" + prefixes[locale] : "/";
}

function Client() {
  const [basename, setBasename] = useState(base);
  useEffect(() => {
    const update = () => setBasename(base());
    window.addEventListener("popstate", update);
    // The language switcher may have resolved a legacy ?lang= link on mount.
    update();
    return () => window.removeEventListener("popstate", update);
  }, []);
  return <BrowserRouter basename={basename} useTransitions={false}><SessionProvider><App /></SessionProvider></BrowserRouter>;
}

const root = document.getElementById("root")!;
const locale = supportedLanguage(document.documentElement.lang);
const rendered = root.dataset.path;
const path = location.pathname.replace(/\/+$/, "") || "/";
const shell = root.dataset.dynamic;
const matches = rendered === path || (shell && path.slice(0, path.lastIndexOf("/")) === shell);
if (matches) {
  if (locale) setLanguage(locale);
  hydrateRoot(root, <Client />);
} else {
  createRoot(root).render(<Client />);
}
