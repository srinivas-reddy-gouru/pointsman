/**
 * B.1 — the number vocabulary's boundary pins. The brief's exact cases: 999 stays "999",
 * 1000 becomes "1.0K", 1234567 becomes "1.2M"; money never fake-zeros; deltas are null
 * (not Infinity) when the prior is absent or zero.
 */
import { describe, expect, it } from "vitest";
import { chipFor, compactMs, compactNumber, compactUsd, deltaPct, ms, msParts } from "@/lib/format";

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

describe("a duration in the unit a reader can hold in their head", () => {
  it("stays in milliseconds below a second, which is where most of these numbers live", () => {
    expect(ms(141.4)).toBe("141 ms");
    expect(ms(912)).toBe("912 ms");
    expect(ms(999)).toBe("999 ms");
  });

  it("crosses to seconds at exactly 1000, rather than printing '1.2K ms'", () => {
    // The bug this replaces: the p95 card ran its value through compactNumber and kept the unit,
    // so 1240 ms rendered as "1.2K ms" - a duration spelled as a count, to be converted twice in
    // the reader's head. compactMs was the axis spelling of the same mistake.
    expect(ms(1000)).toBe("1.00 s");
    expect(ms(1240)).toBe("1.24 s");
    expect(compactMs(1200)).toBe("1.20 s");
    expect(ms(1200)).not.toMatch(/K/);
  });

  it("drops precision as the magnitude rises, the way people read time", () => {
    expect(ms(9999)).toBe("10.00 s");   // two decimals while a decimal still carries meaning
    expect(ms(10_000)).toBe("10.0 s");  // one past ten seconds
    expect(ms(45_300)).toBe("45.3 s");
    expect(ms(60_000)).toBe("1.0 min"); // and minutes past a minute
    expect(ms(150_000)).toBe("2.5 min");
  });

  it("splits value from unit, because KpiCard renders the two in different type", () => {
    expect(msParts(1240)).toEqual({ value: "1.24", unit: "s" });
    expect(msParts(912)).toEqual({ value: "912", unit: "ms" });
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
    // Absent latency is a real state - a bucket with no measured calls, a guardrail never invoked
    // on this instance - and a fabricated zero would read as "instant".
    expect(ms(null)).toBe("-");
    expect(ms(undefined)).toBe("-");
    expect(msParts(null)).toBeNull();
    expect(msParts(Number.NaN)).toBeNull();
  });
});
