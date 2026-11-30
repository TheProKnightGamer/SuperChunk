package dev.superchunk.chunkio;

import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.minecraft.util.SimpleBitStorage;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.DeflaterOutputStream;

/** {@link PaletteCounting} against vanilla's counting, and {@link PlainBufferedOutputStream} against the JDK stream alone. */
public final class ChunkIoFastPathsTest {

    public static void main(String[] args) throws IOException {
        int counted = counting();
        int streams = buffering();
        System.out.println("ChunkIoFastPaths: " + counted + " count cases match vanilla's map entry for entry; "
                + streams + " write patterns reach the stream behind in the same pieces and compress to the same bytes");
    }

    private static int counting() {
        Random random = new Random(0xC0FFEEL);
        int cases = 0;
        for (int bits = 1; bits <= PaletteCounting.MAX_BITS; bits++) {
            for (int size : new int[] {4096, 64, 1, 4095}) {
                for (int trial = 0; trial < 40; trial++) {
                    SimpleBitStorage storage = new SimpleBitStorage(bits, size);
                    int distinct = 1 + random.nextInt(1 << bits);
                    int shape = trial % 4;
                    for (int i = 0; i < size; i++) {
                        int id = switch (shape) {
                            case 0 -> random.nextInt(distinct);                      // noise
                            case 1 -> (i / 256) % distinct;                          // layers, whole words of one id
                            case 2 -> random.nextInt(16) == 0 ? random.nextInt(distinct) : 0; // mostly id 0
                            default -> distinct - 1 - (i % distinct);                // id 0 not first
                        };
                        storage.set(i, id);
                    }
                    Int2IntOpenHashMap vanilla = new Int2IntOpenHashMap();
                    storage.getAll(id -> vanilla.addTo(id, 1));
                    Int2IntOpenHashMap fast = PaletteCounting.count(storage.getRaw(), bits, size);
                    check(entries(vanilla).equals(entries(fast)), "count differs at bits " + bits + " size " + size + " trial " + trial);
                    cases++;
                }
            }
        }
        return cases;
    }

    private static List<Long> entries(Int2IntOpenHashMap map) {
        List<Long> out = new ArrayList<>();
        for (Int2IntMap.Entry entry : map.int2IntEntrySet()) {
            out.add(((long) entry.getIntKey() << 32) | (entry.getIntValue() & 0xFFFFFFFFL));
        }
        return out;
    }

    /** Records each write call that reaches it. */
    private static final class Pieces extends OutputStream {
        final List<byte[]> pieces = new ArrayList<>();

        @Override
        public void write(int b) {
            this.pieces.add(new byte[] {(byte) b});
        }

        @Override
        public void write(byte[] b, int off, int len) {
            byte[] copy = new byte[len];
            System.arraycopy(b, off, copy, 0, len);
            this.pieces.add(copy);
        }
    }

    private static int buffering() throws IOException {
        Random random = new Random(0xB0FFE2L);
        int patterns = 0;
        for (int trial = 0; trial < 300; trial++) {
            long seed = random.nextLong();
            Pieces jdkPieces = new Pieces();
            Pieces plainPieces = new Pieces();
            ByteArrayOutputStream jdkBytes = new ByteArrayOutputStream();
            ByteArrayOutputStream plainBytes = new ByteArrayOutputStream();
            play(seed, trial, new BufferedOutputStream(jdkPieces));
            play(seed, trial, new PlainBufferedOutputStream(new BufferedOutputStream(plainPieces)));
            // the region format's own wrapper for deflate is BufferedOutputStream(DeflaterOutputStream(out))
            play(seed, trial, new BufferedOutputStream(new DeflaterOutputStream(jdkBytes)));
            play(seed, trial, new PlainBufferedOutputStream(new BufferedOutputStream(new DeflaterOutputStream(plainBytes))));
            check(jdkPieces.pieces.size() == plainPieces.pieces.size(), "piece count differs in trial " + trial);
            for (int i = 0; i < jdkPieces.pieces.size(); i++) {
                check(java.util.Arrays.equals(jdkPieces.pieces.get(i), plainPieces.pieces.get(i)), "piece " + i + " differs in trial " + trial);
            }
            check(java.util.Arrays.equals(jdkBytes.toByteArray(), plainBytes.toByteArray()), "compressed bytes differ in trial " + trial);
            patterns++;
        }
        return patterns;
    }

    /** One chunk's worth of writes in the mix an NBT writer makes: type bytes, names, ints, runs of longs, byte arrays. */
    private static void play(long seed, int trial, OutputStream target) throws IOException {
        Random random = new Random(seed);
        try (DataOutputStream out = new DataOutputStream(target)) {
            int total = trial % 7 == 0 ? random.nextInt(200) : 20_000 + random.nextInt(120_000);
            int written = 0;
            while (written < total) {
                switch (random.nextInt(8)) {
                    case 0 -> { out.writeByte(random.nextInt(13)); written += 1; }
                    case 1 -> { String s = "k" + random.nextInt(100_000); out.writeUTF(s); written += s.length() + 2; }
                    case 2 -> { out.writeInt(random.nextInt()); written += 4; }
                    case 3 -> { int n = 1 + random.nextInt(400); for (int i = 0; i < n; i++) out.writeLong(random.nextInt(9) == 0 ? random.nextLong() : 0x1111111111111111L); written += 8 * n; }
                    case 4 -> { byte[] b = new byte[2048]; if (random.nextBoolean()) random.nextBytes(b); out.write(b); written += b.length; }
                    case 5 -> { byte[] b = new byte[PlainBufferedOutputStream.SIZE + random.nextInt(3) - 1]; out.write(b); written += b.length; }
                    case 6 -> { byte[] b = new byte[random.nextInt(40_000)]; random.nextBytes(b); out.write(b, 0, b.length); written += b.length; }
                    default -> { out.writeShort(random.nextInt()); out.flush(); written += 2; }
                }
            }
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }
}
