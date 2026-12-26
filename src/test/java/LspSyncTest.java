import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the whole program against one fake server that plays both the model and the language server. */
class LspSyncTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;

    private static String toolCall(String name, ObjectNode args) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode message = root.putArray("choices").addObject().putObject("message").put("role", "assistant");
        message.putArray("tool_calls").addObject().put("id", "1").put("type", "function")
                .putObject("function").put("name", name).put("arguments", args.toString());
        return root.toString();
    }

    @Test
    void bashEditsAndDeletionsReachTheLanguageServer() throws Exception {
        Path file = dir.resolve("a.py");
        List<String> replies = List.of(
                toolCall("Write", MAPPER.createObjectNode().put("file_path", "a.py").put("content", "one")),
                toolCall("Bash", MAPPER.createObjectNode().put("command", "printf two > a.py")),
                toolCall("Bash", MAPPER.createObjectNode().put("command", "true")),
                toolCall("Bash", MAPPER.createObjectNode().put("command", "rm a.py")),
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"done\"}}]}");
        AtomicInteger next = new AtomicInteger();
        List<JsonNode> notifications = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            JsonNode request = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            String reply = switch (exchange.getRequestURI().getPath()) {
                case "/chat/completions" -> replies.get(next.getAndIncrement());
                case "/lsp/configuration" -> "{\"extensionToLanguage\":{\".py\":\"python\"}}";
                case "/lsp/notifications" -> "{\"cursor\":0,\"notifications\":[]}";
                default -> {
                    notifications.add(request);
                    yield "null";
                }
            };
            byte[] body = reply.getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            ProcessBuilder builder = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(), "--enable-preview",
                    "-cp", System.getProperty("java.class.path"), "Main", "-p", "go")
                    .directory(dir.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(dir.resolve("log.txt").toFile());
            builder.environment().put("OPENROUTER_API_KEY", "key");
            builder.environment().put("OPENROUTER_BASE_URL", url);
            builder.environment().put("CODECRAFTERS_LSP_URL", url + "/lsp");
            Process process = builder.start();
            assertTrue(process.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), Files.readString(dir.resolve("log.txt")));
        } finally {
            server.stop(0);
        }

        assertEquals(List.of("textDocument/didOpen", "textDocument/didChange", "textDocument/didClose"),
                notifications.stream().map(n -> n.path("method").asText()).toList());
        JsonNode change = notifications.get(1).path("params");
        assertEquals("two", change.at("/contentChanges/0/text").asText());
        assertEquals(2, change.at("/textDocument/version").asInt());
        assertFalse(Files.exists(file));
    }
}
