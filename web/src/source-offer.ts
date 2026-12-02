const upstream = "https://github.com/HynixCorp/nexus";

export function sourceOfferHref(configured: string | undefined, dev: boolean): string {
  if (configured?.trim()) {
    try {
      const url = new URL(configured.trim());
      if ((url.protocol === "https:" || url.protocol === "http:") && !url.username && !url.password) return url.href;
    } catch { /* Use the deployment's source offer. */ }
  }
  return dev ? upstream : "/source";
}
