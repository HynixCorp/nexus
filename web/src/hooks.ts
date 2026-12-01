import { useEffect, useReducer, useRef, useState, type DependencyList } from "react";
import { Code, ConnectError } from "@connectrpc/connect";

export function errorText(error: unknown): string {
  if (error instanceof ConnectError) {
    if (error.code === Code.Unauthenticated) return error.rawMessage || "Please sign in again.";
    if (error.code === Code.Unavailable) return error.rawMessage || "Nexus is temporarily unavailable.";
    return error.rawMessage || "Something went wrong. Try again.";
  }
  return error instanceof Error ? error.message : "Something went wrong. Try again.";
}

export function useQuery<T>(load: (signal: AbortSignal) => Promise<T>, keys: DependencyList, pollMs = 0) {
  const [version, reload] = useReducer((value: number) => value + 1, 0);
  const id = JSON.stringify(keys);
  const [result, setResult] = useState<{ id: string; data?: T; error?: string }>();
  const loadRef = useRef(load);
  loadRef.current = load;

  useEffect(() => {
    const controller = new AbortController();
    let timeout: ReturnType<typeof setTimeout>;
    async function run() {
      try {
        const data = await loadRef.current(controller.signal);
        if (!controller.signal.aborted) setResult({ id, data });
      } catch (error) {
        if (!controller.signal.aborted) setResult((prev) => ({ id, data: prev?.id === id ? prev.data : undefined, error: errorText(error) }));
      } finally {
        if (pollMs && !controller.signal.aborted) timeout = setTimeout(run, pollMs);
      }
    }
    void run();
    return () => { controller.abort(); clearTimeout(timeout); };
  }, [id, version, pollMs]);

  const state = result?.id === id ? result : undefined;
  return { ...state, loading: !state, reload };
}

export function useAction() {
  const active = useRef(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  async function run(task: () => Promise<void>) {
    if (active.current) return;
    active.current = true;
    setBusy(true);
    setError("");
    try {
      await task();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      active.current = false;
      setBusy(false);
    }
  }
  return { busy, error, run };
}
