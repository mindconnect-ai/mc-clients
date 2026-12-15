// What the app sees of a tunnel, whatever the wire underneath: the WS
// relay (relay-client.js) and the Firebase RTDB variant (rtdb-client.js)
// both extend this. Subclasses provide connect()/close(), a `ready`
// promise, an onstate callback, and
//   request(method, path, {body, onChunk, signal}) → Promise<{status, text}>

/** The last server release that speaks the old REST API; this client talks to the servers after it only. */
export const LAST_OLD_SERVER = '0.8.4';
/** The last release of the MindConnect clients that talks to the servers up to LAST_OLD_SERVER. */
export const CLIENT_FOR_OLD_SERVERS = {
  version: '1.5.0',
  url: 'https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0',
};

/** A server this client cannot talk to; `link`, when there is one, leads to a client that can. */
export class UnsupportedServerError extends Error {
  constructor(message, link = null) {
    super(message);
    this.link = link;
  }
}

export class TunnelClient {
  constructor() {
    this.onstate = () => {}; // 'connecting' | 'online' | 'server_offline' | 'offline'
    this.ready = new Promise((resolve) => { this._readyResolve = resolve; });
  }

  /** GET expecting JSON. Throws on non-2xx. */
  async getJson(path) {
    const { status, text } = await this.request('GET', path);
    if (Math.floor(status / 100) !== 2) throw new Error(`server answered ${status} for ${path}`);
    return JSON.parse(text);
  }

  /**
   * The agent list of a server this client can talk to; anything else is
   * refused with the reason. It is the first thing asked of a server, so
   * this is where one is told apart. The server names its version nowhere
   * a client could read it without signing in, so an old one — up to 0.8.4
   * — is known by its agents: there name and description stand on the
   * agent itself, since then under `definition`. A server without any
   * agent cannot be told apart and passes; there is nothing to show
   * wrongly then.
   */
  async agents(path) {
    const { status, text } = await this.request('GET', path);
    if (status === 401 || status === 403) {
      throw new UnsupportedServerError('Dieser Server verlangt eine Anmeldung. Das kann dieser Client nicht.');
    }
    if (Math.floor(status / 100) !== 2) throw new Error(`server answered ${status} for ${path}`);
    const agents = JSON.parse(text);
    if (Array.isArray(agents) && agents.length > 0 && typeof agents[0]?.definition !== 'object') {
      throw new UnsupportedServerError(
          `Dieser Server ist MindConnect ${LAST_OLD_SERVER} oder älter. Dieser Client braucht einen neueren Server. `
          + `Mit diesem Server arbeiten die Clients der Version ${CLIENT_FOR_OLD_SERVERS.version}:`,
          CLIENT_FOR_OLD_SERVERS.url);
    }
    return agents;
  }

  async postJson(path, bodyObj = null) {
    const { status, text } = await this.request('POST', path,
        { body: bodyObj == null ? null : JSON.stringify(bodyObj) });
    if (Math.floor(status / 100) !== 2) throw new Error(`server answered ${status} for ${path}`);
    return text ? JSON.parse(text) : null;
  }

  /**
   * A tunneled SSE stream: parses `data:` lines out of the chunk flow and
   * hands each JSON event to onEvent. Resolves when the stream ends
   * (the server's emitters time out after ~120 s — callers loop).
   */
  sse(method, path, { body = null, onEvent, signal = null }) {
    let buffer = '';
    return this.request(method, path, {
      body,
      signal,
      onChunk: (chunk) => {
        buffer += chunk;
        let nl;
        while ((nl = buffer.indexOf('\n')) >= 0) {
          const line = buffer.slice(0, nl).trim();
          buffer = buffer.slice(nl + 1);
          if (line.startsWith('data:')) {
            try {
              onEvent(JSON.parse(line.slice(5)));
            } catch {
              // half a frame or junk — skip the line, keep the stream
            }
          }
        }
      },
    });
  }
}
