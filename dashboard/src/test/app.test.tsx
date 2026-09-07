/**
 * The auth flow + the role-aware shell:
 *  · login success boots the shell from the login response's /me payload;
 *  · login failure shows the ONE opaque message (P1a's indistinguishable 401);
 *  · the nav renders from the /me role — an ADMIN sees all four sections, a
 *    plain VIEWER only Observe, a workspace-admin VIEWER gains Connect+Admin.
 *    (Cosmetic — the server is the real gate.)
 */
import { activeNavPath } from "@/shell/nav";
import { describe, expect, it, vi, beforeEach, afterEach } from "vitest";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import App from "@/App";
import type { Me } from "@/lib/api";

const fetchMock = vi.fn();

const ADMIN: Me = { accountId: "a-1", username: "root", role: "ADMIN", orgId: null, workspaces: [] };
const VIEWER: Me = { accountId: "a-2", username: "peek", role: "VIEWER", orgId: "org-1", workspaces: [] };
const WS_ADMIN_VIEWER: Me = {
  accountId: "a-3", username: "wsboss", role: "VIEWER", orgId: "org-1",
  workspaces: [{ workspaceId: "ws-1", role: "WORKSPACE_ADMIN" }],
};

function json(status: number, body?: unknown) {
  return new Response(body === undefined ? null : JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

/** Routes fetch by URL: /me → meResult, /login → loginResult. */
function stubAuthEndpoints(opts: { me: Response; login?: Response }) {
  fetchMock.mockImplementation((url: string) => {
    if (String(url).endsWith("/admin/auth/me")) return Promise.resolve(opts.me.clone());
    if (String(url).endsWith("/admin/auth/login")) return Promise.resolve((opts.login ?? json(401)).clone());
    return Promise.resolve(json(404));
  });
}

beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  window.history.pushState({}, "", "/");
});

afterEach(() => {
  fetchMock.mockReset();
  vi.unstubAllGlobals();
});

describe("login", () => {
  it("success boots the shell from the login payload", async () => {
    stubAuthEndpoints({ me: json(401), login: json(200, ADMIN) });
    render(<App />);

    // anonymous boot → login screen
    const user = userEvent.setup();
    await screen.findByRole("heading", { name: "Sign in" });

    await user.type(screen.getByLabelText("Username"), "root");
    await user.type(screen.getByLabelText("Password"), "pw");
    await user.click(screen.getByRole("button", { name: "Sign in" }));

    // the shell: sidebar nav + the account badge
    expect(await screen.findByRole("navigation", { name: "Primary" })).toBeInTheDocument();
    expect(screen.getByText("root")).toBeInTheDocument();
  });

  it("failure shows the single opaque message - no distinguishing lockout from bad password", async () => {
    stubAuthEndpoints({
      me: json(401),
      login: json(401, {
        error: { message: "Invalid username or password.", type: "authentication_error", param: null, code: "invalid_credentials" },
      }),
    });
    render(<App />);

    const user = userEvent.setup();
    await screen.findByRole("heading", { name: "Sign in" });
    await user.type(screen.getByLabelText("Username"), "root");
    await user.type(screen.getByLabelText("Password"), "nope");
    await user.click(screen.getByRole("button", { name: "Sign in" }));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "That didn't work - check your username and password."
    );
    // still on the login screen
    expect(screen.getByRole("heading", { name: "Sign in" })).toBeInTheDocument();
  });
});

describe("the role-aware shell (cosmetic - server is the gate)", () => {
  it("an ADMIN sees all four sections", async () => {
    stubAuthEndpoints({ me: json(200, ADMIN) });
    render(<App />);

    const nav = within(await screen.findByRole("navigation", { name: "Primary" }));
    for (const section of ["Connect", "Control", "Observe", "Admin"]) {
      expect(nav.getByText(section)).toBeInTheDocument();
    }
  });

  it("a plain VIEWER sees only Observe", async () => {
    stubAuthEndpoints({ me: json(200, VIEWER) });
    render(<App />);

    const nav = within(await screen.findByRole("navigation", { name: "Primary" }));
    expect(nav.getByText("Observe")).toBeInTheDocument();
    for (const hidden of ["Connect", "Control", "Admin"]) {
      expect(nav.queryByText(hidden)).not.toBeInTheDocument();
    }
  });

  it("a workspace-admin (VIEWER + WORKSPACE_ADMIN membership) gains Connect and Admin, never Control", async () => {
    stubAuthEndpoints({ me: json(200, WS_ADMIN_VIEWER) });
    render(<App />);

    const nav = within(await screen.findByRole("navigation", { name: "Primary" }));
    expect(nav.getByText("Connect")).toBeInTheDocument();
    expect(nav.getByText("Admin")).toBeInTheDocument();
    expect(nav.getByText("Observe")).toBeInTheDocument();
    expect(nav.queryByText("Control")).not.toBeInTheDocument();
  });
});

describe("the nav highlights exactly one item", () => {
  it("gives a deeper entry the highlight instead of its shallower ancestor", () => {
    // The reported bug: NavLink matches by prefix, so "/admin-area" lit up alongside
    // "/admin-area/scopes" and two items were highlighted at once.
    const paths = ["/admin-area", "/admin-area/scopes", "/admin-area/onboard"];
    expect(activeNavPath("/admin-area/scopes", paths)).toBe("/admin-area/scopes");
    expect(activeNavPath("/admin-area/onboard", paths)).toBe("/admin-area/onboard");
  });

  it("keeps the shallow entry lit through its OWN drill, which has no nav entry", () => {
    // Why `end` on every NavLink was not the fix: Organizations lives at /admin-area and must
    // stay lit all the way down org -> app -> user -> key.
    const paths = ["/admin-area", "/admin-area/scopes", "/admin-area/onboard"];
    expect(activeNavPath("/admin-area", paths)).toBe("/admin-area");
    expect(activeNavPath("/admin-area/orgs/o1/apps/a1/users", paths)).toBe("/admin-area");
  });

  it("matches on segment boundaries, not on string prefixes", () => {
    expect(activeNavPath("/admin-areaXX", ["/admin-area"])).toBeNull();
    expect(activeNavPath("/control/routing", ["/control/routing"])).toBe("/control/routing");
  });

  it("returns nothing for a route no nav item owns", () => {
    expect(activeNavPath("/login", ["/admin-area", "/control/cache"])).toBeNull();
  });
});
