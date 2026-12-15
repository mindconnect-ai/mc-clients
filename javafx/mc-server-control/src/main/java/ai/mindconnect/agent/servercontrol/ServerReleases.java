package ai.mindconnect.agent.servercontrol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which server builds exist, and how to get one onto disk. Three sources
 * feed the catalog: the releases; the rolling snapshot pre-releases on
 * GitHub — one channel per branch, {@code main}'s being the development
 * build proper; and the local Maven repository, where {@code mvn install} in
 * a server checkout leaves its builds.
 *
 * <p>A release's executable jar is an asset of its GitHub release
 * {@code v<version>}. The releases up to 0.8.4 were published before that:
 * their jar lies on Maven Central only, which is therefore still asked for
 * the versions GitHub has no jar for.
 *
 * <p>Preferred delivery either way is the Spring Boot executable jar
 * (classifier {@code exec}). Releases published before that jar existed have
 * none; for those the fallback resolves the runtime classpath with a local
 * Maven installation into {@code lib-<version>/}, the same trick the shell
 * scripts use.
 */
public final class ServerReleases {

    public static final String GROUP_PATH = "ai/mindconnect";
    public static final String APP = "mc-agent-admin-ui-app";

    /**
     * The class the server starts with, newest home first: it moved packages
     * after 0.8.4. Only a start from {@code lib-<version>/} has to name it —
     * an executable jar knows its own.
     */
    private static final List<String> MAIN_CLASSES = List.of(
            "ai.mindconnect.agent.admin.AdminUiApplication",
            "ai.mindconnect.adminui.AdminUiApplication");

    /**
     * The last server release that speaks the old REST API. The chat of these
     * clients talks to the servers after it only — from {@link #FIRST_SERVER} on.
     */
    public static final String LAST_OLD_SERVER = "0.8.4";
    public static final String FIRST_SERVER = "0.9";
    /** The last release of these clients that talks to the servers up to {@link #LAST_OLD_SERVER}. */
    public static final String CLIENT_FOR_OLD_SERVERS = "1.5.0";
    public static final String CLIENT_FOR_OLD_SERVERS_URL =
            "https://github.com/mindconnect-ai/mc-clients/releases/tag/v" + CLIENT_FOR_OLD_SERVERS;
    /** Where the newest release of these clients is. */
    public static final String NEWEST_CLIENT_URL =
            "https://github.com/mindconnect-ai/mc-clients/releases/latest";

    /**
     * The tag {@code main}'s snapshot is published under. Every other branch
     * gets {@code snapshot-<slug>}, the slug being the branch name with
     * {@code /} and upper case folded to {@code -}.
     */
    public static final String MAIN_SNAPSHOT_TAG = "snapshot";

    private static final String CENTRAL = "https://repo1.maven.org/maven2/" + GROUP_PATH + "/" + APP;
    private static final String GITHUB_REPO = "mindconnect-ai/mindconnect";

    /**
     * Where the releases and the snapshot channels are listed, with the
     * assets each carries. The workflow publishes each branch's channel on
     * its own, so two branches can finish at the same moment — an index file
     * they both wrote would lose one of them; the Releases API has no such
     * race. Unauthenticated calls get 60 per hour, ample for a launcher; when
     * that runs out (403), or the API is otherwise unreachable, the catalog
     * falls back to {@code main}'s channel and the versions Central lists.
     */
    private static final String RELEASES_API =
            "https://api.github.com/repos/" + GITHUB_REPO + "/releases?per_page=100";

    /**
     * Base of every tag's assets: {@code <DOWNLOADS><tag>/…}. The assets
     * carry the version in their name, so the file on disk says which build
     * it is — for a snapshot channel the version to ask for stands in
     * {@code snapshot.txt}, one per channel.
     */
    private static final String DOWNLOADS = "https://github.com/" + GITHUB_REPO + "/releases/download/";

    /** How long one answer of the Releases API serves the lists drawn from it. */
    private static final Duration LISTING_AGE = Duration.ofMinutes(1);

    /**
     * The local Maven repository — what was built or fetched on this machine.
     * {@code maven.repo.local} is the property Maven itself honours.
     */
    private static final Path LOCAL_REPO = Path.of(System.getProperty("maven.repo.local",
            Path.of(System.getProperty("user.home"), ".m2", "repository").toString()));

    /**
     * Where the server jar carries its changelog — the repository's
     * CHANGELOG.md, packaged as a resource since mindconnect
     * feature/changelog-in-jar. Spring Boot's repackaging keeps META-INF at
     * the root, so the plain jar and the exec jar hold it at the same path.
     */
    private static final List<String> JAR_CHANGELOG = List.of("META-INF/CHANGELOG.md");

    private static final DateTimeFormatter MINUTE_UTC =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm'Z'").withZone(ZoneOffset.UTC);
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final Pattern VERSION_TAG = Pattern.compile("<version>([^<]+)</version>");
    private static final Pattern FIELD = Pattern.compile("(?m)^(\\w+):\\s*(.+)$");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Where a build comes from. */
    public enum Source { RELEASE, SNAPSHOT, LOCAL }

    /**
     * One installable server build.
     *
     * @param version     the Maven version — also the name of the local jar
     * @param source      which of the three sources it came from
     * @param downloadUrl the executable jar — https for the remote sources, a
     *                    {@code file:} URI for the local repository — or null
     *                    when only Maven resolution reaches it
     * @param detail      what to show beside the state — commit and build time for a snapshot
     * @param branch      the branch a snapshot was built from; null for a release
     */
    public record ServerRelease(String version, Source source, String downloadUrl, String detail,
                                String branch) {}

    /**
     * What the Releases API said: the snapshot channels, and the versions of
     * the releases that carry their executable jar — both in the order
     * listed, newest first.
     */
    private record Listing(List<String> snapshotTags, List<String> releasesWithJar, boolean answered,
                           Instant at) {

        static Listing unanswered() {
            return new Listing(List.of(MAIN_SNAPSHOT_TAG), List.of(), false, Instant.now());
        }
    }

    /** What one channel's {@code snapshot.txt} says. */
    private record Snapshot(String tag, String version, String commit, String branch, String built) {

        boolean isMain() {
            return MAIN_SNAPSHOT_TAG.equals(tag);
        }

        ServerRelease toRelease(String downloads) {
            String when = shortUtc(built);
            String detail = commit == null ? when
                    : when == null ? commit : commit + " · " + when;
            return new ServerRelease(version, Source.SNAPSHOT,
                    downloads + tag + "/" + execJarName(version), detail, branch);
        }
    }

    /**
     * {@code 2026-09-03T15:12Z} → {@code 09-03 15:12}: the year is noise in a
     * list of rolling builds, and the table has to fit beside the version.
     * Anything not in that shape is passed through.
     */
    static String shortUtc(String isoMinute) {
        if (isoMinute == null) return null;
        return isoMinute.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}Z?")
                ? isoMinute.substring(5, 16).replace('T', ' ')
                : isoMinute;
    }

    /** Release-note bodies by tag, as the Releases API handed them over — the fallback changelog. */
    private final Map<String, String> releaseNotes = new ConcurrentHashMap<>();

    private final ServerHome home;
    private final String central;
    private final String releasesApi;
    private final String downloads;
    private volatile Listing listing;
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(TIMEOUT)
            .build();

    public ServerReleases(ServerHome home) {
        this(home, CENTRAL, RELEASES_API, DOWNLOADS);
    }

    /** With the three addresses spelled out — for a test that stands in for them. */
    ServerReleases(ServerHome home, String central, String releasesApi, String downloads) {
        this.home = home;
        this.central = central;
        this.releasesApi = releasesApi;
        this.downloads = downloads;
    }

    /**
     * Everything installable, snapshots first, then the releases, then the
     * local builds — each group in its own order, see {@link #snapshots()},
     * {@link #releases()} and {@link #local()}.
     */
    public List<ServerRelease> catalog() throws IOException, InterruptedException {
        List<ServerRelease> catalog = new ArrayList<>(snapshots());
        catalog.addAll(releases());
        catalog.addAll(local());
        return catalog;
    }

    /**
     * The releases, newest first: those whose GitHub release carries the
     * executable jar, then the versions only Maven Central lists — the ones
     * up to 0.8.4. While GitHub cannot be asked, which of Central's versions
     * it has a jar for is unknown; those are then looked for on GitHub first,
     * see {@link #release(String)}.
     */
    public List<ServerRelease> releases() throws IOException, InterruptedException {
        Listing listing = listing();
        List<ServerRelease> releases = new ArrayList<>();
        for (String version : listing.releasesWithJar()) releases.add(release(version));
        for (String version : centralVersions()) {
            if (listing.releasesWithJar().contains(version)) continue;
            releases.add(listing.answered()
                    ? new ServerRelease(version, Source.RELEASE, centralJar(version), null, null)
                    : release(version));
        }
        return releases;
    }

    /**
     * The release of a version nobody has listed: its jar is taken to be on
     * GitHub, where every release from 0.8.5 on has it. Should it not be
     * there, {@link #downloadExecJar} asks Maven Central.
     */
    public ServerRelease release(String version) {
        return new ServerRelease(version, Source.RELEASE,
                downloads + "v" + version + "/" + execJarName(version), null, null);
    }

    private String centralJar(String version) {
        return central + "/" + version + "/" + execJarName(version);
    }

    private static String execJarName(String version) {
        return APP + "-" + version + "-exec.jar";
    }

    /**
     * The snapshot channels: {@code main}'s first, then the branches newest
     * build first. An unreachable channel is left out rather than thrown —
     * the list is still usable without it.
     */
    public List<ServerRelease> snapshots() {
        List<Snapshot> snapshots = new ArrayList<>();
        for (String tag : snapshotChannels()) {
            readSnapshot(tag).ifPresent(snapshots::add);
        }
        snapshots.sort(Comparator.comparing((Snapshot s) -> !s.isMain())
                .thenComparing(s -> s.built() == null ? "" : s.built(), Comparator.reverseOrder()));
        List<ServerRelease> releases = new ArrayList<>();
        for (Snapshot snapshot : snapshots) releases.add(snapshot.toRelease(downloads));
        return releases;
    }

    /** A build in the local Maven repository. */
    private record LocalBuild(String version, Path jar, boolean exec, Instant built) {

        ServerRelease toRelease() {
            String detail = (exec ? "exec jar" : "classpath via Maven") + " · "
                    + shortUtc(MINUTE_UTC.format(built));
            return new ServerRelease(version, Source.LOCAL,
                    exec ? jar.toUri().toString() : null, detail, null);
        }
    }

    /**
     * The server builds in the local Maven repository, newest first — every
     * version directory holding a jar of the app. The executable jar is
     * installed by copying it; a version with only the plain jar is
     * resolved with Maven, which works offline when the dependencies are
     * there too. A directory with nothing but a pom was never built here and
     * is skipped.
     */
    public List<ServerRelease> local() throws IOException {
        Path dir = LOCAL_REPO.resolve(GROUP_PATH).resolve(APP);
        if (!Files.isDirectory(dir)) return List.of();
        List<LocalBuild> builds = new ArrayList<>();
        try (var versions = Files.list(dir)) {
            for (Path versionDir : (Iterable<Path>) versions::iterator) {
                if (!Files.isDirectory(versionDir)) continue;
                String version = versionDir.getFileName().toString();
                Path exec = versionDir.resolve(execJarName(version));
                Path plain = versionDir.resolve(APP + "-" + version + ".jar");
                Path jar = Files.exists(exec) ? exec : Files.exists(plain) ? plain : null;
                if (jar == null) continue;
                builds.add(new LocalBuild(version, jar, jar == exec,
                        Files.getLastModifiedTime(jar).toInstant()));
            }
        }
        builds.sort(Comparator.comparing(LocalBuild::built).reversed());
        List<ServerRelease> releases = new ArrayList<>();
        for (LocalBuild build : builds) releases.add(build.toRelease());
        return releases;
    }

    /** All released versions on Central, newest first. */
    public List<String> centralVersions() throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(central + "/maven-metadata.xml")).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Maven Central answered " + response.statusCode());
        }
        List<String> versions = new ArrayList<>();
        Matcher m = VERSION_TAG.matcher(response.body());
        while (m.find()) versions.add(m.group(1));
        java.util.Collections.reverse(versions);
        return versions;
    }

    /**
     * The tags of all snapshot channels, in the order the API lists them:
     * every pre-release tagged {@code snapshot} or {@code snapshot-<slug>}.
     * When the API cannot be asked — offline, rate-limited, or answering
     * something that is not JSON — the answer is {@code main}'s channel
     * alone, which is what the launcher knew before branch channels existed.
     */
    public List<String> snapshotChannels() {
        return listing().snapshotTags();
    }

    /**
     * One answer of the Releases API serves the snapshot list and the release
     * list alike, and both again for a minute — a refresh of the catalog is
     * one of the 60 calls an hour, not one per list.
     */
    private Listing listing() {
        Listing known = listing;
        if (known != null && known.at().plus(LISTING_AGE).isAfter(Instant.now())) return known;
        Listing asked = askListing();
        if (asked.answered()) listing = asked;
        return asked;
    }

    private Listing askListing() {
        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(releasesApi))
                            .header("Accept", "application/vnd.github+json")
                            .header("X-GitHub-Api-Version", "2022-11-28")
                            .timeout(TIMEOUT)
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return Listing.unanswered();

            List<String> tags = new ArrayList<>();
            List<String> releasesWithJar = new ArrayList<>();
            for (JsonNode release : JSON.readTree(response.body())) {
                String tag = release.path("tag_name").asText("");
                String body = release.path("body").asText("");
                if (!tag.isBlank() && !body.isBlank()) releaseNotes.put(tag, body);
                if (release.path("draft").asBoolean(false)) continue;
                if (release.path("prerelease").asBoolean(false)) {
                    if (tag.equals(MAIN_SNAPSHOT_TAG) || tag.startsWith(MAIN_SNAPSHOT_TAG + "-")) {
                        tags.add(tag);
                    }
                } else if (tag.startsWith("v")) {
                    // A release is tagged v<version>; the ones from 0.8.5 on
                    // carry the executable jar of that version.
                    String version = tag.substring(1);
                    for (JsonNode asset : release.path("assets")) {
                        if (execJarName(version).equals(asset.path("name").asText())) {
                            releasesWithJar.add(version);
                        }
                    }
                }
            }
            return new Listing(List.copyOf(tags), List.copyOf(releasesWithJar), true, Instant.now());
        } catch (IOException | RuntimeException unreachable) {
            return Listing.unanswered();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Listing.unanswered();
        }
    }

    /**
     * The current development build of {@code main}, read off its channel's
     * {@code snapshot.txt}. Empty when the channel is unreachable or was
     * never filled — that is a normal state, not an error, so it is not
     * thrown.
     */
    public Optional<ServerRelease> snapshot() {
        return snapshot(MAIN_SNAPSHOT_TAG);
    }

    /**
     * The build one snapshot channel currently carries, read off its
     * {@code snapshot.txt} (version, commit, branch, build time). Empty when
     * the file is missing — a channel whose branch was deleted, or a run that
     * was interrupted before the upload — or the channel is unreachable.
     */
    public Optional<ServerRelease> snapshot(String tag) {
        return readSnapshot(tag).map(snapshot -> snapshot.toRelease(downloads));
    }

    private Optional<Snapshot> readSnapshot(String tag) {
        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(downloads + tag + "/snapshot.txt"))
                            .timeout(TIMEOUT)
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return Optional.empty();

            String version = null;
            String commit = null;
            String branch = null;
            String built = null;
            Matcher m = FIELD.matcher(response.body());
            while (m.find()) {
                switch (m.group(1)) {
                    case "version" -> version = m.group(2).trim();
                    case "commit" -> commit = m.group(2).trim();
                    case "branch" -> branch = m.group(2).trim();
                    case "built" -> built = m.group(2).trim();
                    default -> { }
                }
            }
            if (version == null || version.isBlank()) return Optional.empty();
            return Optional.of(new Snapshot(tag, version, commit, branch, built));
        } catch (IOException offline) {
            return Optional.empty();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    /**
     * What this build changes, for a click on its row. First choice is the
     * changelog inside the jar — exact for the build, readable offline, and
     * for a branch build the {@code [Unreleased]} section is the description
     * of the very fix one installs it to try. Only a jar on disk can be read:
     * the installed one, or a local-repository one before it is installed.
     * Without a jar, or with a jar from before the changelog was packaged,
     * the release note GitHub attached to the tag stands in — the Releases
     * API delivered those together with the channel list. Empty when
     * neither exists.
     */
    public Optional<String> changelog(ServerRelease release) {
        for (Path jar : jarsOnDisk(release)) {
            String text = readEntry(jar, JAR_CHANGELOG);
            if (text != null) return Optional.of(section(text, release.version()));
        }
        String tag = tagFor(release);
        return Optional.ofNullable(tag == null ? null : releaseNotes.get(tag));
    }

    private List<Path> jarsOnDisk(ServerRelease release) {
        List<Path> jars = new ArrayList<>();
        if (Files.exists(execJar(release.version()))) jars.add(execJar(release.version()));
        if (release.downloadUrl() != null && release.downloadUrl().startsWith("file:")) {
            jars.add(Path.of(URI.create(release.downloadUrl())));
        }
        return jars;
    }

    private static String readEntry(Path jar, List<String> names) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (String name : names) {
                ZipEntry entry = zip.getEntry(name);
                if (entry != null) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    }
                }
            }
        } catch (IOException unreadable) {
            // a half-written or foreign jar — the fallback below still applies
        }
        return null;
    }

    /** The GitHub tag whose release note describes this build, or null for a local build. */
    private String tagFor(ServerRelease release) {
        return switch (release.source()) {
            case RELEASE -> "v" + release.version();
            case SNAPSHOT -> {
                String url = release.downloadUrl();
                if (url == null || !url.startsWith(downloads)) yield null;
                String rest = url.substring(downloads.length());
                yield rest.substring(0, rest.indexOf('/'));
            }
            case LOCAL -> null;
        };
    }

    /**
     * The one section of a Keep-a-Changelog file that belongs to this build:
     * {@code ## [<version>]} for a release, {@code ## [Unreleased]} for a
     * snapshot — what the branch has changed and not released yet. When the
     * section is missing or empty that is said in a line rather than showing
     * a different version's news.
     */
    static String section(String changelog, String version) {
        String heading = version.endsWith("-SNAPSHOT") ? "## [Unreleased]" : "## [" + version + "]";
        String out = between(changelog, heading);
        // The release workflow renames [Unreleased] to the version before it
        // builds the jar, so a release normally finds its own heading. A
        // release built by hand has not been renamed - then [Unreleased] is
        // the section that was about to become it.
        if (out.isEmpty() && !version.endsWith("-SNAPSHOT")) {
            heading = "## [Unreleased]";
            out = between(changelog, heading);
        }
        if (out.isEmpty()) return heading + "\n\nNo such section in the changelog this build carries.";
        if (out.lines().skip(1).allMatch(String::isBlank)) {
            return out.strip() + "\n\nNo entries — nothing is written up for this build yet.";
        }
        return out.strip();
    }

    /** The heading line and everything up to the next version heading; empty when absent. */
    private static String between(String changelog, String heading) {
        StringBuilder out = new StringBuilder();
        boolean inside = false;
        for (String line : changelog.split("\\R")) {
            if (line.startsWith(heading)) {
                inside = true;
                out.append(line).append('\n');
            } else if (inside && line.startsWith("## [")) {
                break;
            } else if (inside) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    public Path execJar(String version) {
        return home.dir().resolve(execJarName(version));
    }

    public Path libDir(String version) {
        return home.dir().resolve("lib-" + version);
    }

    /**
     * The main class of a version resolved into {@code lib-<version>/}: the
     * one of {@link #MAIN_CLASSES} the app's jar there holds.
     */
    public String mainClass(String version) throws IOException {
        Path app = libDir(version).resolve(APP + "-" + version + ".jar");
        try (ZipFile zip = new ZipFile(app.toFile())) {
            for (String name : MAIN_CLASSES) {
                if (zip.getEntry(name.replace('.', '/') + ".class") != null) return name;
            }
        }
        throw new IOException(app + " holds none of the main classes this launcher knows: "
                + String.join(", ", MAIN_CLASSES));
    }

    /** True when this version can be started without touching the network. */
    public boolean isInstalled(String version) {
        return Files.exists(execJar(version)) || Files.isDirectory(libDir(version));
    }

    /**
     * Downloads the executable jar of one build; reports progress in percent.
     * A release that is not where it was looked for is asked for on Maven
     * Central, where the ones up to 0.8.4 lie. Returns false when there is no
     * jar to be had — a release from before the {@code exec} classifier
     * existed; the caller then decides about the Maven fallback.
     *
     * <p>The jar is written beside its final name and moved there only when it
     * is complete and matches the {@code .sha256} published beside it, so a
     * broken download never looks installed. The releases have that file, on
     * GitHub and on Central; a snapshot channel has none and is taken as it
     * comes.
     *
     * <p>An already-present file of the same name is overwritten on purpose: a
     * snapshot keeps its version while the build behind it moves on, so
     * "download" has to mean "fetch again". Branch snapshots carry the branch
     * in their version, so channels never overwrite each other.
     */
    public boolean downloadExecJar(ServerRelease release, IntConsumer percent)
            throws IOException, InterruptedException {
        if (release.downloadUrl() == null) return false;
        URI uri = URI.create(release.downloadUrl());
        Path target = execJar(release.version());
        if ("file".equals(uri.getScheme())) {
            // The local repository: a copy, not a download.
            Files.copy(Path.of(uri), target, StandardCopyOption.REPLACE_EXISTING);
            percent.accept(100);
            return true;
        }
        if (fetch(uri, target, percent)) return true;
        String onCentral = centralJar(release.version());
        return release.source() == Source.RELEASE && !onCentral.equals(release.downloadUrl())
                && fetch(URI.create(onCentral), target, percent);
    }

    /** False when the address answers 404; any other failure is thrown. */
    private boolean fetch(URI uri, Path target, IntConsumer percent)
            throws IOException, InterruptedException {
        HttpResponse<InputStream> response = http.send(
                HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            if (response.statusCode() == 404) return false;
            throw new IOException(uri + " answered " + response.statusCode());
        }
        long total = response.headers().firstValueAsLong("content-length").orElse(-1);
        String sha256;
        try {
            sha256 = publishedSha256(uri);
        } catch (IOException | InterruptedException | RuntimeException e) {
            response.body().close();
            throw e;
        }
        MessageDigest digest = sha256();
        Path part = target.resolveSibling(target.getFileName() + ".part");
        try {
            try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                long done = 0;
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    done += read;
                    if (total > 0) percent.accept((int) (done * 100 / total));
                }
            }
            if (sha256 != null && !sha256.equalsIgnoreCase(HexFormat.of().formatHex(digest.digest()))) {
                throw new IOException(uri + " does not match the SHA-256 published beside it"
                        + " — not installed.");
            }
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
        percent.accept(100);
        return true;
    }

    /**
     * The hex digest in the {@code .sha256} beside a jar (a file name may
     * follow it, as {@code sha256sum} writes it); null when there is no such
     * file.
     */
    private String publishedSha256(URI jar) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(jar + ".sha256")).timeout(TIMEOUT).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 404) return null;
        if (response.statusCode() != 200) {
            throw new IOException(jar + ".sha256 answered " + response.statusCode());
        }
        return response.body().strip().split("\\s+")[0];
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java runtime has SHA-256
        }
    }

    /**
     * Fallback: resolve the runtime classpath with a local {@code mvn} into
     * {@code lib-<version>/}. Maven's own output is streamed to {@code output}
     * so the UI can show what is happening.
     */
    public void resolveWithMaven(String version, Consumer<String> output)
            throws IOException, InterruptedException {
        Path mvn = findMaven();
        if (mvn == null) {
            throw new IOException("No executable jar for this version and no local Maven found — "
                    + "install Maven (brew install maven / winget install Apache.Maven) and retry.");
        }
        Path pom = home.dir().resolve("resolve-pom.xml");
        Files.writeString(pom, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>local</groupId><artifactId>resolve</artifactId><version>1</version>
                  <packaging>pom</packaging>
                  <dependencies>
                    <dependency>
                      <groupId>ai.mindconnect</groupId>
                      <artifactId>%s</artifactId>
                      <version>%s</version>
                    </dependency>
                  </dependencies>
                </project>
                """.formatted(APP, version));
        Files.createDirectories(libDir(version));
        Process process = new ProcessBuilder(mvn.toString(), "-B", "-f", pom.toString(),
                "dependency:copy-dependencies",
                "-DincludeScope=runtime",
                "-DoutputDirectory=" + libDir(version))
                .redirectErrorStream(true)
                .start();
        try (var reader = process.inputReader()) {
            reader.lines().forEach(output);
        }
        if (process.waitFor() != 0) {
            throw new IOException("Maven dependency resolution failed — see the log above.");
        }
    }

    private static Path findMaven() {
        String pathVar = System.getenv("PATH");
        if (pathVar == null) return null;
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        for (String entry : pathVar.split(java.io.File.pathSeparator)) {
            Path candidate = Path.of(entry).resolve(windows ? "mvn.cmd" : "mvn");
            if (Files.isExecutable(candidate)) return candidate;
        }
        return null;
    }
}
