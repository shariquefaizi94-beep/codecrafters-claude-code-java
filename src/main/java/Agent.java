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
import java.time.Duration;

/** The loop that calls the model and runs the tools it asks for. */
final class Agent {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    private static final int MAX_ITERATIONS = 50;
    private static final int MAX_ATTEMPTS = 4;
    private static final long MAX_RETRY_DELAY_SECONDS = 30;

    private final String endpoint;
    private final String apiKey;
    private final String model;
    private final Skills skills;
    private final LspSession lsp; // null when no language server is configured

    Agent(String endpoint, String apiKey, String model, Skills skills, LspSession lsp) {
        this.endpoint = endpoint;
        this.apiKey = apiKey;
        this.model = model;
        this.skills = skills;
        this.lsp = lsp;
    }

    static void addMessage(ArrayNode messages, String role, String content) {
        messages.addObject().put("role", role).put("content", content);
    }

    /** Runs until the model answers without tool calls, and returns that answer. */
    String run(ArrayNode messages, boolean isSubagent) throws Exception {
        boolean allowSkillTool = !isSubagent;
        ArrayNode tools = Tools.definitions(allowSkillTool && !skills.isEmpty(), lsp != null);

        for (int iter = 0; iter < MAX_ITERATIONS; iter++) {
            if (lsp != null) {
                lsp.appendNewDiagnosticsToLatestToolMessage(messages);
            }

            JsonNode message = complete(messages, tools);
            ObjectNode assistantMessage = messages.addObject();
            assistantMessage.put("role", message.path("role").asText("assistant"));
            assistantMessage.set("content", message.has("content") ? message.get("content") : MAPPER.nullNode());

            JsonNode toolCalls = message.get("tool_calls");
            if (toolCalls == null || !toolCalls.isArray() || toolCalls.isEmpty()) {
                JsonNode content = message.get("content");
                return content != null && !content.isNull() ? content.asText() : "";
            }
            assistantMessage.set("tool_calls", toolCalls.deepCopy());

            for (JsonNode toolCall : toolCalls) {
                JsonNode function = toolCall.path("function");
                String name = function.path("name").asText();
                String arguments = function.path("arguments").asText("{}");

                System.err.println("[tool] " + name + " args=" + arguments);
                String result = executeTool(name, arguments, allowSkillTool);

                messages.addObject()
                        .put("role", "tool")
                        .put("tool_call_id", toolCall.path("id").asText())
                        .put("content", result);
            }
        }

        throw new RuntimeException("Agent loop exceeded max iterations (" + MAX_ITERATIONS + ")");
    }

    /** Sends the conversation to the model and returns its reply message. */
    private JsonNode complete(ArrayNode messages, ArrayNode tools) throws IOException, InterruptedException {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", model);
        body.set("messages", messages);
        body.set("tools", tools);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = sendWithRetries(request);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RuntimeException("API request failed with status " + response.statusCode() + ": " + response.body());
        }

        JsonNode choices = MAPPER.readTree(response.body()).path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new RuntimeException("no choices in response: " + response.body());
        }
        return choices.get(0).path("message");
    }

    /** Retries rate limits and server errors, waiting 1, 2 then 4 seconds unless the server says how long. */
    private static HttpResponse<String> sendWithRetries(HttpRequest request) throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            HttpResponse<String> response =
                    HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            boolean retryable = status == 429 || status >= 500;
            if (!retryable || attempt == MAX_ATTEMPTS) {
                return response;
            }
            long delay = retryDelaySeconds(response.headers().firstValue("Retry-After").orElse(""), attempt);
            System.err.println("[api] status " + status + ", retrying in " + delay + "s");
            Thread.sleep(Duration.ofSeconds(delay));
        }
    }

    static long retryDelaySeconds(String retryAfter, int attempt) {
        // Retry-After can also be a date; that form falls back to the default delay.
        long delay = retryAfter.matches("\\d{1,9}") ? Long.parseLong(retryAfter) : 1L << (attempt - 1);
        return Math.min(delay, MAX_RETRY_DELAY_SECONDS);
    }

    /** Failures are returned as text so the model can react to them. */
    private String executeTool(String name, String argumentsRaw, boolean allowSkillTool) {
        try {
            JsonNode args = argumentsRaw == null || argumentsRaw.isBlank()
                    ? MAPPER.createObjectNode()
                    : MAPPER.readTree(argumentsRaw);

            return switch (name) {
                case "Read" -> Tools.read(args);
                case "Write" -> Tools.write(args, lsp);
                case "Bash" -> runBash(args);
                case "Skill" -> allowSkillTool
                        ? useSkill(args)
                        : "Error: Skill tool is not available inside a subagent";
                case "LSP" -> Tools.lsp(args, lsp);
                default -> "Error: unknown tool: " + name;
            };
        } catch (Exception e) {
            return "Error executing tool " + name + ": " + e.getMessage();
        }
    }

    private String runBash(JsonNode args) throws Exception {
        String result = Tools.bash(args);
        if (lsp != null) {
            try {
                lsp.syncOpenDocuments(); // the command may have edited files the server has open
            } catch (Exception e) {
                System.err.println("[lsp] failed to sync after Bash: " + e.getMessage());
            }
        }
        return result;
    }

    private String useSkill(JsonNode args) throws Exception {
        String name = args.path("name").asText("").trim();
        if (name.startsWith("/")) {
            name = name.substring(1);
        }
        Skills.Skill skill = skills.find(name);
        if (skill == null) {
            return "Error: skill not found: " + name;
        }
        String instructions = skill.render(args.path("args").asText(""));
        if (!skill.isForked()) {
            return instructions;
        }
        ArrayNode subMessages = MAPPER.createArrayNode();
        addMessage(subMessages, "user", instructions);
        return "Skill " + skill.name() + " ran in a separate context and returned: " + run(subMessages, true);
    }
}
