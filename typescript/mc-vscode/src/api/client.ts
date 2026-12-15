/**
 * The slice of the agent server's REST API (/api/**) the extension needs —
 * the same surface the TypeScript chat clients use. Auth is off on a local
 * server (every request runs as the dev user), so there is no token here yet.
 */

export interface Agent {
  id: string;
  name: string;
  description: string;
}

/** One tool on an agent, as the server reads and writes it; bound by name, the binding's id is in the metadata. */
export interface AgentToolBinding {
  name: string;
  deferred: boolean;
  metadata?: Record<string, unknown>;
}

/** The stored agent — only the fields the extension reads or writes. */
export interface ManagedAgent {
  id: string;
  version: number;
  status?: string;
  definition: {
    name: string;
    description?: string | null;
    instructions?: string | null;
    tools?: AgentToolBinding[];
  };
}

export interface Session {
  id: string;
  workingDirectory?: string | null;
}

/** A tool call that waits for a person — here a tool approval; its id is call.callId. */
export interface Interruption {
  turnId: string;
  sessionId: string;
  kind: string;
  call: { callId: string; toolName: string; arguments?: Record<string, unknown> };
  details: Record<string, unknown>;
}

/** One SSE StreamEventFrame — only the fields the extension reads. */
export interface Frame {
  type: string;
  text?: string;
  toolName?: string;
  arguments?: Record<string, unknown>;
  result?: string;
  durationMs?: number;
  error?: string;
  agentName?: string;
  taskId?: string;
  inner?: Frame;
  interruption?: Interruption;
  turnId?: string;
}

export type ApprovalScope = "once" | "session";

/** The number of the REST API this extension speaks; see MindconnectClient.check. */
export const API = 2;
/** The first server release that speaks it. */
export const FIRST_SERVER = "0.9";
/** The last release of the MindConnect clients that talks to the servers before FIRST_SERVER. */
export const CLIENT_FOR_OLD_SERVERS = {
  version: "1.5.0",
  url: "https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0",
};
/** Where the newest release of the MindConnect clients is. */
export const NEWEST_CLIENT_URL = "https://github.com/mindconnect-ai/mc-clients/releases/latest";

/** What a server says of itself: its build version and the number of the REST API it speaks. */
export interface ServerVersion {
  version: string;
  api: number;
}

/** A server this extension cannot talk to; `link`, when there is one, leads to an extension that can. */
export class UnsupportedServerError extends Error {
  constructor(message: string, readonly link?: string) {
    super(message);
  }
}

export class MindconnectClient {
  constructor(private readonly baseUrl: () => string) {}

  /** True when the server answers the agent list — the readiness probe. */
  async ping(signal?: AbortSignal): Promise<boolean> {
    try {
      const res = await fetch(this.url("/api/agents"), { headers: { accept: "application/json" }, signal });
      return res.ok;
    } catch {
      return false;
    }
  }

  /**
   * Asks the server who it is — GET /api/version, which every server from 0.9
   * on answers to anybody, signed in or not — and throws the reason when it is
   * one this extension cannot talk to, or when nobody answers.
   *
   * A server before 0.9 has no such address: without sign-in it answers 404,
   * with sign-in 401 like every /api address asked without credentials. A
   * server from 0.9 on never answers 401 there, so both mean "older than 0.9".
   * The api number rises only when the REST API breaks; a higher one than API
   * means this extension is the old one.
   */
  async check(signal?: AbortSignal): Promise<ServerVersion> {
    const res = await fetch(this.url("/api/version"), { headers: { accept: "application/json" }, signal }).catch(() => undefined);
    if (!res) throw new Error(`No MindConnect server answers at ${this.baseUrl()}.`);
    if (res.status === 404 || res.status === 401) throw tooOld();
    if (!res.ok) throw new Error(`The server at ${this.baseUrl()} answered HTTP ${res.status} to /api/version.`);
    const server = (await res.json().catch(() => undefined)) as Partial<ServerVersion> | undefined;
    if (!Number.isInteger(server?.api)) throw new Error(`What answers at ${this.baseUrl()} is not a MindConnect server.`);
    const { version = "?", api } = server as ServerVersion;
    if (api < API) throw tooOld();
    if (api > API) {
      throw new UnsupportedServerError(
        `This server is MindConnect ${version} and speaks a newer API than this extension. Update the extension: ${NEWEST_CLIENT_URL}`,
        NEWEST_CLIENT_URL,
      );
    }
    return { version, api };
  }

  /** The agent a setting names — by name (as the seed data has them, e.g. coding-assistant) or by id. */
  async findAgent(nameOrId: string): Promise<Agent> {
    const agents = await this.listAgents();
    const agent = agents.find((a) => a.id === nameOrId) ?? agents.find((a) => a.name === nameOrId);
    if (!agent) throw new Error(`No active agent “${nameOrId}” on the server — pick one with “MindConnect: Select Agent”.`);
    return agent;
  }

  async listAgents(): Promise<Agent[]> {
    const agents = await this.json<ManagedAgent[]>("/api/agents");
    return agents
      .filter((a) => (a.status ?? "ACTIVE") === "ACTIVE")
      .map((a) => ({ id: a.id, name: a.definition.name ?? a.id, description: a.definition.description ?? "" }))
      .sort((a, b) => a.name.localeCompare(b.name));
  }

  /** The agent as stored — tools, instructions and all. */
  agentDefinition(agentId: string): Promise<ManagedAgent> {
    return this.json<ManagedAgent>(`/api/agents/${encodeURIComponent(agentId)}`);
  }

  /** A copy named “{name}-copy”, with the same tools. */
  copyAgent(agentId: string): Promise<ManagedAgent> {
    return this.json<ManagedAgent>(`/api/agents/${encodeURIComponent(agentId)}/copy`, { method: "POST" });
  }

  /** A JSON Merge Patch of the stored agent — what it does not name keeps its value, an array is replaced whole. */
  updateAgent(agentId: string, patch: { version?: number; definition: Partial<ManagedAgent["definition"]> }): Promise<ManagedAgent> {
    return this.json<ManagedAgent>(`/api/agents/${encodeURIComponent(agentId)}`, {
      method: "PATCH",
      headers: { "content-type": "application/json" },
      body: JSON.stringify(patch),
    });
  }

  /** A session working in {@code workingDirectory} — the file tools' base, named in the prompt. */
  createSession(agentId: string, workingDirectory?: string, additionalDirectories: string[] = []): Promise<Session> {
    return this.json<Session>("/api/sessions", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ agentId, workingDirectory, additionalDirectories }),
    });
  }

  /** Moves a session to another folder; takes effect from the next turn on. */
  async changeWorkingDir(sessionId: string, workingDirectory: string, additionalDirectories: string[] = []): Promise<void> {
    await this.json(`/api/sessions/${encodeURIComponent(sessionId)}/directories`, {
      method: "PUT",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ workingDirectory, additionalDirectories }),
    });
  }

  async answerApproval(sessionId: string, interruptionId: string, approved: boolean, scope: ApprovalScope): Promise<void> {
    const res = await fetch(
      this.url(`/api/sessions/${encodeURIComponent(sessionId)}/interruptions/${encodeURIComponent(interruptionId)}/answer`),
      {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify(approved && scope === "session" ? { approved, remember: true } : { approved }),
      },
    );
    if (res.status === 404) throw new Error("This request is no longer open.");
    if (!res.ok) throw new Error(`approval: HTTP ${res.status}`);
  }

  async cancel(sessionId: string): Promise<void> {
    await fetch(this.url(`/api/sessions/${encodeURIComponent(sessionId)}/chat`), { method: "DELETE" });
  }

  /**
   * Sends the message and streams the turn's frames until the turn ends — a
   * done or error frame. A turn that waits for an answer ends its own stream
   * with an incomplete frame and goes on, once answered, on the session's
   * stream: followed from there. fetch + a reader rather than EventSource:
   * the endpoint takes a POST body, which EventSource cannot send.
   */
  async chat(sessionId: string, message: string, onFrame: (f: Frame) => void, signal?: AbortSignal): Promise<void> {
    const res = await fetch(this.url(`/api/sessions/${encodeURIComponent(sessionId)}/chat`), {
      method: "POST",
      headers: { "content-type": "text/plain", accept: "text/event-stream" },
      body: message,
      signal,
    });
    if (!res.ok || !res.body) throw new Error(`chat: HTTP ${res.status}`);
    let waiting: Frame | undefined;
    await readSse(res.body, (frame: Frame) => {
      onFrame(frame);
      if (frame.type === "incomplete") waiting = frame;
      return TURN_ENDS.has(frame.type) || frame.type === "incomplete";
    });
    if (waiting?.turnId) await this.follow(sessionId, waiting.turnId, onFrame, signal);
  }

  /**
   * The rest of a waiting turn from the session's stream: what comes after the
   * attached frame's latestSeq — what came before, the chat stream showed —
   * until the turn ends.
   */
  private async follow(sessionId: string, turnId: string, onFrame: (f: Frame) => void, signal?: AbortSignal): Promise<void> {
    const res = await fetch(this.url(`/api/sessions/${encodeURIComponent(sessionId)}/stream?lastSeq=0`), {
      headers: { accept: "text/event-stream" },
      signal,
    });
    if (!res.ok || !res.body) throw new Error(`stream: HTTP ${res.status}`);
    let seen = Number.MAX_SAFE_INTEGER;
    await readSse(res.body, (frame: { type?: string; latestSeq?: number; liveTurnId?: string | null; seq?: number; turnId?: string; event?: Frame }) => {
      if (frame.type === "attached") {
        seen = frame.latestSeq ?? 0;
        return frame.liveTurnId !== turnId; // ended before we came: nothing more to follow
      }
      if (!frame.event || frame.turnId !== turnId || (frame.seq ?? 0) <= seen) return false;
      onFrame(frame.event);
      return TURN_ENDS.has(frame.event.type);
    });
  }

  private url(path: string): string {
    return this.baseUrl().replace(/\/+$/, "") + path;
  }

  private async json<T>(path: string, init?: RequestInit): Promise<T> {
    const res = await fetch(this.url(path), { ...init, headers: { accept: "application/json", ...init?.headers } });
    if (!res.ok) {
      const detail = await res.text().catch(() => "");
      throw new Error(`${init?.method ?? "GET"} ${path}: HTTP ${res.status}${detail ? ` — ${detail.slice(0, 200)}` : ""}`);
    }
    const text = await res.text();
    return (text ? JSON.parse(text) : undefined) as T;
  }
}

const TURN_ENDS = new Set(["done", "error"]);

/** Parses an SSE body into JSON frames — one event per blank-line-separated block — until onFrame says the stream has ended. */
async function readSse<T>(body: ReadableStream<Uint8Array>, onFrame: (f: T) => boolean): Promise<void> {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let ended = false;
  const flush = (block: string) => {
    const data = block
      .split(/\r?\n/)
      .filter((line) => line.startsWith("data:"))
      .map((line) => line.slice(5).replace(/^ /, ""))
      .join("\n");
    if (!data) return;
    let frame: T;
    try {
      frame = JSON.parse(data);
    } catch {
      return; // not a JSON frame (keep-alive comment or similar) — nothing to show
    }
    if (onFrame(frame)) ended = true;
  };
  while (!ended) {
    const { value, done } = await reader.read();
    if (done) {
      flush(buffer);
      return;
    }
    buffer += decoder.decode(value, { stream: true });
    let end: RegExpExecArray | null;
    while (!ended && (end = /\r?\n\r?\n/.exec(buffer))) {
      flush(buffer.slice(0, end.index));
      buffer = buffer.slice(end.index + end[0].length);
    }
  }
  await reader.cancel().catch(() => undefined);
}

function tooOld(): UnsupportedServerError {
  return new UnsupportedServerError(
    `This server is older than MindConnect ${FIRST_SERVER}. This extension needs ${FIRST_SERVER} or newer. `
      + `The extension that works with this server is version ${CLIENT_FOR_OLD_SERVERS.version}: ${CLIENT_FOR_OLD_SERVERS.url}`,
    CLIENT_FOR_OLD_SERVERS.url,
  );
}
