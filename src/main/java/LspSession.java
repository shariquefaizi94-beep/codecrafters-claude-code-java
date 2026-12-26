import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Keeps the language server's view of files current and turns its replies into tool results. */
final class LspSession {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path CWD = Path.of("").toAbsolutePath().normalize();

    private record Diagnostic(int line, int character, String message) {}

    private final LSPClient client;
    private final Map<String, Integer> openDocVersions = new LinkedHashMap<>();
    private final Map<String, Set<Diagnostic>> lastShownDiagnostics = new LinkedHashMap<>();
    private long notificationCursor = 0;

    LspSession(LSPClient client) {
        this.client = client;
    }

    void syncWrittenFile(Path path, String content) throws Exception {
        String languageId = languageIdFor(path);
        if (languageId == null) {
            return;
        }
        String uri = toUri(path);
        Integer currentVersion = openDocVersions.get(uri);
        if (currentVersion == null) {
            didOpen(uri, languageId, content);
            return;
        }
        int nextVersion = currentVersion + 1;
        ObjectNode payload = payload("textDocument/didChange");
        ObjectNode params = payload.withObject("/params");
        params.putObject("textDocument").put("uri", uri).put("version", nextVersion);
        params.putArray("contentChanges").addObject().put("text", content);
        send("notify", payload);
        openDocVersions.put(uri, nextVersion);
    }

    String goToDefinition(String filePath, int line, int character) throws Exception {
        JsonNode result = requestAt("textDocument/definition", filePath, line, character, false);
        if (result.isNull() || (result.isArray() && result.isEmpty())) {
            return "No definition found";
        }
        // The server may answer with one location or a list of them.
        Iterable<JsonNode> locations = result.isArray() ? result : List.of(result);
        List<String> lines = new ArrayList<>();
        for (JsonNode location : locations) {
            lines.add("Defined in " + relativePath(location) + ":" + startPosition(location));
        }
        return String.join("\n", lines);
    }

    String findReferences(String filePath, int line, int character) throws Exception {
        JsonNode result = requestAt("textDocument/references", filePath, line, character, true);
        if (!result.isArray() || result.isEmpty()) {
            return "No references found";
        }

        Map<String, List<String>> byFile = new LinkedHashMap<>();
        for (JsonNode location : result) {
            byFile.computeIfAbsent(relativePath(location), k -> new ArrayList<>())
                    .add("Line " + startPosition(location));
        }

        StringBuilder sb = new StringBuilder("Found ")
                .append(count(result.size(), "reference"))
                .append(" across ")
                .append(count(byFile.size(), "file"))
                .append(":\n");
        byFile.forEach((file, positions) -> {
            sb.append("\n").append(file).append(":\n");
            positions.forEach(position -> sb.append("  ").append(position).append("\n"));
        });
        return sb.toString().stripTrailing();
    }

    /** Adds diagnostics the model has not seen yet to the most recent tool result. */
    void appendNewDiagnosticsToLatestToolMessage(ArrayNode messages) {
        ObjectNode toolMessage = latestToolMessage(messages);
        if (toolMessage == null) {
            return;
        }
        try {
            String report = formatDiagnostics(newDiagnostics());
            if (report == null) {
                return;
            }
            String existing = toolMessage.path("content").asText("");
            toolMessage.put("content", existing.isEmpty() ? report : existing + "\n\n" + report);
        } catch (Exception e) {
            System.err.println("[lsp] failed to poll notifications: " + e.getMessage());
        }
    }

    private static ObjectNode latestToolMessage(ArrayNode messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("tool".equals(messages.get(i).path("role").asText())) {
                return (ObjectNode) messages.get(i);
            }
        }
        return null;
    }

    /** Polls the server and returns, per file, the diagnostics that were not there last time. */
    private Map<String, List<Diagnostic>> newDiagnostics() throws Exception {
        ObjectNode request = MAPPER.createObjectNode()
                .put("after", notificationCursor)
                .put("timeoutMs", 0);
        JsonNode response = MAPPER.readTree(send("notifications", request));
        if (response.hasNonNull("cursor")) {
            notificationCursor = response.get("cursor").asLong();
        }

        // A later notification for the same file replaces an earlier one.
        Map<String, Set<Diagnostic>> current = new LinkedHashMap<>();
        for (JsonNode notification : response.path("notifications")) {
            if (!"textDocument/publishDiagnostics".equals(notification.path("method").asText())) {
                continue;
            }
            JsonNode params = notification.path("params");
            String rawUri = params.path("uri").asText("");
            if (rawUri.isEmpty()) {
                continue;
            }
            String uri = normalizeUri(rawUri);
            // Skip results computed for an older version of the document.
            if (params.hasNonNull("version")) {
                Integer sentVersion = openDocVersions.get(uri);
                if (sentVersion == null || params.get("version").asInt() != sentVersion) {
                    continue;
                }
            }

            Set<Diagnostic> diagnostics = new LinkedHashSet<>();
            for (JsonNode diagnostic : params.path("diagnostics")) {
                JsonNode start = diagnostic.path("range").path("start");
                diagnostics.add(new Diagnostic(
                        start.path("line").asInt() + 1,
                        start.path("character").asInt() + 1,
                        diagnostic.path("message").asText("")));
            }
            current.put(uri, diagnostics);
        }

        Map<String, List<Diagnostic>> added = new LinkedHashMap<>();
        current.forEach((uri, diagnostics) -> {
            Set<Diagnostic> previous = lastShownDiagnostics.getOrDefault(uri, Set.of());
            List<Diagnostic> fresh = diagnostics.stream().filter(d -> !previous.contains(d)).toList();
            if (!fresh.isEmpty()) {
                added.put(toRelativePath(uri), fresh);
            }
            lastShownDiagnostics.put(uri, diagnostics);
        });
        return added;
    }

    private static String formatDiagnostics(Map<String, List<Diagnostic>> byFile) {
        if (byFile.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("<new-diagnostics>The following new diagnostic issues were detected:\n");
        byFile.forEach((file, diagnostics) -> {
            sb.append("\n").append(file).append(":\n");
            for (Diagnostic d : diagnostics) {
                sb.append("  [Line ").append(d.line()).append(":").append(d.character()).append("] ")
                        .append(d.message()).append("\n");
            }
        });
        return sb.toString().stripTrailing() + "</new-diagnostics>";
    }

    /** Opens the file if needed, then asks about the symbol at a one-based position. */
    private JsonNode requestAt(String method, String filePath, int line, int character,
            boolean includeDeclaration) throws Exception {
        Path path = CWD.resolve(filePath).toAbsolutePath().normalize();
        ensureDocumentOpen(path);

        ObjectNode payload = payload(method);
        ObjectNode params = payload.withObject("/params");
        params.putObject("textDocument").put("uri", toUri(path));
        params.putObject("position").put("line", line - 1).put("character", character - 1);
        if (includeDeclaration) {
            params.putObject("context").put("includeDeclaration", true);
        }
        return MAPPER.readTree(send("request", payload));
    }

    private void ensureDocumentOpen(Path path) throws Exception {
        String uri = toUri(path);
        if (openDocVersions.containsKey(uri)) {
            return;
        }
        String languageId = languageIdFor(path);
        if (languageId == null) {
            throw new IllegalArgumentException("Unsupported file extension for LSP: " + path);
        }
        didOpen(uri, languageId, Files.readString(path, StandardCharsets.UTF_8));
    }

    private void didOpen(String uri, String languageId, String text) throws Exception {
        ObjectNode payload = payload("textDocument/didOpen");
        payload.withObject("/params").putObject("textDocument")
                .put("uri", uri)
                .put("languageId", languageId)
                .put("version", 1)
                .put("text", text);
        send("notify", payload);
        openDocVersions.put(uri, 1);
    }

    private static ObjectNode payload(String method) {
        return MAPPER.createObjectNode().put("method", method);
    }

    private String send(String action, ObjectNode payload) throws Exception {
        return client.call(action, MAPPER.writeValueAsString(payload));
    }

    private String languageIdFor(Path path) {
        String fileName = path.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || client.extensionToLanguage == null) {
            return null;
        }
        return client.extensionToLanguage.get(fileName.substring(dot));
    }

    private static String toUri(Path path) {
        return path.toAbsolutePath().normalize().toUri().toString();
    }

    /** Rewrites a server URI into the same form we send, so map lookups match. */
    private static String normalizeUri(String uri) {
        try {
            return toUri(Path.of(URI.create(uri)));
        } catch (Exception e) {
            return uri;
        }
    }

    /** Path relative to the working directory when inside it, absolute otherwise. */
    private static String toRelativePath(String uri) {
        try {
            Path path = Path.of(URI.create(uri)).toAbsolutePath().normalize();
            Path shown = path.startsWith(CWD) ? CWD.relativize(path) : path;
            return shown.toString().replace('\\', '/');
        } catch (Exception e) {
            return uri;
        }
    }

    private static String relativePath(JsonNode location) {
        return toRelativePath(location.path("uri").asText(""));
    }

    /** A location's start as one-based "line:character". */
    private static String startPosition(JsonNode location) {
        JsonNode start = location.path("range").path("start");
        return (start.path("line").asInt() + 1) + ":" + (start.path("character").asInt() + 1);
    }

    private static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }
}
