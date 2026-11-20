import { describe, expect, it } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { readFileSync } from "node:fs";
import { ConfigRow } from "@/components/control/ConfigEntry";
import { SETTING_GUIDES, parseDraft, settingTitle } from "@/lib/configStudio";
import { readableValue, SETTING_LABELS } from "@/lib/settingPresentation";
import type { ConfigEntry } from "@/lib/control";
const entry = (key: string, value: unknown): ConfigEntry => ({ key, value, mutability: "boot", source: "yaml", description: "Provider wait after failures." });

describe("operator-facing configuration language", () => {
  it("names every statically reported setting intentionally", () => {
    const source = readFileSync(resolve(dirname(fileURLToPath(import.meta.url)), "../../../gateway/src/main/java/dev/pointsman/gateway/api/admin/ControlEffectiveService.java"), "utf8");
    const keys = [...source.matchAll(/out\.add\(entry\("([^"]+)"/g)].map(m => m[1]).filter(k => !k.endsWith("."));
    expect(keys.length).toBeGreaterThan(40);
    for (const key of keys) expect(SETTING_LABELS[key] ?? SETTING_GUIDES[key]?.title, key).toBeTruthy();
  });
  it.each([
    ["pointsman.routing.cooldown-seconds", 30, "30 seconds"],
    ["pointsman.ratelimit.rpm-window-millis", 60000, "1 minute"],
    ["pointsman.ratelimit.rpm-window-millis", 1500, "1,500 ms"],
    ["pointsman.cache.l1.max-weight-bytes", 67108864, "64 MiB"],
    ["pointsman.ratelimit.global-budget-micros", 1200000, "$1.2 USD"],
    ["pointsman.ratelimit.global-budget-micros", null, "Uncapped"],
    ["pointsman.ratelimit.global-budget-micros", 0, "$0 USD"],
    ["pointsman.ratelimit.global-rpm", 100, "100 requests / window"],
    ["pointsman.ratelimit.global-rpm", 0, "0 requests / window"],
    ["pointsman.ratelimit.global-rpm", null, "Uncapped"],
    ["pointsman.ratelimit.global-tpm", 100, "100 tokens / window"],
    ["pointsman.ratelimit.global-tpm", 0, "0 tokens / window"],
    ["pointsman.ratelimit.global-tpm", null, "Uncapped"],
    ["pointsman.ratelimit.global-concurrency", 100, "100"],
    ["pointsman.ratelimit.global-concurrency", 0, "0"],
    ["pointsman.ratelimit.global-concurrency", null, "Uncapped"],
    ["pointsman.routing.capacity-threshold", 0.8, "80%"],
    ["pointsman.cache.modalities.text.threshold", 0.95, "0.95"],
    ["pointsman.cache.model-key", null, "Not set"],
  ])("formats %s without changing the underlying value", (key, value, expected) => {
    const e = entry(key as string, value);
    expect(readableValue(e)).toBe(expected);
    expect(e.value).toBe(value);
  });
  it.each([
    ["global-rpm", "request"], ["global-tpm", "token"],
    ["global-budget-micros", "spending"], ["global-concurrency", "concurrency"],
  ])("explains %s as shared gateway scope while keeping exact identity", async (suffix, label) => {
    const e = entry(`pointsman.ratelimit.${suffix}`, 100);
    render(<ConfigRow entry={e} />);
    expect(screen.getByText(`Gateway-wide ${label} ceiling`)).toBeVisible();
    expect(screen.getByText(/shared across organizations/i)).toBeVisible();
    expect(screen.getByText(/organization\/application\/user\/key limits/i)).toBeVisible();
    if (suffix === "global-rpm") {
      expect(screen.getByText(/Example:.*100 requests per minute.*organizations A and B.*100 each/i)).toBeVisible();
    }
    await userEvent.click(screen.getByText("Technical details"));
    expect(screen.getByText(e.key)).toBeVisible();
    expect(e.value).toBe(100);
  });
  it.each(["global-rpm", "global-tpm", "global-budget-micros"])("identifies the loaded %s rule and restart ownership without granting edits", suffix => {
    const e: ConfigEntry = {...entry(`pointsman.ratelimit.${suffix}`, null), source: "runtime-holder", mutability:"boot"};
    render(<ConfigRow entry={e}/>);
    expect(screen.getByText("Loaded platform rules")).toBeVisible();
    expect(screen.getByText("Restart required")).toBeVisible();
    expect(screen.getByText("Uncapped")).toBeVisible();
    expect(screen.queryByText("Operator refresh")).not.toBeInTheDocument();
    expect(parseDraft(e,"100").error).toBeTruthy();
  });
  it("preserves user-defined group identities and does not turn friendly labels into write permissions", () => {
    expect(settingTitle("pointsman.routing.groups.chat.quality")).toBe("Routing group: chat.quality");
    expect(settingTitle("pointsman.jev.allowed-tenant-count")).toBe("Organizations opted into Jev");
    expect(parseDraft(entry("pointsman.jev.allowed-tenant-count", 3), "4").error).toBeTruthy();
  });
  it("leads with readable language and reveals the exact key and value on demand", async () => {
    render(<ConfigRow entry={entry("pointsman.routing.cooldown-seconds", 30)} />);
    expect(screen.getByText("Provider recovery delay")).toBeVisible();
    expect(screen.getByText("30 seconds")).toBeVisible();
    expect(screen.getByText("Restart required")).toBeVisible();
    expect(screen.getByText("pointsman.routing.cooldown-seconds")).not.toBeVisible();
    await userEvent.click(screen.getByText("Technical details"));
    expect(screen.getByText("pointsman.routing.cooldown-seconds")).toBeVisible();
    expect(screen.getByText("30")).toBeVisible();
  });
});
