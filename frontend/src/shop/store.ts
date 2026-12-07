import { useState } from "react";
import { STORES, type Store } from "./stores";

/** The first demo dark store, the default everywhere (the e2e tests and older links use it). */
export const VANTAA_1: Store = STORES[0];

const KEY = "quickdrop.store";

/** The store chosen last time on this device (a convenience only: every screen still works without it). */
function remembered(): Store {
  try {
    const id = localStorage.getItem(KEY);
    return STORES.find((s) => s.id === id) ?? VANTAA_1;
  } catch {
    return VANTAA_1; // storage blocked (private mode, sandboxed frame)
  }
}

/** The store a screen works on, shared by shop, picker and ops, kept per browser. */
export function useStore(): [Store, (id: string) => void] {
  const [store, setStore] = useState<Store>(remembered);
  const choose = (id: string) => {
    const next = STORES.find((s) => s.id === id);
    if (!next) return;
    setStore(next);
    try {
      localStorage.setItem(KEY, id);
    } catch {
      // not remembered, still chosen
    }
  };
  return [store, choose];
}
