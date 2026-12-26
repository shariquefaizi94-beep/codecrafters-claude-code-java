import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Keeps the first and last bytes written to it, so endless output cannot use up memory. */
final class BoundedOutput extends OutputStream {
    private final byte[] head;
    private final byte[] tail; // ring buffer
    private long total = 0;

    BoundedOutput(int limit) {
        head = new byte[limit / 2];
        tail = new byte[limit - head.length];
    }

    @Override
    public synchronized void write(int b) {
        if (total < head.length) {
            head[(int) total] = (byte) b;
        } else {
            tail[(int) ((total - head.length) % tail.length)] = (byte) b;
        }
        total++;
    }

    @Override
    public synchronized void write(byte[] bytes, int offset, int length) {
        for (int i = offset; i < offset + length; i++) {
            write(bytes[i]);
        }
    }

    synchronized String text() {
        int headLength = (int) Math.min(total, head.length);
        long afterHead = total - headLength;
        if (afterHead <= tail.length) {
            // Nothing was dropped. Join the bytes first so no character is split.
            byte[] all = new byte[(int) total];
            System.arraycopy(head, 0, all, 0, headLength);
            System.arraycopy(tail, 0, all, headLength, (int) afterHead);
            return new String(all, StandardCharsets.UTF_8);
        }
        int start = (int) (afterHead % tail.length);
        byte[] last = new byte[tail.length];
        System.arraycopy(tail, start, last, 0, tail.length - start);
        System.arraycopy(tail, 0, last, tail.length - start, start);
        return new String(head, StandardCharsets.UTF_8)
                + "\n[truncated: " + (afterHead - tail.length) + " bytes omitted]\n"
                + new String(last, StandardCharsets.UTF_8);
    }
}
