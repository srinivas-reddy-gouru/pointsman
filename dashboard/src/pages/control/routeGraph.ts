import type { SimPath } from "@/pages/control/routeSim";

/**
 * The routing graph's shape and layout: nodes, ports, cables, and which of them a given request
 * actually touched.
 *
 * <p>Kept apart from the rendering so the geometry can be unit-tested without a DOM, and so the
 * "which cable is live" question has exactly one answer that both the picture and the prose read.
 *
 * <p><b>Every node is a mechanism in the gateway</b>, checked against the source rather than
 * assumed - the page has already shipped one confident wrong diagram and that is one more than it
 * should have:
 * <ul>
 *   <li>{@code isGroup} is {@code CandidateResolver.resolveInternal}, which is literally
 *       {@code properties.groups().get(requestedModel)} - a group is resolved BY THE NAME ASKED
 *       FOR, so this really is the first fork and a plain model never consults one.</li>
 *   <li>{@code cond} is the {@code when:} gate in the same method. It returns empty on a miss, so
 *       its "no" cable joins the plain-model path rather than ending in a failure.</li>
 *   <li>{@code single} is {@code ModelRouter.concreteRoute}: the registry snapshot names the
 *       provider, and that path's strategy is {@code priority}.</li>
 *   <li>{@code fallback} is {@code FallbackLadder}, which re-derives its candidates per hop against
 *       live breaker and cooldown state - hence a cable back into {@code ask}, not a terminus.</li>
 * </ul>
 */

export type NodeId =
  | "request" | "isGroup" | "cond" | "shortlist" | "pick" | "single"
  | "ask" | "answer" | "fallback" | "rejected";

export type NodeKind = "start" | "decision" | "action" | "end" | "recover";

export interface PortDef {
  id: string;
  /** Shown beside the port on a decision node. */
  label?: string;
}

export interface GraphNode {
  id: NodeId;
  kind: NodeKind;
  x: number; y: number;
  title: string;
  subtitle?: string;
  /** The walkthrough step that explains this node. */
  stage?: number;
  /** Right-hand ports, top to bottom. A node with no outputs is a terminus. */
  outputs: PortDef[];
  /** Terminus nodes take no input cable. */
  hasInput: boolean;
}

export const NODE_W = 186;
export const NODE_H = 64;
/** Vertical offset of the first output port from the node's top edge. */
const PORT_1 = 24;
const PORT_2 = 45;

/**
 * Left-to-right, the way a pipeline canvas reads.
 *
 * <p>The call and its outcome are ONE node with two outputs rather than a call node feeding a
 * "did it answer?" diamond. That is how a node canvas models an outbound call - n8n's HTTP node has
 * success and error outputs on the same card - and it is also the truer shape: asking and finding
 * out are one event, not two. It also removes a whole column, which is what let the graph fit
 * without shrinking the cards to the unreadable smudge the first render produced.
 */
export const NODES: GraphNode[] = [
  { id: "request", kind: "start", x: 12, y: 138, title: "A request arrives",
    subtitle: "naming a model", outputs: [{ id: "out" }], hasInput: false },

  { id: "isGroup", kind: "decision", x: 210, y: 138, title: "Is that name a group?",
    subtitle: "a shortlist you named", stage: 1, hasInput: true,
    outputs: [{ id: "yes", label: "yes" }, { id: "no", label: "no" }] },

  { id: "cond", kind: "decision", x: 408, y: 26, title: "Does its condition fit?",
    subtitle: "against this request", stage: 2, hasInput: true,
    outputs: [{ id: "yes", label: "yes" }, { id: "no", label: "no" }] },

  { id: "shortlist", kind: "action", x: 606, y: 26, title: "A shortlist of models",
    subtitle: "any of these will do", stage: 2, hasInput: true, outputs: [{ id: "out" }] },

  { id: "pick", kind: "action", x: 804, y: 26, title: "One is picked by a rule",
    subtitle: "the group's strategy", stage: 3, hasInput: true, outputs: [{ id: "out" }] },

  { id: "single", kind: "action", x: 606, y: 240, title: "Just that one model",
    subtitle: "the provider that has it", stage: 2, hasInput: true, outputs: [{ id: "out" }] },

  { id: "ask", kind: "action", x: 1002, y: 138, title: "Ask the model",
    subtitle: "the provider call", hasInput: true,
    outputs: [{ id: "answered", label: "answered" }, { id: "failed", label: "failed" }] },

  { id: "answer", kind: "end", x: 1200, y: 40, title: "An answer comes back",
    hasInput: true, outputs: [] },

  { id: "fallback", kind: "recover", x: 1200, y: 236, title: "Try the next best thing",
    subtitle: "7 steps, nearest first", stage: 4, hasInput: true, outputs: [{ id: "out" }] },

  { id: "rejected", kind: "end", x: 408, y: 240, title: "Turned away",
    subtitle: "nothing matched the name", hasInput: true, outputs: [] },
];

export const NODE_BY_ID = Object.fromEntries(NODES.map((n) => [n.id, n])) as Record<NodeId, GraphNode>;

export interface Cable {
  id: string;
  from: NodeId; fromPort: string;
  to: NodeId;
  /** Routed the long way round, under the graph - the ladder's retry. */
  loop?: boolean;
}

export const CABLES: Cable[] = [
  { id: "request>isGroup", from: "request", fromPort: "out", to: "isGroup" },
  { id: "isGroup>cond", from: "isGroup", fromPort: "yes", to: "cond" },
  { id: "isGroup>single", from: "isGroup", fromPort: "no", to: "single" },
  { id: "isGroup>rejected", from: "isGroup", fromPort: "no", to: "rejected" },
  { id: "cond>shortlist", from: "cond", fromPort: "yes", to: "shortlist" },
  { id: "cond>single", from: "cond", fromPort: "no", to: "single" },
  { id: "shortlist>pick", from: "shortlist", fromPort: "out", to: "pick" },
  { id: "pick>ask", from: "pick", fromPort: "out", to: "ask" },
  { id: "single>ask", from: "single", fromPort: "out", to: "ask" },
  { id: "ask>answer", from: "ask", fromPort: "answered", to: "answer" },
  { id: "ask>fallback", from: "ask", fromPort: "failed", to: "fallback" },
  { id: "fallback>ask", from: "fallback", fromPort: "out", to: "ask", loop: true },
];

/** Where a node's output port sits, in graph coordinates. */
export function portPos(node: GraphNode, portId: string): { x: number; y: number } {
  const i = node.outputs.findIndex((p) => p.id === portId);
  const dy = node.outputs.length > 1 ? (i === 0 ? PORT_1 : PORT_2) : NODE_H / 2;
  return { x: node.x + NODE_W, y: node.y + dy };
}

/** Where a node's single input port sits. */
export function inputPos(node: GraphNode): { x: number; y: number } {
  return { x: node.x, y: node.y + NODE_H / 2 };
}

/**
 * A cubic bezier between two ports - the cable look this canvas is built around.
 *
 * <p>Control points are pushed HORIZONTALLY, which is what makes a cable leave a port sideways and
 * arrive sideways however the nodes are dragged. A backward cable (the ladder's retry) is routed
 * under the graph instead, because a bezier straight back through the nodes is unreadable.
 */
export function cablePath(a: { x: number; y: number }, b: { x: number; y: number }, loop = false): string {
  if (loop) {
    const dip = Math.max(a.y, b.y) + 86;
    return `M${a.x},${a.y} C${a.x + 54},${a.y} ${a.x + 62},${dip} ${a.x - 10},${dip} `
      + `L${b.x + 30},${dip} C${b.x - 34},${dip} ${b.x - 46},${b.y} ${b.x},${b.y}`;
  }
  const run = Math.abs(b.x - a.x);
  const dx = Math.min(78, Math.max(26, run * 0.42));
  return `M${a.x},${a.y} C${a.x + dx},${a.y} ${b.x - dx},${b.y} ${b.x},${b.y}`;
}

/** The nodes and cables this particular request touched. */
export function livePath(path: SimPath): { nodes: Set<NodeId>; cables: Set<string> } {
  const nodes = new Set<NodeId>(["request", "isGroup"]);
  const cables = new Set<string>(["request>isGroup"]);

  if (path.rejected) {
    nodes.add("rejected");
    cables.add("isGroup>rejected");
    return { nodes, cables };
  }

  if (path.askedForGroup) {
    nodes.add("cond");
    cables.add("isGroup>cond");
    if (path.conditionFits === true) {
      nodes.add("shortlist"); cables.add("cond>shortlist");
      nodes.add("pick"); cables.add("shortlist>pick");
      nodes.add("ask"); cables.add("pick>ask");
    } else if (path.conditionFits === false) {
      nodes.add("single"); cables.add("cond>single");
      nodes.add("ask"); cables.add("single>ask");
    } else {
      // Cannot be checked here, so BOTH onward branches stay lit: either is possible, and dimming
      // one would be a claim this page has no basis for.
      nodes.add("shortlist"); cables.add("cond>shortlist");
      nodes.add("pick"); cables.add("shortlist>pick");
      nodes.add("single"); cables.add("cond>single");
      nodes.add("ask"); cables.add("pick>ask"); cables.add("single>ask");
    }
  } else {
    nodes.add("single");
    cables.add("isGroup>single");
    nodes.add("ask");
    cables.add("single>ask");
  }

  nodes.add("answer");
  cables.add("ask>answer");
  return { nodes, cables };
}

/** The graph's bounding box, for the fit-to-view button. */
export function graphBounds() {
  const xs = NODES.map((n) => n.x);
  const ys = NODES.map((n) => n.y);
  return {
    minX: Math.min(...xs), minY: Math.min(...ys),
    maxX: Math.max(...xs) + NODE_W, maxY: Math.max(...ys) + NODE_H,
  };
}

/**
 * The view transform that fits the whole graph into a viewport of the given size.
 *
 * <p>Pure, and here rather than in the component, because it was previously a {@code useCallback}
 * the React Compiler could not preserve - and because the number it returns is worth checking. The
 * first render of this canvas fitted to 0.46 and was an unreadable smudge; a test can now assert
 * that a realistic viewport lands somewhere legible.
 */
export function fitView(width: number, height: number, pad = 56,
                        min = 0.4, max = 1.6): { x: number; y: number; z: number } {
  const b = graphBounds();
  const gw = b.maxX - b.minX;
  const gh = b.maxY - b.minY;
  if (gw <= 0 || gh <= 0) return { x: 0, y: 0, z: 1 };
  const z = Math.min(max, Math.max(min, Math.min((width - pad) / gw, (height - pad) / gh)));
  return {
    z,
    x: (width - gw * z) / 2 - b.minX * z,
    y: (height - gh * z) / 2 - b.minY * z,
  };
}
