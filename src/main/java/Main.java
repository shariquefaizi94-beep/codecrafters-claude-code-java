import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class Main {
    private static final String DEFAULT_BASE_URL = "https://openrouter.ai/api/v1";
    private static final String DEFAULT_MODEL = "anthropic/claude-haiku-4.5";

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || !"-p".equals(args[0])) {
            System.err.println("Usage: program -p <prompt>");
            System.exit(1);
        }
        String prompt = args[1];

        String apiKey = System.getenv("OPENROUTER_API_KEY");
        if (apiKey == null || apiKey.isEmpty()) {
            throw new RuntimeException(
                    "OPENROUTER_API_KEY is not set. CodeCrafters sets it when you run `codecrafters test` or `codecrafters submit`. To run your program directly, set it to your own OpenRouter key.");
        }
        String baseUrl = envOrDefault("OPENROUTER_BASE_URL", DEFAULT_BASE_URL);
        String endpoint = baseUrl.replaceAll("/+$", "") + "/chat/completions";
        String model = envOrDefault("OPENROUTER_MODEL", DEFAULT_MODEL);

        LSPClient lspClient = LSPClient.fromEnvironment();
        LspSession lsp = null;
        if (lspClient != null) {
            lsp = new LspSession(lspClient);
            System.err.println("LSP client connected");
        }

        Skills skills = Skills.discover(Path.of(".claude", "skills"));
        ArrayNode messages = new ObjectMapper().createArrayNode();

        String systemPrompt = buildSystemPrompt(skills, lsp != null);
        if (!systemPrompt.isEmpty()) {
            Agent.addMessage(messages, "system", systemPrompt);
        }
        addUserPrompt(messages, prompt, skills);

        Agent agent = new Agent(endpoint, apiKey, model, skills, lsp);
        System.out.print(agent.run(messages, false));
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String buildSystemPrompt(Skills skills, boolean hasLsp) {
        StringBuilder sb = new StringBuilder(skills.describe());
        if (hasLsp) {
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append("You have access to the LSP tool for code navigation (goToDefinition and findReferences). "
                    + "Line and character arguments are one-based (as in an editor), and returned locations are also one-based. "
                    + "Use the Write tool when modifying files so edits are synchronized with the language server. "
                    + "If a tool result includes a <new-diagnostics> section, treat those diagnostics as feedback from the language server and fix any reported issues.");
        }
        return sb.toString();
    }

    /** Leading "/skill" commands load those skills; anything else is sent as typed. */
    private static void addUserPrompt(ArrayNode messages, String prompt, Skills skills) {
        List<Skills.Skill> invoked = new ArrayList<>();
        String remainingArgs = skills.extractLeading(prompt, invoked);
        if (invoked.isEmpty()) {
            Agent.addMessage(messages, "user", prompt);
            return;
        }
        for (Skills.Skill skill : invoked) {
            Agent.addMessage(messages, "user", skill.render(remainingArgs));
        }
    }
}
