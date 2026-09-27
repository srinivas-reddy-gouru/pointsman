import { parseDocument } from "yaml";
import type { BudgetTrustRow } from "@/lib/operator";
export interface Attestation {
  expected_generation: number;
  evidence_ref: string;
  balances: Record<string, number>;
}
export function reviewAttestation(
  row: BudgetTrustRow,
  evidence: string,
  text: string,
): Attestation {
  if (
    !["FENCED", "RECOVERING"].includes(row.state) ||
    !Number.isSafeInteger(row.generation) ||
    row.generation < 1
  )
    throw new Error(
      "A current fenced/recovering tag and safe generation are required.",
    );
  if (!evidence.trim() || evidence.length > 2048)
    throw new Error(
      "Provide a durable evidence reference (up to 2048 characters).",
    );
  if (text.length > 100_000) throw new Error("Balances exceed 100 KB.");
  const value: unknown = JSON.parse(text);
  if (parseDocument(text, { uniqueKeys: true }).errors.length)
    throw new Error("Balances must not contain duplicate counter keys.");
  if (
    !value ||
    Array.isArray(value) ||
    typeof value !== "object" ||
    !Object.keys(value).length
  )
    throw new Error(
      "Provide a nonempty counter-to-micros object from reviewed recovery evidence.",
    );
  for (const [key, amount] of Object.entries(value)) {
    if (
      !key.startsWith(`{${row.tag}}:limitrule:`) ||
      !Number.isSafeInteger(amount) ||
      (amount as number) < 0
    )
      throw new Error(
        "Every balance must be a nonnegative safe integer in micros for this tag's cost-counter prefix.",
      );
  }
  return {
    expected_generation: row.generation,
    evidence_ref: evidence.trim(),
    balances: value as Record<string, number>,
  };
}
