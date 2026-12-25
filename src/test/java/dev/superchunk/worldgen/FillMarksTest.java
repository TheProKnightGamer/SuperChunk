package dev.superchunk.worldgen;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;

import java.util.List;

/** Checks how another mod's mark on a chunk is read: only a mark that is certainly empty counts as none. */
public final class FillMarksTest {

    public static final class Marked {
        final ObjectListIterator<String> pieces;
        final Object status;

        Marked(ObjectListIterator<String> pieces, Object status) {
            this.pieces = pieces;
            this.status = status;
        }

        public ObjectListIterator<String> newName() {
            return this.pieces;
        }

        public Object status() {
            return this.status;
        }

        public Object broken() {
            throw new IllegalStateException();
        }
    }

    public static void main(String[] args) {
        Object both = FillMarks.getters(Marked.class, new String[][]{{"oldName", "newName"}, {"status"}});
        check(!FillMarks.read(both, new Marked(null, null)), "no list and no object is no mark");
        check(!FillMarks.read(both, new Marked(list().iterator(), null)), "an empty list is no mark");
        check(FillMarks.read(both, new Marked(list("a").iterator(), null)), "a list with a piece is a mark");
        check(FillMarks.read(both, new Marked(null, new Object())), "an object is a mark");
        check(FillMarks.read(both, new Marked(list().iterator(), "x")), "the second getter was not read");
        // compute() on another thread moves the iterator: the answer must not depend on where it stands
        ObjectListIterator<String> moving = list("a", "b").iterator();
        for (int i = 0; i < 2; i++) {
            check(FillMarks.read(both, new Marked(moving, null)), "a mark was lost with the iterator at " + i);
            moving.next();
        }
        check(!moving.hasNext() && FillMarks.read(both, new Marked(moving, null)), "a mark was lost with the iterator at the end");

        // anything that cannot be read marks every chunk
        check(FillMarks.read(FillMarks.getters(Marked.class, new String[][]{{"gone"}}), new Marked(null, null)), "a missing getter must mark");
        check(FillMarks.read(FillMarks.getters(Marked.class, new String[][]{{"status"}, {"gone"}}), new Marked(null, null)), "one missing getter must mark");
        check(FillMarks.read(FillMarks.getters(Marked.class, new String[][]{{"broken"}}), new Marked(null, null)), "a failing getter must mark");
        System.out.println("FillMarks: empty, set, moving and unreadable marks passed");
    }

    private static ObjectArrayList<String> list(String... pieces) {
        return new ObjectArrayList<>(List.of(pieces));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
