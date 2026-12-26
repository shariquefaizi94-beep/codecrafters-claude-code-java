import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class ToolsTest {
    @TempDir
    Path dir;

    private static ObjectNode args() {
        return new ObjectMapper().createObjectNode();
    }

    private static String bash(String command) throws Exception {
        return Tools.bash(args().put("command", command));
    }

    @Test
    void writeWithoutContentLeavesTheFileAlone() throws Exception {
        Path file = Files.writeString(dir.resolve("keep.txt"), "important");
        String path = file.toString();
        assertTrue(Tools.write(args().put("file_path", path), null).startsWith("Error"));
        assertTrue(Tools.write(args().put("file_path", path).putNull("content"), null).startsWith("Error"));
        assertEquals("important", Files.readString(file));
    }

    @Test
    void writeCanEmptyAFileOnPurpose() throws Exception {
        Path file = Files.writeString(dir.resolve("a.txt"), "old");
        Tools.write(args().put("file_path", file.toString()).put("content", ""), null);
        assertEquals("", Files.readString(file));
    }

    @Test
    void readCapsLongFilesAndExplainsBinaryOnes() throws Exception {
        Path big = Files.writeString(dir.resolve("big.txt"), "x".repeat(Tools.MAX_READ_CHARS + 1));
        String result = Tools.read(args().put("file_path", big.toString()));
        assertTrue(result.contains("[truncated"));
        assertTrue(result.length() < Tools.MAX_READ_CHARS + 300);

        Path exact = Files.writeString(dir.resolve("exact.txt"), "x".repeat(Tools.MAX_READ_CHARS));
        assertEquals(Tools.MAX_READ_CHARS, Tools.read(args().put("file_path", exact.toString())).length());

        Path binary = Files.write(dir.resolve("bin"), new byte[] {(byte) 0xff, (byte) 0xfe});
        assertTrue(Tools.read(args().put("file_path", binary.toString())).contains("not a UTF-8 text file"));
    }

    @Test
    void bashDoesNotWaitForStdin() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertEquals("", bash("cat")));
    }

    @Test
    void bashKeepsTheStartAndEndOfLongOutput() throws Exception {
        String result = bash("seq 1 300000");
        assertTrue(result.startsWith("1\n2\n3\n"));
        assertTrue(result.endsWith("299999\n300000\n"));
        assertTrue(result.contains("[truncated: "));
        assertTrue(result.length() < Tools.MAX_BASH_BYTES + 100);
    }

    @Test
    void bashReturnsShortOutputAndExitCodeUnchanged() throws Exception {
        assertEquals("hello\n[exit code: 3]", bash("echo hello; exit 3"));
    }

    @Test
    void multibyteOutputSurvivesTheHeadBoundary() throws Exception {
        String text = "a" + "\u00e9".repeat(8000); // 16001 bytes, crosses the 15000-byte half inside a character
        assertEquals(text, bash("printf a; printf '\\303\\251%.0s' $(seq 8000)"));
    }
}
