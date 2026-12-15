package ai.mindconnect.agent.servercontrol;

import ai.mindconnect.agent.servercontrol.ServerReleases.ServerRelease;
import ai.mindconnect.agent.servercontrol.ServerReleases.Source;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The release list and the download against one local HTTP server that
 * stands in for the three addresses: the GitHub Releases API, GitHub's
 * release downloads and Maven Central.
 */
class ServerReleasesTest {

    private static final byte[] JAR = "the executable jar".getBytes(StandardCharsets.UTF_8);
    private static final String CENTRAL_METADATA = """
            <metadata><versioning><versions>
              <version>0.8.3</version><version>0.8.4</version><version>0.8.5</version>
            </versions></versioning></metadata>
            """;

    @TempDir
    Path dir;

    private HttpServer server;
    private String base;
    private ServerReleases releases;
    /** Path → what is answered there; a path nobody put answers 404. */
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private final List<String> asked = new CopyOnWriteArrayList<>();

    private record Answer(int status, byte[] body) {}

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            asked.add(path);
            Answer answer = answers.getOrDefault(path, new Answer(404, new byte[0]));
            exchange.sendResponseHeaders(answer.status(), answer.body().length == 0 ? -1 : answer.body().length);
            if (answer.body().length > 0) exchange.getResponseBody().write(answer.body());
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        releases = new ServerReleases(new ServerHome(dir),
                base + "/central", base + "/api/releases", base + "/download/");
        put("/central/maven-metadata.xml", CENTRAL_METADATA);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void aReleaseWithTheJarOnGitHubIsListedFromThereTheOlderOnesFromCentral() throws Exception {
        put("/api/releases", api());

        List<ServerRelease> listed = releases.releases();

        assertThat(listed).extracting(ServerRelease::version).containsExactly("0.8.5", "0.8.4", "0.8.3");
        assertThat(listed).extracting(ServerRelease::source).containsOnly(Source.RELEASE);
        assertThat(listed.get(0).downloadUrl()).isEqualTo(githubJar("0.8.5"));
        assertThat(listed.get(1).downloadUrl()).isEqualTo(base + centralJar("0.8.4"));
    }

    @Test
    void aSnapshotChannelIsNotARelease() throws Exception {
        put("/api/releases", api());
        put("/download/snapshot/snapshot.txt", "version: 0.8.6-SNAPSHOT\ncommit: abc1234\n");

        assertThat(releases.releases()).extracting(ServerRelease::version).doesNotContain("0.8.6-SNAPSHOT");
        assertThat(releases.snapshots()).extracting(ServerRelease::version).containsExactly("0.8.6-SNAPSHOT");
        assertThat(asked).filteredOn("/api/releases"::equals).as("one API call serves both lists").hasSize(1);
    }

    @Test
    void whileGitHubCannotBeAskedCentralsVersionsAreListedAndLookedForOnGitHubFirst() throws Exception {
        answers.put("/api/releases", new Answer(403, "rate limit exceeded".getBytes(StandardCharsets.UTF_8)));
        answers.put(centralJar("0.8.4"), new Answer(200, JAR));
        put(centralJar("0.8.4") + ".sha256", sha256(JAR));

        List<ServerRelease> listed = releases.releases();
        assertThat(listed).extracting(ServerRelease::version).containsExactly("0.8.5", "0.8.4", "0.8.3");
        ServerRelease old = listed.get(1);
        assertThat(old.downloadUrl()).isEqualTo(githubJar("0.8.4"));

        assertThat(releases.downloadExecJar(old, percent -> { })).isTrue();

        assertThat(asked).containsSubsequence("/download/v0.8.4/" + jarName("0.8.4"), centralJar("0.8.4"));
        assertThat(releases.execJar("0.8.4")).hasBinaryContent(JAR);
    }

    @Test
    void theJarIsInstalledWhenItMatchesTheDigestPublishedBesideIt() throws Exception {
        put("/api/releases", api());
        answers.put("/download/v0.8.5/" + jarName("0.8.5"), new Answer(200, JAR));
        put("/download/v0.8.5/" + jarName("0.8.5") + ".sha256", sha256(JAR) + "  " + jarName("0.8.5") + "\n");

        assertThat(releases.downloadExecJar(releases.releases().get(0), percent -> { })).isTrue();

        assertThat(releases.execJar("0.8.5")).hasBinaryContent(JAR);
        assertThat(asked).doesNotContain(centralJar("0.8.5"));
    }

    @Test
    void aJarThatDoesNotMatchTheDigestIsNotInstalled() throws Exception {
        answers.put("/download/v0.8.5/" + jarName("0.8.5"), new Answer(200, JAR));
        put("/download/v0.8.5/" + jarName("0.8.5") + ".sha256", "0".repeat(64));

        assertThatThrownBy(() -> releases.downloadExecJar(releases.release("0.8.5"), percent -> { }))
                .isInstanceOf(IOException.class).hasMessageContaining("SHA-256");

        assertThat(dir).isEmptyDirectory();
    }

    @Test
    void aSnapshotJarHasNoDigestBesideItAndIsTakenAsItComes() throws Exception {
        put("/download/snapshot/snapshot.txt", "version: 0.8.6-SNAPSHOT\n");
        answers.put("/download/snapshot/" + jarName("0.8.6-SNAPSHOT"), new Answer(200, JAR));

        assertThat(releases.downloadExecJar(releases.snapshot().orElseThrow(), percent -> { })).isTrue();

        assertThat(releases.execJar("0.8.6-SNAPSHOT")).hasBinaryContent(JAR);
    }

    @Test
    void aFailedDownloadIsReportedAndLeavesNothingBehind() throws Exception {
        answers.put("/download/v0.8.5/" + jarName("0.8.5"), new Answer(500, new byte[0]));

        assertThatThrownBy(() -> releases.downloadExecJar(releases.release("0.8.5"), percent -> { }))
                .isInstanceOf(IOException.class).hasMessageContaining("answered 500");

        assertThat(dir).isEmptyDirectory();
        assertThat(releases.isInstalled("0.8.5")).isFalse();
    }

    @Test
    void aVersionWithNoJarAnywhereIsLeftToTheMavenFallback() throws Exception {
        assertThat(releases.downloadExecJar(releases.release("0.0.2"), percent -> { })).isFalse();

        assertThat(asked).containsExactly("/download/v0.0.2/" + jarName("0.0.2"), centralJar("0.0.2"));
        assertThat(dir).isEmptyDirectory();
    }

    @Test
    void aVersionResolvedIntoLibStartsWithTheMainClassItsJarHolds() throws Exception {
        libJar("0.8.4", "ai/mindconnect/adminui/AdminUiApplication.class");
        libJar("0.8.5", "ai/mindconnect/agent/admin/AdminUiApplication.class");
        libJar("0.1.0", "some/Other.class");

        assertThat(releases.mainClass("0.8.4")).isEqualTo("ai.mindconnect.adminui.AdminUiApplication");
        assertThat(releases.mainClass("0.8.5")).isEqualTo("ai.mindconnect.agent.admin.AdminUiApplication");
        assertThatThrownBy(() -> releases.mainClass("0.1.0"))
                .isInstanceOf(IOException.class).hasMessageContaining("none of the main classes");
    }

    private void libJar(String version, String entry) throws IOException {
        Path jar = Files.createDirectories(releases.libDir(version))
                .resolve(ServerReleases.APP + "-" + version + ".jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new java.util.zip.ZipEntry(entry));
            zip.closeEntry();
        }
    }

    // ── what the stand-in answers ─────────────────────────────────────────

    /**
     * The Releases API as GitHub answers it, cut down to what is read: 0.8.5
     * with its jars attached, 0.8.4 from before jars were attached, a draft,
     * and main's snapshot channel.
     */
    private static String api() {
        return """
                [
                  {"tag_name": "v0.9.0", "draft": true, "prerelease": false, "assets": [{"name": "%s"}]},
                  {"tag_name": "v0.8.5", "draft": false, "prerelease": false, "body": "notes", "assets": [
                    {"name": "mc-agent-cli-0.8.5-exec.jar"}, {"name": "%s"}, {"name": "%s.sha256"}]},
                  {"tag_name": "snapshot", "draft": false, "prerelease": true, "assets": [
                    {"name": "%s"}, {"name": "snapshot.txt"}]},
                  {"tag_name": "v0.8.4", "draft": false, "prerelease": false, "assets": []}
                ]
                """.formatted(jarName("0.9.0"), jarName("0.8.5"), jarName("0.8.5"), jarName("0.8.6-SNAPSHOT"));
    }

    private void put(String path, String body) {
        answers.put(path, new Answer(200, body.getBytes(StandardCharsets.UTF_8)));
    }

    private String githubJar(String version) {
        return base + "/download/v" + version + "/" + jarName(version);
    }

    private static String centralJar(String version) {
        return "/central/" + version + "/" + jarName(version);
    }

    private static String jarName(String version) {
        return ServerReleases.APP + "-" + version + "-exec.jar";
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
