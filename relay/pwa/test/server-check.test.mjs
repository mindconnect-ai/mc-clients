// What the phone client makes of the first answer of a server.
// Run: node --test relay/pwa/test/server-check.test.mjs
import assert from 'node:assert';
import { test } from 'node:test';
import { TunnelClient, UnsupportedServerError } from '../public/client-common.js';

/** A tunnel that answers every request the same way. */
function tunnel(status, body) {
  const client = new TunnelClient();
  client.request = async () => {
    if (status === null) throw new Error('server offline');
    return { status, text: typeof body === 'string' ? body : JSON.stringify(body) };
  };
  return client;
}

const PATH = '/api/agents?namespace=local';

test('passes the agents of a server from after the change', async () => {
  const agents = [{ id: 'a1', definition: { name: 'Poet' }, status: 'ACTIVE' }];
  assert.deepStrictEqual(await tunnel(200, agents).agents(PATH), agents);
});

test('refuses an old server and names the client that works with it', async () => {
  const old = [{ id: 'a1', name: 'Poet', description: 'Writes poems', status: 'ACTIVE' }];
  await assert.rejects(tunnel(200, old).agents(PATH), (e) => {
    assert.ok(e instanceof UnsupportedServerError);
    assert.strictEqual(e.message,
        'Dieser Server ist MindConnect 0.8.4 oder älter. Dieser Client braucht einen neueren Server. '
        + 'Mit diesem Server arbeiten die Clients der Version 1.5.0:');
    assert.strictEqual(e.link, 'https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0');
    return true;
  });
});

test('does not take a server behind a sign-in for an old one', async () => {
  for (const status of [401, 403]) {
    await assert.rejects(tunnel(status, '').agents(PATH), (e) => {
      assert.ok(e instanceof UnsupportedServerError);
      assert.match(e.message, /Anmeldung/);
      assert.strictEqual(e.link, null);
      return true;
    });
  }
});

test('passes a server without agents', async () => {
  assert.deepStrictEqual(await tunnel(200, []).agents(PATH), []);
});

test('leaves an unreachable or failing server an ordinary failure', async () => {
  for (const status of [null, 500]) {
    await assert.rejects(tunnel(status, '').agents(PATH), (e) => {
      assert.ok(!(e instanceof UnsupportedServerError));
      return true;
    });
  }
});
