/** Money is integer cents everywhere (golden rule 3); only the screen turns it into euros. */
const euro = new Intl.NumberFormat("fi-FI", { style: "currency", currency: "EUR" });

export function formatCents(cents: number): string {
  return euro.format(cents / 100);
}
