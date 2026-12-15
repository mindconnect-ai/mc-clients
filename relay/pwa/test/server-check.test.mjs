// What the phone client makes of a server's answer to GET /api/version.
// Run: node --test relay/pwa/test/server-check.test.mjs
import assert from 'node:assert';
import { test } from 'node:test';
import { TunnelClient, UnsupportedServerError } from '../public/client-common.js';

const PATH = '/api/agents?namespace=local';
const AGENTS = [{ id: 'a1', definition: { name: 'Poet' }, status: 'ACTIVE' }];
const OLD_CLIENT = 'https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0';
const TOO_OLD = 'Dieser Server ist älter als MindConnect 0.9. Dieser Client braucht 0.9 oder neuer. '
    + 'Mit diesem Server arbeiten die Clients der Version 1.5.0:';

/** A tunnel whose server answers /api/version and the agent list as given: [status, body] each. */
function tunnel(version, agents = [200, AGENTS]) {
  const client = new TunnelClient();
  client.asked = [];
  client.request = async (method, path) => {
    client.asked.push(path);
    const answer = path === '/api/version' ? version : agents;
    if (answer === null) throw new Error('server offline');
    const [status, body] = answer;
    return { status, text: typeof body === 'string' ? body : JSON.stringify(body) };
  };
  return client;
}

const refused = (message, link) => (e) => {
  assert.ok(e instanceof UnsupportedServerError);
  assert.strictEqual(e.message, message);
  assert.strictEqual(e.link, link);
  return true;
};

test('asks the version first, then passes the agents of a server that speaks this API', async () => {
  const client = tunnel([200, { version: '0.9.0', api: 2 }]);
  assert.deepStrictEqual(await client.agents(PATH), AGENTS);
  assert.deepStrictEqual(client.asked, ['/api/version', PATH]);
});

test('takes a server without the address for one before 0.9 and does not ask it further', async () => {
  const client = tunnel([404, { status: 404, error: 'Not Found' }]);
  await assert.rejects(client.agents(PATH), refused(TOO_OLD, OLD_CLIENT));
  assert.deepStrictEqual(client.asked, ['/api/version']);
});

test('takes an old server behind a sign-in for one before 0.9 too', async () => {
  // What 0.8.4 answers to any /api address asked without credentials.
  await assert.rejects(tunnel([401, '']).agents(PATH), refused(TOO_OLD, OLD_CLIENT));
});

test('says the client is the old one when the server is ahead', async () => {
  await assert.rejects(tunnel([200, { version: '1.2.0', api: 3 }]).agents(PATH), refused(
      'Dieser Server ist MindConnect 1.2.0 und spricht eine neuere API als dieser Client. Der Client muss aktualisiert werden:',
      'https://github.com/mindconnect-ai/mc-clients/releases/latest'));
});

test('names the sign-in of a server it could otherwise talk to', async () => {
  await assert.rejects(tunnel([200, { version: '0.9.0', api: 2 }], [401, '']).agents(PATH),
      refused('Dieser Server verlangt eine Anmeldung. Das kann dieser Client nicht.', null));
});

test('leaves an unreachable or failing server an ordinary failure', async () => {
  for (const version of [null, [500, '']]) {
    await assert.rejects(tunnel(version).agents(PATH), (e) => {
      assert.ok(!(e instanceof UnsupportedServerError));
      return true;
    });
  }
});
