import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Genuinely different solution for Problem 1 (Sum of Array) using a streaming byte parser.
 */
public class DifferentSolution {
    private static final int BUFFER_CAP = 1 << 16;

    public static void main(String[] args) throws IOException {
        InputStream stream = new BufferedInputStream(System.in, BUFFER_CAP);
        int count = (int) parseSignedLong(stream);
        long accumulator = 0L;
        int remaining = count;
        while (remaining > 0) {
            accumulator += parseSignedLong(stream);
            remaining--;
        }
        StringBuilder out = new StringBuilder();
        out.append(accumulator).append('\n');
        System.out.print(out.toString());
    }

    private static long parseSignedLong(InputStream in) throws IOException {
        int ch = in.read();
        while (ch != -1 && ch <= ' ') {
            ch = in.read();
        }
        if (ch == -1) {
            return 0L;
        }
        boolean negative = false;
        if (ch == '-') {
            negative = true;
            ch = in.read();
        } else if (ch == '+') {
            ch = in.read();
        }
        long val = 0L;
        while (ch >= '0' && ch <= '9') {
            val = val * 10L + (ch - '0');
            ch = in.read();
        }
        return negative ? -val : val;
    }
}
