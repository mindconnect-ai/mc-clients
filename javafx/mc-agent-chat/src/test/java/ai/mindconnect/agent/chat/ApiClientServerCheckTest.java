package ai.mindconnect.agent.chat;

import ai.mindconnect.agent.chat.ApiClient.UnsupportedServerException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What the chat makes of the first answer of a server: one it can talk to,
 * one from before the API changed, one behind a sign-in, none at all.
 */
class ApiClientServerCheckTest {

    /** The agent list as a server up to 0.8.4 answers it. */
    private static final String OLD = """
            [{"id": "a1", "name": "Poet", "description": "Writes poems", "status": "ACTIVE"}]
            """;
    /** The agent list as the servers after 0.8.4 answer it. */
    private static final String NEW = """
            [{"id": "a1", "definition": {"name": "Poet", "description": "Writes poems"}, "status": "ACTIVE"}]
            """;

    private HttpServer server;
    private volatile int status = 200;
    private volatile String body = "[]";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/agents", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private ApiClient client() {
        return new ApiClient("http://127.0.0.1:" + server.getAddress().getPort(), "user");
    }

    @Test
    void aServerAfterTheChangeIsTalkedTo() throws Exception {
        body = NEW;

        assertThat(client().listAgents()).singleElement()
                .satisfies(agent -> assertThat(agent.name()).isEqualTo("Poet"));
    }

    @Test
    void anOldServerIsRefusedWithTheClientThatWorksWithIt() {
        body = OLD;

        assertThatThrownBy(() -> client().listAgents())
                .isInstanceOfSatisfying(UnsupportedServerException.class, refused -> {
                    assertThat(refused).hasMessage("This server is MindConnect 0.8.4 or older. "
                            + "This client needs a newer server. "
                            + "The clients that work with this server are version 1.5.0:");
                    assertThat(refused.link())
                            .isEqualTo("https://github.com/mindconnect-ai/mc-clients/releases/tag/v1.5.0");
                });
    }

    @Test
    void aServerBehindASignInIsNotTakenForAnOldOne() {
        for (int refusal : new int[] {401, 403}) {
            status = refusal;
            body = "";

            assertThatThrownBy(() -> client().listAgents())
                    .isInstanceOfSatisfying(UnsupportedServerException.class, refused -> {
                        assertThat(refused).hasMessageContaining("sign-in");
                        assertThat(refused.link()).isNull();
                    });
        }
    }

    @Test
    void aServerWithoutAgentsPasses() throws Exception {
        assertThat(client().listAgents()).isEmpty();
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
    void aServerThatFailsIsNotTakenForAnOldOne() {
        status = 500;
        body = "";

        assertThatThrownBy(() -> client().listAgents())
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(UnsupportedServerException.class);
    }
}
