import { STORES, type Store } from "./stores";

/** A small "which dark store" select, used by the shop, picker and ops screens. */
export function StorePicker({ store, onChange }: { store: Store; onChange: (id: string) => void }) {
  return (
    <label className="store-picker small muted">
      Store{" "}
      <select value={store.id} onChange={(e) => onChange(e.target.value)}>
        {STORES.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
      </select>
    </label>
  );
}
