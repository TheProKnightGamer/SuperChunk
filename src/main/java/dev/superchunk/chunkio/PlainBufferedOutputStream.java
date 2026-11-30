package dev.superchunk.chunkio;

import java.io.IOException;
import java.io.OutputStream;

/**
 * A buffered output stream without a lock, for one thread writing one chunk.
 *
 * <p>The game serialises a chunk's NBT through {@code DataOutputStream} into the JDK's
 * {@code BufferedOutputStream}, which takes and releases a lock on every call: once per tag type byte, once per
 * {@code long} of block data, some ten to twenty thousand times a chunk. This class goes in front of it. It
 * gathers the small writes and passes them on in pieces of up to {@link #SIZE} bytes, so the locked stream is
 * entered once per piece.
 *
 * <p>It flushes by the JDK stream's own rule (a write that does not fit flushes what is there first; a write of
 * a whole buffer or more goes straight through), with the same buffer size. The stream behind it therefore sees
 * exactly the pieces it would have produced itself, in the same order, and the compressed bytes do not change.
 */
public final class PlainBufferedOutputStream extends OutputStream {

    /** The JDK's {@code BufferedOutputStream} default (and its maximum when it grows its buffer lazily). */
    public static final int SIZE = 8192;

    private final OutputStream out;
    private final byte[] buf = new byte[SIZE];
    private int count;

    public PlainBufferedOutputStream(OutputStream out) {
        this.out = out;
    }

    private void flushBuffer() throws IOException {
        if (this.count > 0) {
            this.out.write(this.buf, 0, this.count);
            this.count = 0;
        }
    }

    @Override
    public void write(int b) throws IOException {
        if (this.count >= SIZE) {
            this.flushBuffer();
        }
        this.buf[this.count++] = (byte) b;
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        if (len >= SIZE) {
            this.flushBuffer();
            this.out.write(b, off, len);
            return;
        }
        if (len > SIZE - this.count) {
            this.flushBuffer();
        }
        System.arraycopy(b, off, this.buf, this.count, len);
        this.count += len;
    }

    @Override
    public void flush() throws IOException {
        this.flushBuffer();
        this.out.flush();
    }

    @Override
    public void close() throws IOException {
        // as FilterOutputStream: flush, then close the stream behind, keeping the first failure
        Throwable failure = null;
        try {
            this.flush();
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            if (failure == null) {
                this.out.close();
            } else {
                try {
                    this.out.close();
                } catch (Throwable t) {
                    failure.addSuppressed(t);
                }
            }
        }
    }
}
