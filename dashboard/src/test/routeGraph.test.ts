import { describe, expect, it } from "vitest";
import {
  CABLES, NODES, NODE_BY_ID, NODE_W, cablePath, graphBounds, inputPos, livePath, portPos,
} from "@/pages/control/routeGraph";
import type { SimPath } from "@/pages/control/routeSim";

/**
 * The node canvas's geometry and wiring, tested without a DOM.
 *
 * <p>The graph is the page's claim about how routing works, drawn. A cable that goes to the wrong
 * node is the same class of defect as a sentence that says the wrong thing, and harder to notice -
 * which is why the wiring is asserted here rather than left to the eye.
 */

const path = (over: Partial<SimPath> = {}): SimPath => ({
  askedForGroup: false, conditionFits: null, choiceMade: false, rejected: false, reached: 4, ...over,
});

describe("the graph is wired the way the gateway is", () => {
  it("has no cable pointing at a node that does not exist", () => {
    const ids = new Set(NODES.map((n) => n.id));
    for (const c of CABLES) {
      expect(ids.has(c.from), c.id).toBe(true);
      expect(ids.has(c.to), c.id).toBe(true);
    }
  });

  it("leaves every cable from a port its source node actually declares", () => {
    // A cable leaving a port that isn't there would silently render from the node's centre.
    for (const c of CABLES) {
      const ports = NODE_BY_ID[c.from].outputs.map((p) => p.id);
      expect(ports, `${c.id} leaves ${c.from}`).toContain(c.fromPort);
    }
  });

  it("gives every decision two labelled branches, and every terminus none", () => {
    for (const n of NODES) {
      if (n.kind === "decision") {
        expect(n.outputs.map((p) => p.label), n.id).toEqual(["yes", "no"]);
      }
      if (n.kind === "end") expect(n.outputs, n.id).toHaveLength(0);
    }
  });

  it("reaches every node from the request, so nothing is stranded on the canvas", () => {
    const reachable = new Set(["request"]);
    for (let i = 0; i < NODES.length; i++) {
      for (const c of CABLES) if (reachable.has(c.from)) reachable.add(c.to);
    }
    for (const n of NODES) expect(reachable.has(n.id), `${n.id} is unreachable`).toBe(true);
  });

  it("routes the ladder's retry BACK into the call, because that is what the ladder does", () => {
    const loop = CABLES.find((c) => c.id === "fallback>ask");
    expect(loop?.loop).toBe(true);
  });
});

describe("ports and cables", () => {
  it("puts a decision's two ports at different heights, on the right edge", () => {
    const d = NODE_BY_ID.isGroup;
    const yes = portPos(d, "yes");
    const no = portPos(d, "no");
    expect(yes.x).toBe(d.x + NODE_W);
    expect(no.x).toBe(d.x + NODE_W);
    expect(no.y).toBeGreaterThan(yes.y);
  });

  it("puts a single output and the input on opposite edges, vertically centred", () => {
    const n = NODE_BY_ID.shortlist;
    expect(portPos(n, "out").x - inputPos(n).x).toBe(NODE_W);
    expect(portPos(n, "out").y).toBe(inputPos(n).y);
  });

  it("draws a forward cable as one cubic bezier with horizontal control points", () => {
    // Horizontal control points are what make a cable leave and arrive sideways at any node
    // position - the thing that keeps it reading as a cable when a card is dragged.
    const d = cablePath({ x: 0, y: 0 }, { x: 200, y: 80 });
    expect(d).toMatch(/^M0,0 C[\d.]+,0 [\d.]+,80 200,80$/);
  });

  it("bounds the curve, so a long run does not swoop", () => {
    // The first version used 45% of the run, which threw the control points so far out that every
    // drop between rows became a giant lazy S - the thing that made the canvas look decorative
    // rather than wired. The offset is now capped however long the run gets.
    const cp1 = (d: string) => Number(/C([\d.]+),/.exec(d)![1]);
    const near = cp1(cablePath({ x: 0, y: 0 }, { x: 120, y: 60 }));
    const far = cp1(cablePath({ x: 0, y: 0 }, { x: 900, y: 60 }));
    expect(near).toBeLessThanOrEqual(78);
    expect(far).toBeLessThanOrEqual(78);   // a 900px run is capped, not 405px of overshoot
    expect(far).toBeGreaterThan(0);
  });

  it("keeps a near-vertical cable's control points short, so it does not bulge sideways", () => {
    const d = cablePath({ x: 100, y: 0 }, { x: 110, y: 200 });
    const cx1 = Number(/C([\d.]+),0/.exec(d)![1]);
    expect(cx1 - 100).toBeLessThanOrEqual(30);
  });

  it("routes a backward cable under the graph instead of straight back through it", () => {
    const fwd = cablePath({ x: 0, y: 0 }, { x: 200, y: 0 });
    const back = cablePath({ x: 200, y: 0 }, { x: 0, y: 0 }, true);
    expect(back).not.toEqual(fwd);
    expect(back).toContain("L");            // it detours rather than arcing straight back
    expect(back.split("C").length).toBe(3); // out, along, and back in
  });

  it("bounds the graph around every node, so fit-to-view cannot cut one off", () => {
    const b = graphBounds();
    for (const n of NODES) {
      expect(n.x).toBeGreaterThanOrEqual(b.minX);
      expect(n.x + NODE_W).toBeLessThanOrEqual(b.maxX);
    }
  });
});

describe("the lit path matches the route the request took", () => {
  it("skips the group branch entirely when a plain model was asked for", () => {
    // The defect this whole rebuild exists to prevent, asserted on the drawing: a plain model must
    // never light the condition check or the shortlist.
    const { nodes, cables } = livePath(path({ askedForGroup: false }));
    expect(nodes.has("single")).toBe(true);
    expect(cables.has("isGroup>single")).toBe(true);
    for (const off of ["cond", "shortlist", "pick"] as const) expect(nodes.has(off), off).toBe(false);
  });

  it("lights the choosing branch when the group's condition holds", () => {
    const { nodes, cables } = livePath(path({ askedForGroup: true, conditionFits: true }));
    expect([...nodes]).toEqual(expect.arrayContaining(["cond", "shortlist", "pick", "ask", "answer"]));
    expect(nodes.has("single")).toBe(false);
    expect(cables.has("cond>shortlist")).toBe(true);
  });

  it("falls through to the single model when the condition misses - it does not stop", () => {
    const { nodes, cables } = livePath(path({ askedForGroup: true, conditionFits: false }));
    expect(nodes.has("single")).toBe(true);
    expect(cables.has("cond>single")).toBe(true);
    expect(nodes.has("shortlist")).toBe(false);
    expect(nodes.has("answer")).toBe(true);      // still gets an answer
  });

  it("lights BOTH onward branches when the condition cannot be checked here", () => {
    // Either is possible, so dimming one would assert something this page cannot know.
    const { nodes } = livePath(path({ askedForGroup: true, conditionFits: null }));
    expect(nodes.has("shortlist")).toBe(true);
    expect(nodes.has("single")).toBe(true);
  });

  it("ends a rejected request at the first fork, with no answer anywhere on the path", () => {
    const { nodes, cables } = livePath(path({ rejected: true }));
    expect(nodes.has("rejected")).toBe(true);
    expect(cables.has("isGroup>rejected")).toBe(true);
    expect(nodes.has("ask")).toBe(false);
    expect(nodes.has("answer")).toBe(false);
  });
});
