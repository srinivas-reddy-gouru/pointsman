import { expect, it } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { LocalReview } from "@/components/workspace/LocalReview";

it("bounds a complete 2000-entry operation and navigates directly to a last-page blocking error", async () => {
  const rows = Array.from({ length: 2000 }, (_, i) => ({ id: `row-${i}`, entity: i % 2 ? "model" : "provider", operation: i === 1999 ? "ERROR" : "CREATE", error: i === 1999 }));
  render(<LocalReview rows={rows} label="changes" describe={r => ({ ...r, text: r.id, blocking: r.error })}>{r => <p data-testid="review-row">{r.id}</p>}</LocalReview>);
  expect(screen.getAllByTestId("review-row")).toHaveLength(25);
  expect(screen.getByText(/2000 entries; 1 blocking errors/)).toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "Next changes page" }));
  expect(screen.getByText("row-25")).toBeInTheDocument();
  await userEvent.click(screen.getByRole("button", { name: "Go to blocking errors (1)" }));
  expect(screen.getAllByTestId("review-row")).toHaveLength(1);
  expect(screen.getByText("row-1999")).toBeInTheDocument();
  expect(rows).toHaveLength(2000);
  await userEvent.click(screen.getByRole("button", { name: "Show all entries" }));
  await userEvent.type(screen.getByRole("searchbox", { name: "Search changes" }), "row-1999");
  expect(screen.getByText("row-1999")).toBeInTheDocument();
});
