package ai.mindconnect.agent.chat;

import ai.mindconnect.agent.chat.ApiClient.ServerVersion;
import ai.mindconnect.agent.chat.ApiClient.UnsupportedServerException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What the chat makes of a server's answer to {@code GET /api/version}: one
 * it can talk to, one from before 0.9 (with and without sign-in), one that
 * is ahead of it, none at all.
 */
class ApiClientServerCheckTest {

    private static final String VERSION = "/api/version";
    private static final String AGENTS = "/api/agents";
    private static final String TOO_OLD = "This server is older than MindConnect 0.9. "
            + "This client needs 0.9 or newer. "
            + "The clients that work with this server are version 1.5.0:";
    private static final String OLD_CLIENT = "https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0";

    private HttpServer server;
    /** Path → what is answered there; a path nobody put answers 404, as a server before 0.9 does. */
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private final List<String> asked = new CopyOnWriteArrayList<>();

    private record Answer(int status, String body) {}

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            asked.add(path);
            Answer answer = answers.getOrDefault(path, new Answer(404, ""));
            byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(answer.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        answers.put(AGENTS, new Answer(200, """
                [{"id": "a1", "definition": {"name": "Poet", "description": "Writes poems"}, "status": "ACTIVE"}]
                """));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private ApiClient client() {
        return new ApiClient("http://127.0.0.1:" + server.getAddress().getPort(), "user");
    }

    @Test
    void aServerThatSpeaksThisApiTellsItsVersionAndIsTalkedTo() throws Exception {
        answers.put(VERSION, new Answer(200, "{\"version\": \"0.9.0\", \"api\": 2}"));

        assertThat(client().serverVersion()).isEqualTo(new ServerVersion("0.9.0", 2));
        asked.clear();
        assertThat(client().listAgents()).singleElement()
                .satisfies(agent -> assertThat(agent.name()).isEqualTo("Poet"));
        assertThat(asked).as("the version is asked before the agents").containsExactly(VERSION, AGENTS);
    }

    @Test
    void aServerWithoutTheAddressIsOneBefore09AndIsNotAskedFurther() {
        assertThatThrownBy(() -> client().listAgents())
                .isInstanceOfSatisfying(UnsupportedServerException.class, refused -> {
                    assertThat(refused).hasMessage(TOO_OLD);
                    assertThat(refused.link()).isEqualTo(OLD_CLIENT);
                });
        assertThat(asked).containsExactly(VERSION);
    }

    @Test
    void anOldServerBehindASignInIsOneBefore09Too() {
        // What 0.8.4 answers to any /api address asked without credentials.
        answers.put(VERSION, new Answer(401, ""));

        assertThatThrownBy(() -> client().listAgents())
                .isInstanceOfSatisfying(UnsupportedServerException.class, refused -> {
                    assertThat(refused).hasMessage(TOO_OLD);
                    assertThat(refused.link()).isEqualTo(OLD_CLIENT);
                });
    }

    @Test
    void aServerAheadOfThisClientSaysTheClientIsTheOldOne() {
        answers.put(VERSION, new Answer(200, "{\"version\": \"1.2.0\", \"api\": 3}"));

        assertThatThrownBy(() -> client().listAgents())
                .isInstanceOfSatisfying(UnsupportedServerException.class, refused -> {
                    assertThat(refused).hasMessage("This server is MindConnect 1.2.0 and speaks a newer "
                            + "API than this client. Update the client:");
                    assertThat(refused.link())
                            .isEqualTo("https://github.com/mindconnect-ai/mc-clients/releases/latest");
                });
    }

    @Test
    void theSignInOfAServerItCouldOtherwiseTalkToIsNamed() {
        answers.put(VERSION, new Answer(200, "{\"version\": \"0.9.0\", \"api\": 2}"));
        for (int refusal : new int[] {401, 403}) {
            answers.put(AGENTS, new Answer(refusal, ""));

            assertThatThrownBy(() -> client().listAgents())
                    .isInstanceOfSatisfying(UnsupportedServerException.class, refused -> {
                        assertThat(refused).hasMessageContaining("sign-in");
                        assertThat(refused.link()).isNull();
                    });
        }
    }

    @Test
    void noServerAtAllIsAnOrdinaryFailureTheChatRetries() {
        ApiClient nobody = client();
        server.stop(0);

        assertThatThrownBy(nobody::listAgents)
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(UnsupportedServerException.class);
    }

    @Test
    void aFailingServerOrSomethingElseIsNotTakenForAnOldOne() {
        for (Answer answer : List.of(new Answer(500, ""), new Answer(200, "<html>a proxy</html>"),
                new Answer(200, "{}"))) {
            answers.put(VERSION, answer);

            assertThatThrownBy(() -> client().listAgents())
                    .isInstanceOf(IOException.class)
                    .isNotInstanceOf(UnsupportedServerException.class);
        }
    }
}
