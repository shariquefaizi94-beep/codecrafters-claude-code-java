# Claude Code clone in Java

[![progress-banner](https://backend.codecrafters.io/progress/claude-code/f9e1fe8c-ee7b-48b6-99d2-f7afe54615b1)](https://app.codecrafters.io/users/shariquefaizi94-beep?r=2qF)

A small command-line coding assistant written in Java. You give it a prompt, and
it works through the task by calling a language model that can read files, write
files and run shell commands.

I built it for the CodeCrafters
["Build Your own Claude Code" challenge](https://codecrafters.io/challenges/claude-code).
It uses the JDK's own HTTP client, and Jackson for JSON is the only runtime
dependency. It isn't affiliated with Anthropic.

## What it does

- **Agent loop:** sends the conversation to the model, runs the tools it asks
  for, returns the results, and repeats until the model gives a final answer
  (up to 50 rounds).
- **Tools:** Read, Write and Bash, plus Skill and LSP when they are available.
- **Skills:** loads instructions from `.claude/skills`. You can call one with
  `/name`, or the model can pick one itself. When the model picks a skill marked
  `context: fork`, it runs in a subagent with its own conversation.
- **Language server support:** go to definition, find references, and new
  compiler errors passed back to the model after an edit.
- **Error handling:** retries rate limits and server errors, stops commands
  after 60 seconds, and caps long output.

## Requirements

- Java 25
- Maven
- An [OpenRouter API key](https://openrouter.ai/keys)

## Usage

```sh
git clone https://github.com/shariquefaizi94-beep/codecrafters-claude-code-java.git
cd codecrafters-claude-code-java
export OPENROUTER_API_KEY=your-key
./your_program.sh -p "Summarise what pom.xml does"
```

The script builds the project and then runs it. The assistant works in whatever
folder you start it from.

> **Warning:** the assistant runs shell commands and writes files without asking
> first, and it isn't limited to the current folder. Use it in a container or a
> folder you can afford to lose.

## Configuration

| Variable | Required | Default |
| --- | --- | --- |
| `OPENROUTER_API_KEY` | Yes | |
| `OPENROUTER_BASE_URL` | No | `https://openrouter.ai/api/v1` |
| `OPENROUTER_MODEL` | No | `anthropic/claude-haiku-4.5` |
| `CODECRAFTERS_LSP_URL` | No | Not set, so the LSP tool is off |

The LSP tool talks to the HTTP bridge that CodeCrafters provides. It does not
connect to a language server directly.

## Skills

Put each skill in its own folder, for example `.claude/skills/review/SKILL.md`:

```markdown
---
name: review
description: Review a file for bugs
---
Read $0 and list any bugs you find. Extra notes: $ARGUMENTS
```

Then call it:

```sh
./your_program.sh -p "/review src/main/java/Agent.java"
```

`$ARGUMENTS` is everything after the skill name. `$0`, `$1` and so on (or
`$ARGUMENTS[0]`) are the individual words.

## Code layout

All sources are in `src/main/java`:

| File | Contents |
| --- | --- |
| `Main.java` | Entry point: configuration, system prompt and first messages |
| `Agent.java` | The agent loop, model API calls with retries, and tool dispatch |
| `Tools.java` | Tool schemas and the Read, Write, Bash and LSP tools |
| `BoundedOutput.java` | Caps how much command output is kept |
| `Skills.java` | Skill discovery, `/name` commands and argument substitution |
| `LspSession.java` | Document sync, definitions, references and diagnostics |
| `LSPClient.java` | LSP transport supplied by the course |

## Tests

```sh
mvn -Ptests test
```

The tests use a local fake server, so they need no API key. They are off by
default to keep the CodeCrafters build unchanged.

To run the challenge's own tests, use `codecrafters submit`.
