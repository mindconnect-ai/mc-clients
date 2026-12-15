import * as assert from "node:assert";
import { createHash } from "node:crypto";
import * as fs from "node:fs/promises";
import * as os from "node:os";
import * as path from "node:path";
import * as releases from "../../server/releases";

/**
 * Where a release's jar is looked for and what it is checked against, with
 * `fetch` standing in for GitHub and Maven Central.
 */
suite("Server releases", function () {
  const API = "https://api.github.com/repos/mindconnect-ai/mindconnect/releases";
  const CENTRAL = "https://repo1.maven.org/maven2/ai/mindconnect/mc-agent-admin-ui-app";
  const JAR = Buffer.from("the executable jar");
  const jarName = (version: string) => `mc-agent-admin-ui-app-${version}-exec.jar`;
  const githubJar = (version: string) =>
    `https://github.com/mindconnect-ai/mindconnect/releases/download/v${version}/${jarName(version)}`;
  const centralJar = (version: string) => `${CENTRAL}/${version}/${jarName(version)}`;
  const SHA256 = createHash("sha256").update(JAR).digest("hex");
  const release = (version: string, withJar: boolean, more: object = {}) => ({
    tag_name: `v${version}`,
    draft: false,
    prerelease: false,
    assets: withJar ? [{ name: jarName(version) }, { name: `${jarName(version)}.sha256` }] : [],
    ...more,
  });
  const METADATA = "<versions><version>0.8.3</version><version>0.8.4</version></versions>";

  const realFetch = globalThis.fetch;
  /** URL → what is answered there; a URL nobody put answers 404. */
  let answers: Map<string, () => Response>;
  let asked: string[];
  let dir: string;

  setup(async () => {
    answers = new Map();
    asked = [];
    dir = await fs.mkdtemp(path.join(os.tmpdir(), "mc-releases-"));
    globalThis.fetch = async (input) => {
      const url = String(input);
      asked.push(url);
      return answers.get(url)?.() ?? new Response(null, { status: 404 });
    };
  });

  teardown(async () => {
    globalThis.fetch = realFetch;
    await fs.rm(dir, { recursive: true, force: true });
  });

  const json = (body: unknown) => () => Response.json(body);
  const text = (body: string) => () => new Response(body);
  const jar = (headers: Record<string, string> = {}) => () => new Response(JAR, { headers });

  test("lists the releases with a jar on GitHub and the ones on Central, newest first", async () => {
    answers.set(`${API}?per_page=100`, json([
      release("0.9.0", true, { draft: true }),
      release("0.8.6-SNAPSHOT", true, { tag_name: "snapshot", prerelease: true }),
      release("0.8.10", true),
      release("0.8.5", true),
      release("0.8.4", false),
    ]));
    answers.set(`${CENTRAL}/maven-metadata.xml`, text(METADATA));

    assert.deepStrictEqual(await releases.listVersions(), ["0.8.10", "0.8.5", "0.8.4", "0.8.3"]);
    assert.strictEqual(await releases.latestVersion(), "0.8.10");
  });

  test("lists what Central has while GitHub refuses", async () => {
    answers.set(`${API}?per_page=100`, () => new Response("rate limit exceeded", { status: 403 }));
    answers.set(`${CENTRAL}/maven-metadata.xml`, text(METADATA));

    assert.deepStrictEqual(await releases.listVersions(), ["0.8.4", "0.8.3"]);
  });

  test("fails to list when neither source answers", async () => {
    await assert.rejects(releases.listVersions(), /Maven Central metadata: HTTP 404/);
  });

  test("takes the jar from the GitHub release that carries it", async () => {
    answers.set(githubJar("0.8.5"), jar({ "content-length": String(JAR.length) }));
    answers.set(`${githubJar("0.8.5")}.sha256`, text(`${SHA256}  ${jarName("0.8.5")}\n`));

    assert.deepStrictEqual(await releases.locate("0.8.5"), {
      version: "0.8.5",
      url: githubJar("0.8.5"),
      from: "GitHub",
      size: JAR.length,
      sha256: SHA256,
    });
    assert.ok(!asked.some((url) => url.startsWith(CENTRAL)), "Central is not asked");
    assert.ok(!asked.some((url) => url.startsWith(API)), "the rate-limited API is not asked");
  });

  test("falls back to Central for a release GitHub has no jar for", async () => {
    answers.set(centralJar("0.8.4"), jar({ "content-length": String(JAR.length) }));
    answers.set(`${centralJar("0.8.4")}.sha256`, text(`${SHA256}\n`));

    assert.deepStrictEqual(await releases.locate("0.8.4"), {
      version: "0.8.4",
      url: centralJar("0.8.4"),
      from: "Maven Central",
      size: JAR.length,
      sha256: SHA256,
    });
    assert.deepStrictEqual(asked.slice(0, 2), [githubJar("0.8.4"), centralJar("0.8.4")]);
  });

  test("says where it looked when no source has the release", async () => {
    answers.set(githubJar("0.8.5"), () => new Response(null, { status: 503 }));

    await assert.rejects(releases.locate("0.8.5"), /0\.8\.5 not found \(GitHub: HTTP 503; Maven Central: HTTP 404\)/);
  });

  test("refuses a jar without a published digest", async () => {
    answers.set(githubJar("0.8.5"), jar());

    await assert.rejects(releases.locate("0.8.5"), /No SHA-256 for 0\.8\.5 on GitHub \(HTTP 404\)/);
  });

  test("installs a download that matches and keeps the proof beside it", async () => {
    answers.set(githubJar("0.8.5"), jar());
    answers.set(`${githubJar("0.8.5")}.sha256`, text(SHA256));
    const target = releases.jarPath(dir, "0.8.5");

    await releases.download(await releases.locate("0.8.5"), target, () => undefined);

    assert.deepStrictEqual(await fs.readFile(target), JAR);
    assert.strictEqual((await fs.readFile(`${target}.sha256`, "utf8")).trim(), SHA256);
    asked.length = 0;
    assert.strictEqual(await releases.verifyInstalled("0.8.5", target), true);
    assert.deepStrictEqual(asked, [], "a jar with its proof is not checked again");
  });

  test("does not install a download that does not match", async () => {
    answers.set(githubJar("0.8.5"), jar());
    const target = releases.jarPath(dir, "0.8.5");
    const wrong: releases.Release = {
      version: "0.8.5",
      url: githubJar("0.8.5"),
      from: "GitHub",
      sha256: "0".repeat(64),
    };

    await assert.rejects(releases.download(wrong, target, () => undefined), /does not match the SHA-256 GitHub publishes/);
    assert.deepStrictEqual(await fs.readdir(path.dirname(target)), []);
  });

  test("does not install when the download fails", async () => {
    answers.set(githubJar("0.8.5"), () => new Response(null, { status: 502 }));
    const target = releases.jarPath(dir, "0.8.5");
    const release: releases.Release = {
      version: "0.8.5",
      url: githubJar("0.8.5"),
      from: "GitHub",
      sha256: SHA256,
    };

    await assert.rejects(releases.download(release, target, () => undefined), /Download of 0\.8\.5: HTTP 502/);
    assert.deepStrictEqual(await releases.installedVersions(dir), []);
  });
});
