import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Tool schemas sent to the model, and the code that runs each tool. */
final class Tools {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int BASH_TIMEOUT_SECONDS = 60;
    static final int MAX_READ_CHARS = 100_000;
    static final int MAX_BASH_BYTES = 30_000;

    private Tools() {}

    static ArrayNode definitions(boolean includeSkill, boolean includeLsp) {
        ArrayNode tools = MAPPER.createArrayNode();

        ObjectNode read = addTool(tools, "Read", "Read and return the contents of a file");
        addString(read, "file_path", "The path to the file to read");
        require(read, "file_path");

        ObjectNode write = addTool(tools, "Write", "Write content to a file");
        addString(write, "file_path", "The path of the file to write to");
        addString(write, "content", "The content to write to the file");
        require(write, "file_path", "content");

        ObjectNode bash = addTool(tools, "Bash", "Execute a shell command");
        addString(bash, "command", "The command to execute");
        require(bash, "command");

        if (includeSkill) {
            ObjectNode skill = addTool(tools, "Skill", "Load a skill's instructions into the conversation");
            addString(skill, "name", "The name of the skill to use");
            addString(skill, "args", "Optional arguments for the skill");
            require(skill, "name");
        }

        if (includeLsp) {
            ObjectNode lsp = addTool(tools, "LSP",
                    "Find where a symbol is defined (goToDefinition) or find all references to a symbol (findReferences). Input line and character are 1-based UTF-16 coordinates; returned locations are also 1-based.");
            lsp.withObject("/properties/operation")
                    .put("type", "string")
                    .putArray("enum").add("goToDefinition").add("findReferences");
            addString(lsp, "filePath", "Absolute path, or a path relative to the agent's current working directory.");
            addPosition(lsp, "line", "1-based line number of the symbol.");
            addPosition(lsp, "character", "1-based character offset in UTF-16 code units (same as character count for ASCII).");
            require(lsp, "operation", "filePath", "line", "character");
        }

        return tools;
    }

    /** Appends a tool to the list and returns its (still empty) parameter schema. */
    private static ObjectNode addTool(ArrayNode tools, String name, String description) {
        ObjectNode tool = tools.addObject().put("type", "function");
        ObjectNode function = tool.putObject("function")
                .put("name", name)
                .put("description", description);
        ObjectNode parameters = function.putObject("parameters").put("type", "object");
        parameters.putObject("properties");
        return parameters;
    }

    private static void addString(ObjectNode parameters, String name, String description) {
        parameters.withObject("/properties").putObject(name)
                .put("type", "string")
                .put("description", description);
    }

    private static void addPosition(ObjectNode parameters, String name, String description) {
        parameters.withObject("/properties").putObject(name)
                .put("type", "integer")
                .put("minimum", 1)
                .put("description", description);
    }

    private static void require(ObjectNode parameters, String... names) {
        ArrayNode required = parameters.putArray("required");
        for (String name : names) {
            required.add(name);
        }
    }

    static String read(JsonNode args) throws IOException {
        String filePath = args.path("file_path").asText("");
        if (filePath.isEmpty()) {
            return "Error: missing file_path";
        }
        Path path = resolve(filePath);
        if (!Files.exists(path)) {
            return "Error: file not found: " + filePath;
        }
        String content;
        try {
            content = Files.readString(path, StandardCharsets.UTF_8);
        } catch (CharacterCodingException e) {
            return "Error: not a UTF-8 text file: " + filePath;
        }
        if (content.length() <= MAX_READ_CHARS) {
            return content;
        }
        // Do not cut a surrogate pair in half.
        int end = Character.isHighSurrogate(content.charAt(MAX_READ_CHARS - 1)) ? MAX_READ_CHARS - 1 : MAX_READ_CHARS;
        return content.substring(0, end)
                + "\n[truncated: showing the first " + end + " of " + content.length()
                + " characters. Use Bash to read the rest, and do not overwrite this file from this partial view.]";
    }

    static String write(JsonNode args, LspSession lsp) throws Exception {
        String filePath = args.path("file_path").asText("");
        if (filePath.isEmpty()) {
            return "Error: missing file_path";
        }
        // An empty string is a valid way to empty a file, but a missing one must not wipe it.
        if (!args.path("content").isTextual()) {
            return "Error: missing content (must be a string); nothing was written";
        }
        String content = args.path("content").asText();
        Path path = resolve(filePath);
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(path, content, StandardCharsets.UTF_8);
        if (lsp != null) {
            lsp.syncWrittenFile(path, content);
        }
        return "Successfully wrote to " + filePath;
    }

    static String bash(JsonNode args) throws IOException, InterruptedException {
        String command = args.path("command").asText("");
        if (command.isEmpty()) {
            return "Error: missing command";
        }

        Process process = new ProcessBuilder("bash", "-c", command)
                .redirectErrorStream(true)
                .start();
        process.getOutputStream().close(); // commands that read stdin see end of file instead of hanging

        // Drain the output on another thread so a chatty command cannot block on a full pipe.
        // Copying as it arrives keeps partial output if the command times out or leaves a child running.
        BoundedOutput output = new BoundedOutput(MAX_BASH_BYTES);
        Thread reader = new Thread(() -> {
            try {
                process.getInputStream().transferTo(output);
            } catch (IOException ignored) {
            }
        });
        reader.setDaemon(true); // a surviving child must not keep the agent from exiting
        reader.start();

        if (!process.waitFor(BASH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            reader.join(2000);
            return output.text() + "\nError: command timed out after " + BASH_TIMEOUT_SECONDS + " seconds";
        }
        reader.join(5000);

        String result = output.text();
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            result += (result.isEmpty() || result.endsWith("\n") ? "" : "\n") + "[exit code: " + exitCode + "]";
        }
        return result;
    }

    static String lsp(JsonNode args, LspSession lsp) throws Exception {
        if (lsp == null) {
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
            case "goToDefinition" -> lsp.goToDefinition(filePath, line, character);
            case "findReferences" -> lsp.findReferences(filePath, line, character);
            default -> "Error: unsupported LSP operation: " + operation;
        };
    }

    private static Path resolve(String filePath) {
        return Path.of(filePath).toAbsolutePath().normalize();
    }
}
