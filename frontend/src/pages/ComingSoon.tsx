/** Placeholder for screens built in the next steps (U2 shop, U3 picker, U4 ops). */
export function ComingSoon({ title, step }: { title: string; step: string }) {
  return (
    <section className="card">
      <h2>{title}</h2>
      <p className="muted">Coming in step {step}.</p>
    </section>
  );
}
