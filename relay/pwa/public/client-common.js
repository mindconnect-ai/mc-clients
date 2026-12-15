// What the app sees of a tunnel, whatever the wire underneath: the WS
// relay (relay-client.js) and the Firebase RTDB variant (rtdb-client.js)
// both extend this. Subclasses provide connect()/close(), a `ready`
// promise, an onstate callback, and
//   request(method, path, {body, onChunk, signal}) → Promise<{status, text}>

/** The number of the REST API this client speaks; see TunnelClient.serverVersion. */
export const API = 2;
/** The first server release that speaks it. */
export const FIRST_SERVER = '0.9';
/** The last release of the MindConnect clients that talks to the servers before FIRST_SERVER. */
export const CLIENT_FOR_OLD_SERVERS = {
  version: '1.5.0',
  url: 'https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0',
};
/** Where the newest release of the MindConnect clients is. */
export const NEWEST_CLIENT_URL = 'https://github.com/mindconnect-ai/mc-clients/releases/latest';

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
   * Asks the server who it is — GET /api/version, which every server from
   * 0.9 on answers to anybody, signed in or not — and refuses one this
   * client cannot talk to, with the reason.
   *
   * A server before 0.9 has no such address: without sign-in it answers
   * 404, with sign-in 401 like every /api address asked without
   * credentials. A server from 0.9 on never answers 401 there, so both
   * mean "older than 0.9". The api number rises only when the REST API
   * breaks; a higher one than API means this client is the old one.
   */
  async serverVersion() {
    const { status, text } = await this.request('GET', '/api/version');
    const tooOld = () => new UnsupportedServerError(
        `Dieser Server ist älter als MindConnect ${FIRST_SERVER}. Dieser Client braucht ${FIRST_SERVER} oder neuer. `
        + `Mit diesem Server arbeiten die Clients der Version ${CLIENT_FOR_OLD_SERVERS.version}:`,
        CLIENT_FOR_OLD_SERVERS.url);
    if (status === 404 || status === 401) throw tooOld();
    if (Math.floor(status / 100) !== 2) throw new Error(`server answered ${status} for /api/version`);
    const { version = '?', api } = JSON.parse(text);
    if (!Number.isInteger(api)) throw new Error('not a MindConnect server\'s answer for /api/version');
    if (api < API) throw tooOld();
    if (api > API) {
      throw new UnsupportedServerError(
          `Dieser Server ist MindConnect ${version} und spricht eine neuere API als dieser Client. Der Client muss aktualisiert werden:`,
          NEWEST_CLIENT_URL);
    }
    return { version, api };
  }

  /**
   * The agent list — after serverVersion() has let the server pass: it is
   * the first thing asked of a server, so here is where one this client
   * cannot talk to is turned away.
   */
  async agents(path) {
    await this.serverVersion();
    const { status, text } = await this.request('GET', path);
    if (status === 401 || status === 403) {
      throw new UnsupportedServerError('Dieser Server verlangt eine Anmeldung. Das kann dieser Client nicht.');
    }
    if (Math.floor(status / 100) !== 2) throw new Error(`server answered ${status} for ${path}`);
    return JSON.parse(text);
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
