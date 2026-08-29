/**
 * B.1 — the number vocabulary's boundary pins. The brief's exact cases: 999 stays "999",
 * 1000 becomes "1.0K", 1234567 becomes "1.2M"; money never fake-zeros; deltas are null
 * (not Infinity) when the prior is absent or zero.
 */
import { describe, expect, it } from "vitest";
import { chipFor, compactMs, compactNumber, compactUsd, deltaPct, ms } from "@/lib/format";

describe("compactNumber boundaries", () => {
  it("999 -> '999' (no suffix below a thousand)", () => {
    expect(compactNumber(999)).toBe("999");
  });
  it("1000 -> '1.0K' (the first suffix boundary)", () => {
    expect(compactNumber(1000)).toBe("1.0K");
  });
  it("1234567 -> '1.2M'", () => {
    expect(compactNumber(1234567)).toBe("1.2M");
  });
  it("0 and small ints pass through", () => {
    expect(compactNumber(0)).toBe("0");
    expect(compactNumber(42)).toBe("42");
  });
  it("hundreds of a unit drop the decimal (142K, not 142.3K)", () => {
    expect(compactNumber(142_300)).toBe("142K");
  });
});

describe("compactUsd magnitudes", () => {
  it("dollars: two decimals", () => expect(compactUsd(42.185)).toBe("$42.19"));
  it("cents: three decimals", () => expect(compactUsd(0.05)).toBe("$0.050"));
  it("sub-cent is never a fake zero", () => {
    expect(compactUsd(0.000033)).not.toMatch(/^\$0\.0+$/);
    expect(compactUsd(0.000033)).toContain("33");
  });
  it("thousands compact", () => expect(compactUsd(12_300)).toBe("$12.3K"));
  it("zero is honest", () => expect(compactUsd(0)).toBe("$0.00"));
});

describe("deltaPct honesty", () => {
  it("no prior -> null (never +inf%)", () => {
    expect(deltaPct(10, null)).toBeNull();
    expect(deltaPct(10, undefined)).toBeNull();
    expect(deltaPct(10, 0)).toBeNull();
  });
  it("computes the signed percent", () => {
    expect(deltaPct(15, 10)).toBe(50);
    expect(deltaPct(5, 10)).toBe(-50);
  });
});

describe("compactMs axis spacing", () => {
  it("1200 -> '1.2K ms' - the space is load-bearing ('1.2Kms' is the bug)", () => {
    expect(compactMs(1200)).toBe("1.2K ms");
    expect(compactMs(1200)).not.toMatch(/Kms/);
  });
  it("912 -> '912 ms'; null -> '-'", () => {
    expect(compactMs(912)).toBe("912 ms");
    expect(compactMs(null)).toBe("-");
  });
});

describe("chipFor - the noise-suppression decision table", () => {
  it("empty prior window -> no chip at all", () => {
    expect(chipFor(83, 0, 0)).toEqual({ kind: "none" });
    expect(chipFor(83, null, null)).toEqual({ kind: "none" });
  });
  it("THE PIN: a 20x ratio over a tiny prior renders 'new traffic window', NEVER a percentage", () => {
    // 3-request prior, current 62 → a bare chip would say "+1966%". Forbidden.
    expect(chipFor(62, 3, 3)).toEqual({ kind: "new" });
  });
  it("the gate keys on prior REQUESTS even for other metrics (spend over a 3-request prior)", () => {
    expect(chipFor(0.05, 0.002, 3)).toEqual({ kind: "new" });
  });
  it("|delta| < 1% -> steady", () => {
    expect(chipFor(100.4, 100, 500)).toEqual({ kind: "steady" });
  });
  it("a meaningful prior yields the signed percentage", () => {
    expect(chipFor(120, 100, 500)).toEqual({ kind: "pct", pct: 20 });
    expect(chipFor(80, 100, 500)).toEqual({ kind: "pct", pct: -20 });
  });
});

describe("ms absence", () => {
  it("null latency renders -, never 0 ms (the pre-V14 rule)", () => {
    expect(ms(null)).toBe("-");
    expect(ms(undefined)).toBe("-");
    expect(ms(141.4)).toBe("141 ms");
  });
});
