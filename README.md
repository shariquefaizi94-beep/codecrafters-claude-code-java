[![progress-banner](https://backend.codecrafters.io/progress/claude-code/f9e1fe8c-ee7b-48b6-99d2-f7afe54615b1)](https://app.codecrafters.io/users/shariquefaizi94-beep?r=2qF)

This is a starting point for Java solutions to the
["Build Your own Claude Code" Challenge](https://codecrafters.io/challenges/claude-code).

Claude Code is an AI coding assistant that uses Large Language Models (LLMs) to
understand code and perform actions through tool calls. In this challenge,
you'll build your own Claude Code from scratch by implementing an LLM-powered
coding assistant.

Along the way you'll learn about HTTP RESTful APIs, OpenAI-compatible tool
calling, agent loop, and how to integrate multiple tools into an AI assistant.

**Note**: If you're viewing this repo on GitHub, head over to
[codecrafters.io](https://codecrafters.io) to try the challenge.

# Code layout

All sources are in `src/main/java`:

| File | Contents |
| --- | --- |
| `Main.java` | Entry point: configuration, system prompt and first messages |
| `Agent.java` | The agent loop, the model API call and tool dispatch |
| `Tools.java` | Tool schemas and the Read, Write, Bash and LSP tools |
| `BoundedOutput.java` | Caps how much command output is kept |
| `Skills.java` | Skill discovery, `/name` commands and argument substitution |
| `LspSession.java` | Document sync, definitions, references and diagnostics |
| `LSPClient.java` | LSP transport supplied by the course |

# Running it

1. Ensure you have `mvn` installed locally.
2. Run `./your_program.sh` to run your program, which is implemented in
   `src/main/java`.
3. Local runs need your own [OpenRouter API key](https://openrouter.ai/keys) in
   the `OPENROUTER_API_KEY` environment variable. CodeCrafters sets this when
   you submit, so you don't need a key to pass stages.
4. Run `codecrafters submit` to submit your solution to CodeCrafters. Test
   output will be streamed to your terminal.

# Tests

Run `mvn -Ptests test`. The tests use a local fake server, so they need no API key.
