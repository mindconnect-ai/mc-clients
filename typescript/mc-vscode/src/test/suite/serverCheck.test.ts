import * as assert from "node:assert";
import { MindconnectClient, UnsupportedServerError } from "../../api/client";

/**
 * What the extension makes of a server's answer to GET /api/version: one it
 * can talk to, one from before 0.9 (with and without sign-in), one that is
 * ahead of it, none at all.
 */
suite("Server check", function () {
  const URL = "http://127.0.0.1:9090";
  const OLD_CLIENT = "https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0";
  const TOO_OLD = "This server is older than MindConnect 0.9. This extension needs 0.9 or newer. "
    + `The extension that works with this server is version 1.5.0: ${OLD_CLIENT}`;

  const realFetch = globalThis.fetch;
  const client = new MindconnectClient(() => URL);
  const answer = (respond: () => Response | Promise<Response>) => {
    globalThis.fetch = async (input) => {
      assert.strictEqual(String(input), `${URL}/api/version`);
      return respond();
    };
  };
  const refused = (message: string, link: string) => (e: unknown) => {
    assert.ok(e instanceof UnsupportedServerError);
    assert.strictEqual(e.message, message);
    assert.strictEqual(e.link, link);
    return true;
  };

  teardown(() => {
    globalThis.fetch = realFetch;
  });

  test("passes a server that speaks this API and tells its version", async () => {
    answer(() => Response.json({ version: "0.9.0", api: 2 }));
    assert.deepStrictEqual(await client.check(), { version: "0.9.0", api: 2 });
  });

  test("takes a server without the address for one before 0.9", async () => {
    answer(() => Response.json({ status: 404, error: "Not Found" }, { status: 404 }));
    await assert.rejects(client.check(), refused(TOO_OLD, OLD_CLIENT));
  });

  test("takes an old server behind a sign-in for one before 0.9 too", async () => {
    // What 0.8.4 answers to any /api address asked without credentials.
    answer(() => new Response(null, { status: 401 }));
    await assert.rejects(client.check(), refused(TOO_OLD, OLD_CLIENT));
  });

  test("says the extension is the old one when the server is ahead", async () => {
    answer(() => Response.json({ version: "1.2.0", api: 3 }));
    await assert.rejects(client.check(), refused(
      "This server is MindConnect 1.2.0 and speaks a newer API than this extension. "
        + "Update the extension: https://github.com/mindconnect-ai/mc-clients/releases/latest",
      "https://github.com/mindconnect-ai/mc-clients/releases/latest",
    ));
  });

  test("says so when nobody answers", async () => {
    answer(() => Promise.reject(new TypeError("fetch failed")));

    await assert.rejects(client.check(), (e: unknown) => {
      assert.ok(!(e instanceof UnsupportedServerError));
      assert.match((e as Error).message, /No MindConnect server answers at http:\/\/127\.0\.0\.1:9090/);
      return true;
    });
  });

  test("does not take a failing server or something else for an old one", async () => {
    for (const respond of [() => new Response(null, { status: 500 }), () => new Response("<html>a proxy</html>")]) {
      answer(respond);
      await assert.rejects(client.check(), (e: unknown) => {
        assert.ok(!(e instanceof UnsupportedServerError));
        return true;
      });
    }
  });
});
