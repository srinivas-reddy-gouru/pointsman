import { expect, it } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { ConfigurationStateGuide } from "@/components/workspace/ConfigurationStateGuide";

it.each(["/connect/providers", "/connect/models", "/connect/keys", "/connect/playground", "/control/budgets", "/admin-area/scopes", "/admin-area/orgs/sample/apps", "/control/studio", "/control/canvas", "/control/routing", "/control/delivery", "/control/jev", "/control/readiness", "/observe/requests", "/observe/investigate"])("makes ownership, activation, failure and verification discoverable on %s without adding controls", async pathname => {
  render(<ConfigurationStateGuide pathname={pathname}/>);
  const summary = screen.getByText("What changes here, and how to verify it");
  await userEvent.click(summary);
  expect(screen.getByText("Who it affects")).toBeVisible();
  expect(screen.getByText("Value and provenance")).toBeVisible();
  expect(screen.getByText("Saving and activation")).toBeVisible();
  expect(screen.getByText("Failure or conflict")).toBeVisible();
  expect(screen.getByText("Verification")).toBeVisible();
  const details = summary.closest("details")!;
  expect(within(details).queryByRole("button")).not.toBeInTheDocument();
  expect(within(details).queryByRole("switch")).not.toBeInTheDocument();
  expect(screen.getByText(/Local draft, Saved configuration, Deployment required, Observed effective value and Behavior verified describe separate facts/)).toBeVisible();
  expect(screen.getByRole("link",{name:"Read the relevant guide"})).toHaveAttribute("href", expect.stringMatching(/^https:\/\/github.com\/srinivas-reddy-gouru\/pointsman\/blob\/main\/docs\//));
});
