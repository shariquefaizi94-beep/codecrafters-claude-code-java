import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AgentTest {
    /** Runs the agent against a server that fails the first {@code failures} calls, and returns the call count. */
    private static int callsMade(int status, int failures, boolean expectSuccess) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            boolean fail = calls.incrementAndGet() <= failures;
            byte[] body = (fail ? "{}" : "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"done\"}}]}").getBytes();
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Retry-After", "0");
            exchange.sendResponseHeaders(fail ? status : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            Agent agent = new Agent(url, "key", "model", Skills.discover(Path.of("no-such-folder")), null);
            ArrayNode messages = new ObjectMapper().createArrayNode();
            Agent.addMessage(messages, "user", "hi");
            if (expectSuccess) {
                assertEquals("done", agent.run(messages, false));
            } else {
                assertThrows(RuntimeException.class, () -> agent.run(messages, false));
            }
            return calls.get();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesRateLimitsAndServerErrors() throws Exception {
        assertEquals(3, callsMade(429, 2, true));
        assertEquals(2, callsMade(503, 1, true));
    }

    @Test
    void givesUpAfterFourAttempts() throws Exception {
        assertEquals(4, callsMade(429, 100, false));
    }

    @Test
    void doesNotRetryOtherErrors() throws Exception {
        assertEquals(1, callsMade(401, 100, false));
    }

    @Test
    void retryDelayBacksOffAndIsCapped() {
        assertEquals(1, Agent.retryDelaySeconds("", 1));
        assertEquals(4, Agent.retryDelaySeconds("", 3));
        assertEquals(7, Agent.retryDelaySeconds("7", 1));
        assertEquals(30, Agent.retryDelaySeconds("3600", 1));
    }
}
