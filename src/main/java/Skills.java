import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The skills found under .claude/skills, keyed by folder name. */
final class Skills {
    private static final Pattern INDEXED_ARGUMENT = Pattern.compile("\\$ARGUMENTS\\[(\\d+)]");
    private static final Pattern SHORTHAND_ARGUMENT = Pattern.compile("\\$(\\d+)(?!\\d)");

    record Skill(String folderName, String name, String description, String context, String body) {
        /** A forked skill runs in a subagent with its own conversation. */
        boolean isForked() {
            return "fork".equalsIgnoreCase(context);
        }

        String render(String rawArgs) {
            return "Skill: " + name + " (located at .claude/skills/" + folderName + ")\n"
                    + "Paths in the instructions below are relative to that folder.\n\n"
                    + substituteArguments(body, rawArgs);
        }
    }

    private final Map<String, Skill> byFolder;

    private Skills(Map<String, Skill> byFolder) {
        this.byFolder = byFolder;
    }

    static Skills discover(Path root) {
        Map<String, Skill> found = new LinkedHashMap<>();
        if (!Files.isDirectory(root)) {
            return new Skills(found);
        }
        try (Stream<Path> stream = Files.list(root)) {
            List<Path> dirs = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();

            for (Path dir : dirs) {
                Path skillFile = dir.resolve("SKILL.md");
                if (!Files.isRegularFile(skillFile)) {
                    continue;
                }
                try {
                    Skill skill = parse(dir.getFileName().toString(),
                            Files.readString(skillFile, StandardCharsets.UTF_8));
                    found.put(skill.folderName(), skill);
                } catch (IOException e) {
                    System.err.println("[skills] skipped " + skillFile + ": " + e);
                }
            }
        } catch (IOException e) {
            System.err.println("[skills] failed to scan " + root + ": " + e.getMessage());
        }
        return new Skills(found);
    }

    boolean isEmpty() {
        return byFolder.isEmpty();
    }

    /** Looks up by folder name first, then by the name declared in the frontmatter. */
    Skill find(String name) {
        Skill skill = byFolder.get(name);
        if (skill != null) {
            return skill;
        }
        return byFolder.values().stream()
                .filter(s -> s.name().equals(name))
                .findFirst()
                .orElse(null);
    }

    /** The system prompt section listing the skills, or "" if there are none. */
    String describe() {
        if (isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("You have access to the following skills:\n\n");
        for (Skill skill : byFolder.values()) {
            sb.append("- ").append(skill.name()).append(": ").append(skill.description()).append("\n");
        }
        sb.append("\nIf a skill matches the user's request and its instructions are not already loaded in the conversation, call the Skill tool with its name and follow the instructions it returns.");
        return sb.toString();
    }

    /**
     * Collects the "/name" commands at the start of the prompt into {@code invoked}
     * and returns the text after them. A forked skill ends the sequence.
     */
    String extractLeading(String prompt, List<Skill> invoked) {
        int pos = 0;
        int length = prompt.length();
        while (pos < length) {
            int start = pos;
            while (start < length && Character.isWhitespace(prompt.charAt(start))) {
                start++;
            }
            if (start >= length || prompt.charAt(start) != '/') {
                break;
            }
            int end = start + 1;
            while (end < length && !Character.isWhitespace(prompt.charAt(end))) {
                end++;
            }
            Skill skill = find(prompt.substring(start + 1, end));
            if (skill == null) {
                break;
            }
            invoked.add(skill);
            pos = end;
            if (skill.isForked()) {
                break;
            }
        }
        return prompt.substring(pos).stripLeading();
    }

    private static Skill parse(String folderName, String raw) {
        String text = raw.replace("\r\n", "\n");
        String frontmatter = "";
        String body = text;

        if (text.startsWith("---\n")) {
            int end = text.indexOf("\n---\n", 4);
            if (end == -1 && text.endsWith("\n---")) {
                end = text.length() - 4;
            }
            if (end != -1) {
                frontmatter = text.substring(4, end);
                body = text.substring(Math.min(text.length(), end + 5)).stripLeading();
            }
        }

        Map<String, String> meta = parseSimpleYaml(frontmatter);
        String name = meta.getOrDefault("name", folderName).trim();
        return new Skill(
                folderName,
                name.isEmpty() ? folderName : name,
                meta.getOrDefault("description", "").trim(),
                meta.getOrDefault("context", "").trim(),
                body);
    }

    /** Reads "key: value" pairs, including "|" and ">" block values. Not a full YAML parser. */
    private static Map<String, String> parseSimpleYaml(String yaml) {
        Map<String, String> result = new LinkedHashMap<>();
        String blockKey = null;
        StringBuilder blockValue = new StringBuilder();
        boolean folded = false;

        for (String line : yaml.split("\n")) {
            String trimmed = line.trim();
            if (blockKey != null) {
                if (line.startsWith("  ") || line.startsWith("\t") || trimmed.isEmpty()) {
                    if (!blockValue.isEmpty()) {
                        blockValue.append(folded ? " " : "\n");
                    }
                    blockValue.append(trimmed);
                    continue;
                }
                result.put(blockKey, blockValue.toString().trim());
                blockKey = null;
            }

            int colon = line.indexOf(':');
            if (colon <= 0 || trimmed.startsWith("#")) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (value.equals("|") || value.equals("|-") || value.equals(">") || value.equals(">-")) {
                blockKey = key;
                folded = value.startsWith(">");
                blockValue.setLength(0);
            } else {
                result.put(key, unquote(value));
            }
        }
        if (blockKey != null) {
            result.put(blockKey, blockValue.toString().trim());
        }
        return result;
    }

    private static String unquote(String value) {
        boolean quoted = value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")));
        return quoted ? value.substring(1, value.length() - 1) : value;
    }

    /** Fills in $ARGUMENTS[n], then $ARGUMENTS, then $n. */
    private static String substituteArguments(String body, String rawArgs) {
        String all = rawArgs.trim();
        String[] parts = all.isEmpty() ? new String[0] : all.split("\\s+");

        String result = replaceIndexed(INDEXED_ARGUMENT, body, parts).replace("$ARGUMENTS", all);
        return replaceIndexed(SHORTHAND_ARGUMENT, result, parts);
    }

    /** Replaces each match with the argument at the index in group 1, or "" if there is none. */
    private static String replaceIndexed(Pattern pattern, String text, String[] parts) {
        return pattern.matcher(text).replaceAll((MatchResult match) -> {
            String digits = match.group(1);
            // More than nine digits may not fit in an int, and no prompt has that many arguments.
            int index = digits.length() > 9 ? parts.length : Integer.parseInt(digits);
            return Matcher.quoteReplacement(index < parts.length ? parts[index] : "");
        });
    }
}
