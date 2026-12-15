import { execFile } from "node:child_process";
import { createHash } from "node:crypto";
import { createReadStream, createWriteStream } from "node:fs";
import * as fs from "node:fs/promises";
import * as path from "node:path";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import type { ReadableStream as WebReadableStream } from "node:stream/web";

/**
 * Where the server comes from: the Spring Boot executable jar of the Admin UI
 * app — the same artifact the JavaFX launcher
 * (mc-clients/javafx/mc-server-control) installs. It serves the REST API the
 * chat uses and the Admin UI for LLM configs and agents.
 *
 * The jar is an asset of the server's GitHub release `v<version>`. The
 * releases up to 0.8.4 were published before that: their jar lies on Maven
 * Central only, which is therefore still asked for a version GitHub has no
 * jar for.
 */
const APP = "mc-agent-admin-ui-app";
const CENTRAL = `https://repo1.maven.org/maven2/ai/mindconnect/${APP}`;
const GITHUB_DOWNLOADS = "https://github.com/mindconnect-ai/mindconnect/releases/download";
/** Asked for the list only. Unauthenticated: 60 calls an hour per address. */
const GITHUB_RELEASES = "https://api.github.com/repos/mindconnect-ai/mindconnect/releases";
const GITHUB_HEADERS = { Accept: "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28" };

export const MIN_JAVA = 21;

/** One release's jar: where it is, and the digest published beside it, which it has to match. */
export interface Release {
  version: string;
  url: string;
  from: "GitHub" | "Maven Central";
  /** In bytes, when the source says. */
  size?: number;
  sha256: string;
}

/** What the Releases API says about one release, cut down to what is read. */
interface GitHubRelease {
  tag_name: string;
  draft: boolean;
  prerelease: boolean;
  assets: { name: string }[];
}

/** The newest release. */
export async function latestVersion(): Promise<string> {
  const [newest] = await listVersions();
  if (!newest) throw new Error("No release found, neither on GitHub nor on Maven Central.");
  return newest;
}

/**
 * Every release, newest first: the ones whose GitHub release carries the jar
 * and the ones Maven Central lists. One source failing leaves the other's
 * list; only both failing is an error.
 */
export async function listVersions(): Promise<string[]> {
  const [github, central] = await Promise.allSettled([githubVersions(), centralVersions()]);
  if (github.status === "rejected" && central.status === "rejected") throw central.reason;
  const versions = new Set<string>();
  for (const source of [github, central]) {
    if (source.status === "fulfilled") source.value.forEach((v) => versions.add(v));
  }
  return [...versions].sort(newestFirst);
}

async function githubVersions(): Promise<string[]> {
  const res = await fetch(`${GITHUB_RELEASES}?per_page=100`, { headers: GITHUB_HEADERS });
  if (!res.ok) throw new Error(`GitHub releases: HTTP ${res.status}`);
  const releases = (await res.json()) as GitHubRelease[];
  return releases
    .filter((r) => !r.draft && !r.prerelease && r.tag_name.startsWith("v"))
    .map((r) => ({ version: r.tag_name.slice(1), assets: r.assets }))
    .filter((r) => r.assets.some((a) => a.name === jarName(r.version)))
    .map((r) => r.version);
}

async function centralVersions(): Promise<string[]> {
  const res = await fetch(`${CENTRAL}/maven-metadata.xml`);
  if (!res.ok) throw new Error(`Maven Central metadata: HTTP ${res.status}`);
  const xml = await res.text();
  return [...xml.matchAll(/<version>([^<]+)<\/version>/g)].map((m) => m[1]);
}

/** The releases already downloaded, newest first. */
export async function installedVersions(serverDir: string): Promise<string[]> {
  const dirs = await fs.readdir(path.join(serverDir, "releases")).catch(() => [] as string[]);
  return dirs.sort(newestFirst);
}

function newestFirst(a: string, b: string): number {
  return b.localeCompare(a, undefined, { numeric: true });
}

function jarName(version: string): string {
  return `${APP}-${version}-exec.jar`;
}

export function jarPath(serverDir: string, version: string): string {
  return path.join(serverDir, "releases", version, jarName(version));
}

/**
 * Where the jar of one version is: on its GitHub release when that carries
 * it, else on Maven Central. Throws when neither has it, and when the one
 * that has it publishes no `.sha256` beside it — a jar that cannot be checked
 * is not installed.
 */
export async function locate(version: string): Promise<Release> {
  const name = jarName(version);
  const sources = [
    { from: "GitHub", url: `${GITHUB_DOWNLOADS}/${encodeURIComponent(`v${version}`)}/${name}` },
    { from: "Maven Central", url: `${CENTRAL}/${encodeURIComponent(version)}/${name}` },
  ] as const;
  const missing: string[] = [];
  for (const { from, url } of sources) {
    const head = await fetch(url, { method: "HEAD" });
    if (!head.ok) {
      missing.push(`${from}: HTTP ${head.status}`);
      continue;
    }
    const length = Number(head.headers.get("content-length"));
    return {
      version,
      url,
      from,
      size: Number.isFinite(length) && length > 0 ? length : undefined,
      sha256: await publishedSha256(version, url, from),
    };
  }
  throw new Error(`Release ${version} not found (${missing.join("; ")}).`);
}

/**
 * Downloads the jar to a temporary name and renames it when complete, so an
 * interrupted download never looks installed. The digest its source publishes
 * is checked before the rename — a jar that does not match is never run — and
 * kept next to the jar as the proof it was checked.
 */
export async function download(
  release: Release,
  target: string,
  onProgress: (received: number, total?: number) => void,
  signal?: AbortSignal,
): Promise<void> {
  const { version } = release;
  const res = await fetch(release.url, { signal });
  if (!res.ok || !res.body) throw new Error(`Download of ${version}: HTTP ${res.status}`);
  const hash = createHash("sha256");
  const total = Number(res.headers.get("content-length")) || release.size;
  await fs.mkdir(path.dirname(target), { recursive: true });
  const partial = `${target}.part`;
  let received = 0;
  const body = Readable.fromWeb(res.body as WebReadableStream<Uint8Array>);
  body.on("data", (chunk: Buffer) => {
    hash.update(chunk);
    received += chunk.length;
    onProgress(received, total);
  });
  try {
    await pipeline(body, createWriteStream(partial));
    const actual = hash.digest("hex");
    if (actual !== release.sha256) {
      throw new Error(`The downloaded ${version} does not match the SHA-256 ${release.from} publishes — not installed.`);
    }
    await fs.writeFile(checksumFile(target), `${actual}\n`);
    await fs.rename(partial, target);
  } catch (e) {
    await fs.rm(partial, { force: true });
    throw e;
  }
}

/**
 * The java binary to run the server with: the configured home, then
 * JAVA_HOME, then the PATH — whichever first reports version 21 or newer.
 */
export async function resolveJava(configuredHome: string): Promise<string> {
  const exe = process.platform === "win32" ? "java.exe" : "java";
  const candidates = [
    configuredHome && path.join(configuredHome, "bin", exe),
    process.env.JAVA_HOME && path.join(process.env.JAVA_HOME, "bin", exe),
    exe,
  ].filter((c): c is string => !!c);
  const found: string[] = [];
  for (const candidate of candidates) {
    const major = await javaMajor(candidate);
    if (major === undefined) continue;
    if (major >= MIN_JAVA) return candidate;
    found.push(`${candidate} (Java ${major})`);
  }
  throw new Error(
    `The MindConnect server needs Java ${MIN_JAVA} or newer`
      + (found.length ? `; found only ${found.join(", ")}` : "; none found")
      + ". Install one (e.g. Temurin 21) or set mindconnect.server.javaHome.",
  );
}

function javaMajor(binary: string): Promise<number | undefined> {
  return new Promise((resolve) => {
    // java -version writes to stderr: `openjdk version "21.0.4" …` / `java version "1.8.0_…"`
    execFile(binary, ["-version"], { timeout: 10_000 }, (err, _stdout, stderr) => {
      if (err) return resolve(undefined);
      const match = /version "(\d+)(?:\.(\d+))?/.exec(stderr);
      if (!match) return resolve(undefined);
      const first = Number(match[1]);
      resolve(first === 1 ? Number(match[2]) : first);
    });
  });
}

/**
 * Checks a jar that was downloaded before checksums were verified (it has no
 * checksum file yet) against the digest its source publishes. Returns false
 * on a mismatch; throws when the source cannot be reached, so the caller
 * decides.
 */
export async function verifyInstalled(version: string, jar: string): Promise<boolean> {
  // `.sha512` is the proof this extension left up to 1.5.0, when Central's SHA-512 was the check.
  for (const proof of [checksumFile(jar), `${jar}.sha512`]) {
    if (await fs.access(proof).then(() => true, () => false)) return true;
  }
  const { sha256 } = await locate(version);
  const hash = createHash("sha256");
  await pipeline(createReadStream(jar), hash);
  const actual = hash.digest("hex");
  if (actual !== sha256) return false;
  await fs.writeFile(checksumFile(jar), `${actual}\n`);
  return true;
}

function checksumFile(jar: string): string {
  return `${jar}.sha256`;
}

/** The hex digest from the `.sha256` beside a jar (which may carry a file name after it). */
async function publishedSha256(version: string, jarUrl: string, from: string): Promise<string> {
  const res = await fetch(`${jarUrl}.sha256`);
  if (!res.ok) throw new Error(`No SHA-256 for ${version} on ${from} (HTTP ${res.status}) — not installed.`);
  const digest = (await res.text()).trim().split(/\s+/)[0].toLowerCase();
  if (!/^[0-9a-f]{64}$/.test(digest)) throw new Error(`The SHA-256 ${from} publishes for ${version} is unreadable.`);
  return digest;
}
