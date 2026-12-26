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
import java.util.concurrent.TimeUnit;

public class Main {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    private static final int MAX_ITERATIONS = 50;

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

        ArrayNode tools = buildTools();
        ArrayNode messages = MAPPER.createArrayNode();
        ObjectNode userMessage = MAPPER.createObjectNode();
        userMessage.put("role", "user");
        userMessage.put("content", prompt);
        messages.add(userMessage);

        for (int iter = 0; iter < MAX_ITERATIONS; iter++) {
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
                String finalOutput = (contentNode != null && !contentNode.isNull()) ? contentNode.asText() : "";
                System.out.print(finalOutput);
                return;
            }

            for (JsonNode toolCall : toolCalls) {
                String toolCallId = toolCall.path("id").asText();
                JsonNode functionNode = toolCall.path("function");
                String functionName = functionNode.path("name").asText();
                String argumentsRaw = functionNode.path("arguments").asText("{}");

                System.err.println("[tool] " + functionName + " args=" + argumentsRaw);
                String result = executeTool(functionName, argumentsRaw);

                ObjectNode toolMessage = MAPPER.createObjectNode();
                toolMessage.put("role", "tool");
                toolMessage.put("tool_call_id", toolCallId);
                toolMessage.put("content", result);
                messages.add(toolMessage);
            }
        }

        throw new RuntimeException("Agent loop exceeded max iterations (" + MAX_ITERATIONS + ")");
    }

    private static ArrayNode buildTools() {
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

    private static String executeTool(String name, String argumentsRaw) {
        try {
            JsonNode args = (argumentsRaw == null || argumentsRaw.isBlank())
                    ? MAPPER.createObjectNode()
                    : MAPPER.readTree(argumentsRaw);

            return switch (name) {
                case "Read" -> executeRead(args);
                case "Write" -> executeWrite(args);
                case "Bash" -> executeBash(args);
                default -> "Error: unknown tool: " + name;
            };
        } catch (Exception e) {
            return "Error executing tool " + name + ": " + e.getMessage();
        }
    }

    private static String executeRead(JsonNode args) throws IOException {
        String filePath = args.path("file_path").asText("");
        if (filePath.isEmpty()) {
            return "Error: missing file_path";
        }
        Path path = Path.of(filePath);
        if (!Files.exists(path)) {
            return "Error: file not found: " + filePath;
        }
        return Files.readString(path, StandardCharsets.UTF_8);
    }

    private static String executeWrite(JsonNode args) throws IOException {
        String filePath = args.path("file_path").asText("");
        if (filePath.isEmpty()) {
            return "Error: missing file_path";
        }
        String content = args.path("content").asText("");
        Path path = Path.of(filePath);
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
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
