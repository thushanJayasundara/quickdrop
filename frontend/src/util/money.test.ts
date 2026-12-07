import { describe, expect, it } from "vitest";
import { formatCents } from "./money";

describe("formatCents", () => {
  it("shows euros the Finnish way", () => {
    // Intl uses a non-breaking space before €
    expect(formatCents(249).replace(/\s/g, " ")).toBe("2,49 €");
    expect(formatCents(0).replace(/\s/g, " ")).toBe("0,00 €");
    expect(formatCents(123456).replace(/\s/g, " ")).toBe("1 234,56 €");
  });
});
