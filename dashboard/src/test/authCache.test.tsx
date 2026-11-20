import {expect,it,vi} from "vitest";
import {render,screen} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import {QueryClient,QueryClientProvider} from "@tanstack/react-query";
import {AuthProvider,useAuth} from "@/auth/AuthContext";
import {usePersistedState,ORG_KEY} from "@/lib/usePersistedState";
import {auth} from "@/lib/api";
vi.mock("@/lib/api",async orig=>({...await orig<typeof import("@/lib/api")>(),auth:{me:vi.fn(),login:vi.fn(),logout:vi.fn()}}));
it("cancels and clears prior account inventory when changing sessions",async()=>{
  const admin={accountId:"a",username:"admin",role:"ADMIN" as const,orgId:null,workspaces:[]};
  vi.mocked(auth.me).mockResolvedValue(admin);
  vi.mocked(auth.logout).mockResolvedValue(undefined);
  vi.mocked(auth.login).mockResolvedValue({...admin,accountId:"b",username:"viewer",role:"VIEWER"});
  const qc=new QueryClient();
  function Harness(){const a=useAuth();const [org,setOrg]=usePersistedState<string|null>(ORG_KEY,null);return <><p>{org??"no selection"}</p><button onClick={()=>setOrg("synthetic-org")}>Pick org</button><p>{a.me?.username??a.status}</p><button onClick={()=>void a.logout()}>Logout</button><button onClick={()=>void a.login("viewer","synthetic")}>Login</button></>;}
  render(<QueryClientProvider client={qc}><AuthProvider><Harness/></AuthProvider></QueryClientProvider>);
  await screen.findByText("admin");await userEvent.click(screen.getByRole("button",{name:"Pick org"}));expect(localStorage.getItem(ORG_KEY)).toBeNull();qc.setQueryData(["registry-summary"],{secretCount:2000});
  await userEvent.click(screen.getByRole("button",{name:"Logout"}));await screen.findByText("anonymous");
  expect(qc.getQueryData(["registry-summary"])).toBeUndefined();
  qc.setQueryData(["scope-children"],{foreignTenant:"a"});
  await userEvent.click(screen.getByRole("button",{name:"Login"}));await screen.findByText("viewer");
  expect(qc.getQueryData(["scope-children"])).toBeUndefined();
});
