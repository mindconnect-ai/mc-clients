import * as assert from "node:assert";
import { MindconnectClient, UnsupportedServerError } from "../../api/client";

/**
 * What the extension makes of the first answer of a server: one it can talk
 * to, one from before the API changed, one behind a sign-in, none at all.
 */
suite("Server check", function () {
  const URL = "http://127.0.0.1:9090";
  /** The agent list as a server up to 0.8.4 answers it. */
  const OLD = [{ id: "a1", name: "Poet", description: "Writes poems", status: "ACTIVE" }];
  /** The agent list as the servers after 0.8.4 answer it. */
  const NEW = [{ id: "a1", definition: { name: "Poet", description: "Writes poems" }, status: "ACTIVE" }];

  const realFetch = globalThis.fetch;
  const client = new MindconnectClient(() => URL);
  const answer = (respond: () => Response | Promise<Response>) => {
    globalThis.fetch = async (input) => {
      assert.strictEqual(String(input), `${URL}/api/agents`);
      return respond();
    };
  };

  teardown(() => {
    globalThis.fetch = realFetch;
  });

  test("passes a server from after the change", async () => {
    answer(() => Response.json(NEW));
    await client.check();
  });

  test("refuses an old server and names the extension that works with it", async () => {
    answer(() => Response.json(OLD));

    await assert.rejects(client.check(), (e: unknown) => {
      assert.ok(e instanceof UnsupportedServerError);
      assert.strictEqual(
        e.message,
        "This server is MindConnect 0.8.4 or older. This extension needs a newer server. "
          + "The extension that works with this server is version 1.5.0: "
          + "https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0",
      );
      assert.strictEqual(e.link, "https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0");
      return true;
    });
  });

  test("does not take a server behind a sign-in for an old one", async () => {
    for (const status of [401, 403]) {
      answer(() => new Response(null, { status }));

      await assert.rejects(client.check(), (e: unknown) => {
        assert.ok(e instanceof UnsupportedServerError);
        assert.match(e.message, /sign-in/);
        assert.strictEqual(e.link, undefined);
        return true;
      });
    }
  });

  test("passes a server without agents", async () => {
    answer(() => Response.json([]));
    await client.check();
  });

  test("says so when nobody answers", async () => {
    answer(() => Promise.reject(new TypeError("fetch failed")));

    await assert.rejects(client.check(), (e: unknown) => {
      assert.ok(!(e instanceof UnsupportedServerError));
      assert.match((e as Error).message, /No MindConnect server answers at http:\/\/127\.0\.0\.1:9090/);
      return true;
    });
  });

  test("does not take a failing server for an old one", async () => {
    answer(() => new Response(null, { status: 500 }));

    await assert.rejects(client.check(), (e: unknown) => {
      assert.ok(!(e instanceof UnsupportedServerError));
      assert.match((e as Error).message, /HTTP 500/);
      return true;
    });
  });
});
