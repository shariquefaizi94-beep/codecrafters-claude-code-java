import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class Main {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    private static final int MAX_ITERATIONS = 50;
    private static final Pattern ARG_INDEX_PATTERN = Pattern.compile("\\$ARGUMENTS\\[(\\d+)]");
    private static final Pattern SHORTHAND_ARG_PATTERN = Pattern.compile("\\$(\\d+)(?!\\d)");
    private static final Path CWD = Path.of("").toAbsolutePath().normalize();

    private record Skill(String folderName, String name, String description, String context, String body, Path dir) {}
    private record DiagnosticKey(int line1, int char1, String message) {}

    private static final class LspSession {
        final LSPClient client;
        final Map<String, Integer> openDocVersions = new LinkedHashMap<>();
        final Map<String, Set<DiagnosticKey>> lastShownDiagnostics = new LinkedHashMap<>();
        long notificationCursor = 0;

        LspSession(LSPClient client) {
            this.client = client;
        }

        String toCanonicalUri(Path path) {
            return path.toAbsolutePath().normalize().toUri().toString();
        }

        String normalizeUri(String rawUri) {
            try {
                return Path.of(URI.create(rawUri)).toAbsolutePath().normalize().toUri().toString();
            } catch (Exception e) {
                return rawUri;
            }
        }

        String toRelativePath(String uri) {
            try {
                Path p = Path.of(URI.create(uri)).toAbsolutePath().normalize();
                if (p.startsWith(CWD)) {
                    return CWD.relativize(p).toString().replace('\\', '/');
                }
                return p.toString().replace('\\', '/');
            } catch (Exception e) {
                return uri;
            }
        }

        String languageIdFor(Path path) {
            String fileName = path.getFileName().toString();
            int dot = fileName.lastIndexOf('.');
            if (dot < 0) {
                return null;
            }
            String ext = fileName.substring(dot);
            return client.extensionToLanguage != null ? client.extensionToLanguage.get(ext) : null;
        }

        void ensureDocumentOpen(Path absPath) throws Exception {
            String uri = toCanonicalUri(absPath);
            if (openDocVersions.containsKey(uri)) {
                return;
            }
            String languageId = languageIdFor(absPath);
            if (languageId == null) {
                throw new IllegalArgumentException("Unsupported file extension for LSP: " + absPath);
            }
            String text = Files.readString(absPath, StandardCharsets.UTF_8);

            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("method", "textDocument/didOpen");
            ObjectNode td = payload.putObject("params").putObject("textDocument");
            td.put("uri", uri);
            td.put("languageId", languageId);
            td.put("version", 1);
            td.put("text", text);

            client.call("notify", MAPPER.writeValueAsString(payload));
            openDocVersions.put(uri, 1);
        }

        void syncWrittenFile(Path absPath, String content) throws Exception {
            String languageId = languageIdFor(absPath);
            if (languageId == null) {
                return;
            }
            String uri = toCanonicalUri(absPath);
            Integer currentVersion = openDocVersions.get(uri);
            if (currentVersion == null) {
                ObjectNode payload = MAPPER.createObjectNode();
                payload.put("method", "textDocument/didOpen");
                ObjectNode td = payload.putObject("params").putObject("textDocument");
                td.put("uri", uri);
                td.put("languageId", languageId);
                td.put("version", 1);
                td.put("text", content);

                client.call("notify", MAPPER.writeValueAsString(payload));
                openDocVersions.put(uri, 1);
            } else {
                int nextVersion = currentVersion + 1;
                ObjectNode payload = MAPPER.createObjectNode();
                payload.put("method", "textDocument/didChange");
                ObjectNode params = payload.putObject("params");
                ObjectNode td = params.putObject("textDocument");
                td.put("uri", uri);
                td.put("version", nextVersion);
                params.putArray("contentChanges").addObject().put("text", content);

                client.call("notify", MAPPER.writeValueAsString(payload));
                openDocVersions.put(uri, nextVersion);
            }
        }

        String goToDefinition(String filePath, int line1, int char1) throws Exception {
            Path absPath = CWD.resolve(filePath).toAbsolutePath().normalize();
            ensureDocumentOpen(absPath);
            String uri = toCanonicalUri(absPath);

            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("method", "textDocument/definition");
            ObjectNode params = payload.putObject("params");
            params.putObject("textDocument").put("uri", uri);
            ObjectNode pos = params.putObject("position");
            pos.put("line", line1 - 1);
            pos.put("character", char1 - 1);

            String responseText = client.call("request", MAPPER.writeValueAsString(payload));
            JsonNode result = MAPPER.readTree(responseText);
            if (result == null || result.isNull()) {
                return "No definition found";
            }
            if (result.isArray()) {
                if (result.isEmpty()) {
                    return "No definition found";
                }
                List<String> defs = new ArrayList<>();
                for (JsonNode loc : result) {
                    String defUri = loc.path("uri").asText("");
                    int defLine = loc.path("range").path("start").path("line").asInt() + 1;
                    int defChar = loc.path("range").path("start").path("character").asInt() + 1;
                    defs.add("Defined in " + toRelativePath(defUri) + ":" + defLine + ":" + defChar);
                }
                return String.join("\n", defs);
            }
            String defUri = result.path("uri").asText("");
            int defLine = result.path("range").path("start").path("line").asInt() + 1;
            int defChar = result.path("range").path("start").path("character").asInt() + 1;
            return "Defined in " + toRelativePath(defUri) + ":" + defLine + ":" + defChar;
        }

        String findReferences(String filePath, int line1, int char1) throws Exception {
            Path absPath = CWD.resolve(filePath).toAbsolutePath().normalize();
            ensureDocumentOpen(absPath);
            String uri = toCanonicalUri(absPath);

            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("method", "textDocument/references");
            ObjectNode params = payload.putObject("params");
            params.putObject("textDocument").put("uri", uri);
            ObjectNode pos = params.putObject("position");
            pos.put("line", line1 - 1);
            pos.put("character", char1 - 1);
            params.putObject("context").put("includeDeclaration", true);

            String responseText = client.call("request", MAPPER.writeValueAsString(payload));
            JsonNode result = MAPPER.readTree(responseText);
            if (result == null || !result.isArray() || result.isEmpty()) {
                return "No references found";
            }

            Map<String, List<String>> grouped = new LinkedHashMap<>();
            int total = 0;
            for (JsonNode loc : result) {
                String refUri = loc.path("uri").asText("");
                String rel = toRelativePath(refUri);
                int refLine = loc.path("range").path("start").path("line").asInt() + 1;
                int refChar = loc.path("range").path("start").path("character").asInt() + 1;
                grouped.computeIfAbsent(rel, k -> new ArrayList<>())
                        .add("Line " + refLine + ":" + refChar);
                total++;
            }

            StringBuilder sb = new StringBuilder();
            sb.append("Found ").append(total).append(" reference")
                    .append(total == 1 ? "" : "s")
                    .append(" across ").append(grouped.size()).append(" file")
                    .append(grouped.size() == 1 ? "" : "s").append(":\n");
            for (Map.Entry<String, List<String>> entry : grouped.entrySet()) {
                sb.append("\n").append(entry.getKey()).append(":\n");
                for (String lineInfo : entry.getValue()) {
                    sb.append("  ").append(lineInfo).append("\n");
                }
            }
            return sb.toString().stripTrailing();
        }

        void appendNewDiagnosticsToLatestToolMessage(ArrayNode messages) {
            int latestToolIdx = -1;
            for (int i = messages.size() - 1; i >= 0; i--) {
                if ("tool".equals(messages.get(i).path("role").asText())) {
                    latestToolIdx = i;
                    break;
                }
            }
            if (latestToolIdx < 0) {
                return;
            }

            try {
                ObjectNode req = MAPPER.createObjectNode();
                req.put("after", notificationCursor);
                req.put("timeoutMs", 0);
                String respText = client.call("notifications", MAPPER.writeValueAsString(req));
                JsonNode resp = MAPPER.readTree(respText);
                if (resp.has("cursor") && !resp.get("cursor").isNull()) {
                    notificationCursor = resp.get("cursor").asLong();
                }

                JsonNode notifications = resp.path("notifications");
                if (!notifications.isArray() || notifications.isEmpty()) {
                    return;
                }

                Map<String, Set<DiagnosticKey>> batchCurrent = new LinkedHashMap<>();
                for (JsonNode notif : notifications) {
                    if (!"textDocument/publishDiagnostics".equals(notif.path("method").asText())) {
                        continue;
                    }
                    JsonNode params = notif.path("params");
                    String rawUri = params.path("uri").asText("");
                    if (rawUri.isEmpty()) {
                        continue;
                    }
                    String normUri = normalizeUri(rawUri);

                    if (params.has("version") && !params.get("version").isNull()) {
                        int msgVersion = params.get("version").asInt();
                        Integer lastSentVersion = openDocVersions.get(normUri);
                        if (lastSentVersion == null || msgVersion != lastSentVersion) {
                            continue;
                        }
                    }

                    Set<DiagnosticKey> currentSet = new LinkedHashSet<>();
                    JsonNode diags = params.path("diagnostics");
                    if (diags.isArray()) {
                        for (JsonNode diag : diags) {
                            int l = diag.path("range").path("start").path("line").asInt() + 1;
                            int c = diag.path("range").path("start").path("character").asInt() + 1;
                            String msg = diag.path("message").asText("");
                            currentSet.add(new DiagnosticKey(l, c, msg));
                        }
                    }
                    batchCurrent.put(normUri, currentSet);
                }

                Map<String, List<DiagnosticKey>> newByFile = new LinkedHashMap<>();
                for (Map.Entry<String, Set<DiagnosticKey>> entry : batchCurrent.entrySet()) {
                    String normUri = entry.getKey();
                    Set<DiagnosticKey> currentSet = entry.getValue();
                    Set<DiagnosticKey> prevSet = lastShownDiagnostics.getOrDefault(normUri, Set.of());

                    List<DiagnosticKey> added = new ArrayList<>();
                    for (DiagnosticKey key : currentSet) {
                        if (!prevSet.contains(key)) {
                            added.add(key);
                        }
                    }
                    if (!added.isEmpty()) {
                        newByFile.put(toRelativePath(normUri), added);
                    }
                    lastShownDiagnostics.put(normUri, currentSet);
                }

                if (newByFile.isEmpty()) {
                    return;
                }

                StringBuilder sb = new StringBuilder();
                sb.append("<new-diagnostics>The following new diagnostic issues were detected:\n");
                for (Map.Entry<String, List<DiagnosticKey>> entry : newByFile.entrySet()) {
                    sb.append("\n").append(entry.getKey()).append(":\n");
                    for (DiagnosticKey d : entry.getValue()) {
                        sb.append("  [Line ").append(d.line1()).append(":").append(d.char1()).append("] ")
                                .append(d.message()).append("\n");
                    }
                }
                String diagBlock = sb.toString().stripTrailing() + "</new-diagnostics>";

                ObjectNode toolMsg = (ObjectNode) messages.get(latestToolIdx);
                String existing = toolMsg.path("content").asText("");
                String combined = existing.isEmpty() ? diagBlock : existing + "\n\n" + diagBlock;
                toolMsg.put("content", combined);
            } catch (Exception e) {
                System.err.println("[lsp] failed to poll notifications: " + e.getMessage());
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || !"-p".equals(args[0])) {
            System.err.println("Usage: program -p <prompt>");
            System.exit(1);
        }

        String prompt = args[1];

        String apiKey = System.getenv("OPENROUTER_API_KEY");
        String baseUrl = System.getenv("OPENROUTER_BASE_URL");
        if (baseUrl == null || baseUrl.isEmpty()) {
            baseUrl = "https://openrouter.ai/api/v1";
        }
        String endpoint = baseUrl.replaceAll("/+$", "") + "/chat/completions";

        String model = System.getenv("OPENROUTER_MODEL");
        if (model == null || model.isEmpty()) {
            model = "anthropic/claude-haiku-4.5";
        }

        if (apiKey == null || apiKey.isEmpty()) {
            throw new RuntimeException(
                    "OPENROUTER_API_KEY is not set. CodeCrafters sets it when you run `codecrafters test` or `codecrafters submit`. To run your program directly, set it to your own OpenRouter key.");
        }

        LSPClient lspClient = LSPClient.fromEnvironment();
        LspSession lspSession = null;
        if (lspClient != null) {
            lspSession = new LspSession(lspClient);
            System.err.println("LSP client connected");
        }

        Map<String, Skill> skills = discoverSkills(Path.of(".claude", "skills"));
        boolean hasSkills = !skills.isEmpty();
        boolean hasLsp = lspSession != null;

        ArrayNode mainTools = buildTools(hasSkills, hasLsp);
        ArrayNode messages = MAPPER.createArrayNode();

        String systemPrompt = buildSystemPrompt(skills, hasLsp);
        if (!systemPrompt.isEmpty()) {
            ObjectNode systemMessage = MAPPER.createObjectNode();
            systemMessage.put("role", "system");
            systemMessage.put("content", systemPrompt);
            messages.add(systemMessage);
        }

        List<Skill> invokedSkills = new ArrayList<>();
        String remainingArgs = extractLeadingSkills(prompt, skills, invokedSkills);

        if (!invokedSkills.isEmpty()) {
            for (Skill skill : invokedSkills) {
                String rendered = renderSkillInstructions(skill, remainingArgs);
                ObjectNode userMsg = MAPPER.createObjectNode();
                userMsg.put("role", "user");
                userMsg.put("content", rendered);
                messages.add(userMsg);
            }
        } else {
            ObjectNode userMsg = MAPPER.createObjectNode();
            userMsg.put("role", "user");
            userMsg.put("content", prompt);
            messages.add(userMsg);
        }

        String finalOutput = runAgentLoop(endpoint, apiKey, model, messages, mainTools, skills, lspSession, true);
        System.out.print(finalOutput);
    }

    private static String runAgentLoop(
            String endpoint,
            String apiKey,
            String model,
            ArrayNode messages,
            ArrayNode tools,
            Map<String, Skill> skills,
            LspSession lspSession,
            boolean allowSkillTool
    ) throws Exception {
        for (int iter = 0; iter < MAX_ITERATIONS; iter++) {
            if (lspSession != null) {
                lspSession.appendNewDiagnosticsToLatestToolMessage(messages);
            }

            ObjectNode requestBody = MAPPER.createObjectNode();
            requestBody.put("model", model);
            requestBody.set("messages", messages);
            requestBody.set("tools", tools);

            String responseText = sendChatCompletion(endpoint, apiKey, MAPPER.writeValueAsString(requestBody));
            JsonNode responseJson = MAPPER.readTree(responseText);

            JsonNode choices = responseJson.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new RuntimeException("no choices in response: " + responseText);
            }

            JsonNode message = choices.get(0).path("message");
            ObjectNode assistantMessage = MAPPER.createObjectNode();
            assistantMessage.put("role", message.path("role").asText("assistant"));
            if (message.has("content")) {
                assistantMessage.set("content", message.get("content"));
            } else {
                assistantMessage.putNull("content");
            }
            JsonNode toolCalls = message.get("tool_calls");
            if (toolCalls != null && toolCalls.isArray() && !toolCalls.isEmpty()) {
                assistantMessage.set("tool_calls", toolCalls.deepCopy());
            }
            messages.add(assistantMessage);

            if (toolCalls == null || !toolCalls.isArray() || toolCalls.isEmpty()) {
                JsonNode contentNode = message.get("content");
                return (contentNode != null && !contentNode.isNull()) ? contentNode.asText() : "";
            }

            for (JsonNode toolCall : toolCalls) {
                String toolCallId = toolCall.path("id").asText();
                JsonNode functionNode = toolCall.path("function");
                String functionName = functionNode.path("name").asText();
                String argumentsRaw = functionNode.path("arguments").asText("{}");

                System.err.println("[tool] " + functionName + " args=" + argumentsRaw);
                String result = executeTool(
                        functionName,
                        argumentsRaw,
                        endpoint,
                        apiKey,
                        model,
                        skills,
                        lspSession,
                        allowSkillTool
                );

                ObjectNode toolMessage = MAPPER.createObjectNode();
                toolMessage.put("role", "tool");
                toolMessage.put("tool_call_id", toolCallId);
                toolMessage.put("content", result);
                messages.add(toolMessage);
            }
        }

        throw new RuntimeException("Agent loop exceeded max iterations (" + MAX_ITERATIONS + ")");
    }

    private static Map<String, Skill> discoverSkills(Path skillsRoot) {
        Map<String, Skill> skills = new LinkedHashMap<>();
        if (!Files.isDirectory(skillsRoot)) {
            return skills;
        }
        try (Stream<Path> stream = Files.list(skillsRoot)) {
            List<Path> dirs = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();

            for (Path dir : dirs) {
                Path skillFile = dir.resolve("SKILL.md");
                if (!Files.isRegularFile(skillFile)) {
                    continue;
                }
                String content = Files.readString(skillFile, StandardCharsets.UTF_8);
                Skill parsed = parseSkillFile(dir, content);
                if (parsed != null) {
                    skills.put(parsed.folderName(), parsed);
                }
            }
        } catch (IOException e) {
            System.err.println("[skills] failed to scan " + skillsRoot + ": " + e.getMessage());
        }
        return skills;
    }

    private static Skill parseSkillFile(Path dir, String raw) {
        String folderName = dir.getFileName().toString();
        String normalized = raw.replace("\r\n", "\n");
        String frontmatter = "";
        String body = normalized;

        if (normalized.startsWith("---\n")) {
            int endIdx = normalized.indexOf("\n---\n", 4);
            if (endIdx == -1 && normalized.endsWith("\n---")) {
                endIdx = normalized.length() - 4;
            }
            if (endIdx != -1) {
                frontmatter = normalized.substring(4, endIdx);
                int bodyStart = Math.min(normalized.length(), endIdx + 5);
                body = normalized.substring(bodyStart).stripLeading();
            }
        }

        Map<String, String> meta = parseSimpleYaml(frontmatter);
        String name = meta.getOrDefault("name", folderName).trim();
        if (name.isEmpty()) {
            name = folderName;
        }
        String description = meta.getOrDefault("description", "").trim();
        String context = meta.getOrDefault("context", "").trim();
        return new Skill(folderName, name, description, context, body, dir);
    }

    private static Map<String, String> parseSimpleYaml(String yaml) {
        Map<String, String> result = new LinkedHashMap<>();
        if (yaml == null || yaml.isBlank()) {
            return result;
        }
        String[] lines = yaml.split("\n");
        String currentKey = null;
        StringBuilder blockValue = null;
        boolean folded = false;

        for (String line : lines) {
            if (currentKey != null && (line.startsWith("  ") || line.startsWith("\t") || line.trim().isEmpty())) {
                String trimmed = line.trim();
                if (blockValue.length() > 0) {
                    blockValue.append(folded ? " " : "\n");
                }
                if (!trimmed.isEmpty()) {
                    blockValue.append(trimmed);
                }
                continue;
            }
            if (currentKey != null) {
                result.put(currentKey, blockValue.toString().trim());
                currentKey = null;
                blockValue = null;
            }

            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String val = line.substring(colon + 1).trim();
            if (val.equals("|") || val.equals("|-") || val.equals(">") || val.equals(">-")) {
                currentKey = key;
                folded = val.startsWith(">");
                blockValue = new StringBuilder();
            } else {
                result.put(key, unquoteYaml(val));
            }
        }
        if (currentKey != null) {
            result.put(currentKey, blockValue.toString().trim());
        }
        return result;
    }

    private static String unquoteYaml(String val) {
        if (val.length() >= 2) {
            if ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'"))) {
                return val.substring(1, val.length() - 1);
            }
        }
        return val;
    }

    private static String buildSystemPrompt(Map<String, Skill> skills, boolean hasLsp) {
        List<String> parts = new ArrayList<>();
        if (!skills.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("You have access to the following skills:\n\n");
            for (Skill skill : skills.values()) {
                sb.append("- ").append(skill.name()).append(": ").append(skill.description()).append("\n");
            }
            sb.append("\nIf a skill matches the user's request and its instructions are not already loaded in the conversation, call the Skill tool with its name and follow the instructions it returns.");
            parts.add(sb.toString());
        }
        if (hasLsp) {
            parts.add("You have access to the LSP tool for code navigation (goToDefinition and findReferences). "
                    + "Line and character arguments are one-based (as in an editor), and returned locations are also one-based. "
                    + "Use the Write tool when modifying files so edits are synchronized with the language server. "
                    + "If a tool result includes a <new-diagnostics> section, treat those diagnostics as feedback from the language server and fix any reported issues.");
        }
        return String.join("\n\n", parts);
    }

    private static String extractLeadingSkills(String prompt, Map<String, Skill> skills, List<Skill> outSkills) {
        if (skills.isEmpty() || prompt == null) {
            return prompt == null ? "" : prompt;
        }
        int pos = 0;
        int len = prompt.length();
        while (pos < len) {
            int wsEnd = pos;
            while (wsEnd < len && Character.isWhitespace(prompt.charAt(wsEnd))) {
                wsEnd++;
            }
            if (wsEnd >= len || prompt.charAt(wsEnd) != '/') {
                break;
            }
            int tokenEnd = wsEnd + 1;
            while (tokenEnd < len && !Character.isWhitespace(prompt.charAt(tokenEnd))) {
                tokenEnd++;
            }
            String tokenName = prompt.substring(wsEnd + 1, tokenEnd);
            Skill skill = findSkill(skills, tokenName);
            if (skill == null) {
                break;
            }
            outSkills.add(skill);
            pos = tokenEnd;
            if ("fork".equalsIgnoreCase(skill.context())) {
                break;
            }
        }
        return prompt.substring(pos).stripLeading();
    }

    private static Skill findSkill(Map<String, Skill> skills, String name) {
        Skill byFolder = skills.get(name);
        if (byFolder != null) {
            return byFolder;
        }
        for (Skill skill : skills.values()) {
            if (skill.name().equals(name)) {
                return skill;
            }
        }
        return null;
    }

    private static String substituteArguments(String body, String rawArgs) {
        String fullArgs = rawArgs == null ? "" : rawArgs.trim();
        String[] parts = fullArgs.isEmpty() ? new String[0] : fullArgs.split("\\s+");

        Matcher indexedMatcher = ARG_INDEX_PATTERN.matcher(body);
        StringBuilder sb1 = new StringBuilder();
        while (indexedMatcher.find()) {
            int idx = Integer.parseInt(indexedMatcher.group(1));
            String replacement = (idx >= 0 && idx < parts.length) ? parts[idx] : "";
            indexedMatcher.appendReplacement(sb1, Matcher.quoteReplacement(replacement));
        }
        indexedMatcher.appendTail(sb1);

        String afterFull = sb1.toString().replace("$ARGUMENTS", fullArgs);

        Matcher shortMatcher = SHORTHAND_ARG_PATTERN.matcher(afterFull);
        StringBuilder sb2 = new StringBuilder();
        while (shortMatcher.find()) {
            int idx = Integer.parseInt(shortMatcher.group(1));
            String replacement = (idx >= 0 && idx < parts.length) ? parts[idx] : "";
            shortMatcher.appendReplacement(sb2, Matcher.quoteReplacement(replacement));
        }
        shortMatcher.appendTail(sb2);
        return sb2.toString();
    }

    private static String renderSkillInstructions(Skill skill, String rawArgs) {
        String substituted = substituteArguments(skill.body(), rawArgs);
        String relDir = ".claude/skills/" + skill.folderName();
        return "Skill: " + skill.name() + " (located at " + relDir + ")\n"
                + "Paths in the instructions below are relative to that folder.\n\n"
                + substituted;
    }

    private static ArrayNode buildTools(boolean includeSkillTool, boolean includeLspTool) {
        ArrayNode tools = MAPPER.createArrayNode();

        // Read tool
        ObjectNode readTool = MAPPER.createObjectNode();
        readTool.put("type", "function");
        ObjectNode readFn = readTool.putObject("function");
        readFn.put("name", "Read");
        readFn.put("description", "Read and return the contents of a file");
        ObjectNode readParams = readFn.putObject("parameters");
        readParams.put("type", "object");
        ObjectNode readProps = readParams.putObject("properties");
        ObjectNode readFilePath = readProps.putObject("file_path");
        readFilePath.put("type", "string");
        readFilePath.put("description", "The path to the file to read");
        readParams.putArray("required").add("file_path");
        tools.add(readTool);

        // Write tool
        ObjectNode writeTool = MAPPER.createObjectNode();
        writeTool.put("type", "function");
        ObjectNode writeFn = writeTool.putObject("function");
        writeFn.put("name", "Write");
        writeFn.put("description", "Write content to a file");
        ObjectNode writeParams = writeFn.putObject("parameters");
        writeParams.put("type", "object");
        ObjectNode writeProps = writeParams.putObject("properties");
        ObjectNode writeFilePath = writeProps.putObject("file_path");
        writeFilePath.put("type", "string");
        writeFilePath.put("description", "The path of the file to write to");
        ObjectNode writeContent = writeProps.putObject("content");
        writeContent.put("type", "string");
        writeContent.put("description", "The content to write to the file");
        ArrayNode writeReq = writeParams.putArray("required");
        writeReq.add("file_path");
        writeReq.add("content");
        tools.add(writeTool);

        // Bash tool
        ObjectNode bashTool = MAPPER.createObjectNode();
        bashTool.put("type", "function");
        ObjectNode bashFn = bashTool.putObject("function");
        bashFn.put("name", "Bash");
        bashFn.put("description", "Execute a shell command");
        ObjectNode bashParams = bashFn.putObject("parameters");
        bashParams.put("type", "object");
        ObjectNode bashProps = bashParams.putObject("properties");
        ObjectNode bashCommand = bashProps.putObject("command");
        bashCommand.put("type", "string");
        bashCommand.put("description", "The command to execute");
        bashParams.putArray("required").add("command");
        tools.add(bashTool);

        // Skill tool
        if (includeSkillTool) {
            ObjectNode skillTool = MAPPER.createObjectNode();
            skillTool.put("type", "function");
            ObjectNode skillFn = skillTool.putObject("function");
            skillFn.put("name", "Skill");
            skillFn.put("description", "Load a skill's instructions into the conversation");
            ObjectNode skillParams = skillFn.putObject("parameters");
            skillParams.put("type", "object");
            ObjectNode skillProps = skillParams.putObject("properties");
            ObjectNode skillName = skillProps.putObject("name");
            skillName.put("type", "string");
            skillName.put("description", "The name of the skill to use");
            ObjectNode skillArgs = skillProps.putObject("args");
            skillArgs.put("type", "string");
            skillArgs.put("description", "Optional arguments for the skill");
            skillParams.putArray("required").add("name");
            tools.add(skillTool);
        }

        // LSP tool
        if (includeLspTool) {
            ObjectNode lspTool = MAPPER.createObjectNode();
            lspTool.put("type", "function");
            ObjectNode lspFn = lspTool.putObject("function");
            lspFn.put("name", "LSP");
            lspFn.put("description", "Find where a symbol is defined (goToDefinition) or find all references to a symbol (findReferences). Input line and character are 1-based UTF-16 coordinates; returned locations are also 1-based.");
            ObjectNode lspParams = lspFn.putObject("parameters");
            lspParams.put("type", "object");
            ObjectNode lspProps = lspParams.putObject("properties");
            ObjectNode opProp = lspProps.putObject("operation");
            opProp.put("type", "string");
            ArrayNode opEnum = opProp.putArray("enum");
            opEnum.add("goToDefinition");
            opEnum.add("findReferences");
            ObjectNode fpProp = lspProps.putObject("filePath");
            fpProp.put("type", "string");
            fpProp.put("description", "Absolute path, or a path relative to the agent's current working directory.");
            ObjectNode lineProp = lspProps.putObject("line");
            lineProp.put("type", "integer");
            lineProp.put("minimum", 1);
            lineProp.put("description", "1-based line number of the symbol.");
            ObjectNode charProp = lspProps.putObject("character");
            charProp.put("type", "integer");
            charProp.put("minimum", 1);
            charProp.put("description", "1-based character offset in UTF-16 code units (same as character count for ASCII).");
            ArrayNode lspReq = lspParams.putArray("required");
            lspReq.add("operation");
            lspReq.add("filePath");
            lspReq.add("line");
            lspReq.add("character");
            tools.add(lspTool);
        }

        return tools;
    }

    private static String sendChatCompletion(String endpoint, String apiKey, String jsonBody) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RuntimeException("API request failed with status " + response.statusCode() + ": " + response.body());
        }
        return response.body();
    }

    private static String executeTool(
            String name,
            String argumentsRaw,
            String endpoint,
            String apiKey,
            String model,
            Map<String, Skill> skills,
            LspSession lspSession,
            boolean allowSkillTool
    ) {
        try {
            JsonNode args = (argumentsRaw == null || argumentsRaw.isBlank())
                    ? MAPPER.createObjectNode()
                    : MAPPER.readTree(argumentsRaw);

            return switch (name) {
                case "Read" -> executeRead(args);
                case "Write" -> executeWrite(args, lspSession);
                case "Bash" -> executeBash(args);
                case "Skill" -> allowSkillTool
                        ? executeSkill(args, endpoint, apiKey, model, skills, lspSession)
                        : "Error: Skill tool is not available inside a subagent";
                case "LSP" -> executeLsp(args, lspSession);
                default -> "Error: unknown tool: " + name;
            };
        } catch (Exception e) {
            return "Error executing tool " + name + ": " + e.getMessage();
        }
    }

    private static String executeLsp(JsonNode args, LspSession lspSession) throws Exception {
        if (lspSession == null) {
            return "Error: LSP client is not configured";
        }
        String operation = args.path("operation").asText("");
        String filePath = args.path("filePath").asText("");
        int line = args.path("line").asInt(0);
        int character = args.path("character").asInt(0);

        if (filePath.isEmpty() || line < 1 || character < 1) {
            return "Error: LSP requires filePath, 1-based line >= 1, and 1-based character >= 1";
        }

        return switch (operation) {
            case "goToDefinition" -> lspSession.goToDefinition(filePath, line, character);
            case "findReferences" -> lspSession.findReferences(filePath, line, character);
            default -> "Error: unsupported LSP operation: " + operation;
        };
    }

    private static String executeSkill(
            JsonNode args,
            String endpoint,
            String apiKey,
            String model,
            Map<String, Skill> skills,
            LspSession lspSession
    ) throws Exception {
        String name = args.path("name").asText("").trim();
        if (name.startsWith("/")) {
            name = name.substring(1);
        }
        String skillArgs = args.path("args").asText("");
        Skill skill = findSkill(skills, name);
        if (skill == null) {
            return "Error: skill not found: " + name;
        }
        String rendered = renderSkillInstructions(skill, skillArgs);
        if ("fork".equalsIgnoreCase(skill.context())) {
            ArrayNode subMessages = MAPPER.createArrayNode();
            ObjectNode subUser = MAPPER.createObjectNode();
            subUser.put("role", "user");
            subUser.put("content", rendered);
            subMessages.add(subUser);

            ArrayNode subTools = buildTools(false, lspSession != null);
            String subResult = runAgentLoop(endpoint, apiKey, model, subMessages, subTools, skills, lspSession, false);
            return "Skill " + skill.name() + " ran in a separate context and returned: " + subResult;
        }
        return rendered;
    }

    private static String executeRead(JsonNode args) throws IOException {
        String filePath = args.path("file_path").asText("");
        if (filePath.isEmpty()) {
            return "Error: missing file_path";
        }
        Path path = CWD.resolve(filePath).toAbsolutePath().normalize();
        if (!Files.exists(path)) {
            return "Error: file not found: " + filePath;
        }
        return Files.readString(path, StandardCharsets.UTF_8);
    }

    private static String executeWrite(JsonNode args, LspSession lspSession) throws Exception {
        String filePath = args.path("file_path").asText("");
        if (filePath.isEmpty()) {
            return "Error: missing file_path";
        }
        String content = args.path("content").asText("");
        Path path = CWD.resolve(filePath).toAbsolutePath().normalize();
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
        if (lspSession != null) {
            lspSession.syncWrittenFile(path, content);
        }
        return "Successfully wrote to " + filePath;
    }

    private static String executeBash(JsonNode args) throws IOException, InterruptedException {
        String command = args.path("command").asText("");
        if (command.isEmpty()) {
            return "Error: missing command";
        }

        ProcessBuilder pb = new ProcessBuilder("bash", "-c", command);
        pb.redirectErrorStream(true);
        Process process = pb.start();

        StringBuilder output = new StringBuilder();
        Thread readerThread = new Thread(() -> {
            try {
                byte[] bytes = process.getInputStream().readAllBytes();
                output.append(new String(bytes, StandardCharsets.UTF_8));
            } catch (IOException ignored) {
            }
        });
        readerThread.start();

        boolean finished = process.waitFor(60, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            readerThread.join(2000);
            return output + "\nError: command timed out after 60 seconds";
        }
        readerThread.join(5000);

        int exitCode = process.exitValue();
        String result = output.toString();
        if (exitCode != 0) {
            result = result + (result.isEmpty() || result.endsWith("\n") ? "" : "\n") + "[exit code: " + exitCode + "]";
        }
        return result;
    }
}
