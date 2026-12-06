package codejudge.common;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads and writes length-prefixed {@link Message} frames over TCP streams.
 *
 * <p>Wire format: {@code <utf8ByteLength>\n<utf8PayloadBytes>}
 */
public final class MessageCodec {
    private static final int MAX_LENGTH_LINE_BYTES = 32;

    private MessageCodec() {
    }

    /**
     * Reads one length-prefixed message from {@code in}.
     *
     * @return the decoded message, or {@code null} on clean EOF before the next frame starts.
     * @throws IOException if the stream ends mid-frame or the frame header/payload is invalid.
     */
    public static Message readMessage(InputStream in) throws IOException {
        ByteArrayOutputStream lenBuf = new ByteArrayOutputStream(16);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (lenBuf.size() >= MAX_LENGTH_LINE_BYTES) {
                throw new IOException("Frame length prefix exceeded " + MAX_LENGTH_LINE_BYTES + " bytes");
            }
            lenBuf.write(b);
        }

        if (b == -1) {
            if (lenBuf.size() == 0) {
                return null;
            }
            throw new EOFException("Unexpected EOF while reading frame length prefix");
        }

        String lenStr = lenBuf.toString(StandardCharsets.US_ASCII).trim();
        final int payloadLength;
        try {
            payloadLength = Integer.parseInt(lenStr);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid frame length prefix: '" + lenStr + "'", e);
        }

        if (payloadLength <= 0 || payloadLength > Protocol.MAX_MESSAGE_BYTES) {
            throw new IOException("Frame length out of bounds: " + payloadLength);
        }

        byte[] payloadBytes = readExactly(in, payloadLength);
        String payload = new String(payloadBytes, StandardCharsets.UTF_8);
        try {
            return Message.parse(payload);
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed protocol message: " + e.getMessage(), e);
        }
    }

    /**
     * Serializes and writes one length-prefixed message to {@code out} atomically with respect to {@code out}.
     */
    public static void writeMessage(OutputStream out, Message message) throws IOException {
        byte[] payloadBytes = message.serialize().getBytes(StandardCharsets.UTF_8);
        if (payloadBytes.length > Protocol.MAX_MESSAGE_BYTES) {
            throw new IOException("Outgoing message exceeds max frame size: " + payloadBytes.length);
        }
        byte[] headerBytes = (payloadBytes.length + "\n").getBytes(StandardCharsets.US_ASCII);

        synchronized (out) {
            out.write(headerBytes);
            out.write(payloadBytes);
            out.flush();
        }
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] buffer = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(buffer, offset, length - offset);
            if (read < 0) {
                throw new EOFException("Unexpected EOF after reading " + offset + " of " + length + " payload bytes");
            }
            offset += read;
        }
        return buffer;
    }
}
