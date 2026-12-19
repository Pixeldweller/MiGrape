package com.pixeldweller.migrape.recovery;

import org.h2.mvstore.Page;

import java.util.ArrayDeque;
import java.util.Deque;

/** Laeuft den B-Baum einer MVStore-Map Seite fuer Seite in Schluesselreihenfolge ab.
 *
 *  Anders als ein normaler Iterator bricht er bei einer unlesbaren Seite nicht ab: der Bereich,
 *  den der Elternknoten fuer diese Seite ausweist, wird als {@link Item#gap() Luecke} gemeldet und
 *  es geht mit der naechsten Seite weiter. Eine beschaedigte Seite kostet so nur die Zeilen, die
 *  in ihr lagen, nicht die ganze Tabelle -- und der Aufrufer weiss genau, welche Schluessel fehlen.
 *
 *  Im B-Baum des MVStore enthaelt Kind {@code i} eines inneren Knotens die Schluessel
 *  {@code [key(i-1), key(i))}; das erste Kind alles darunter, das letzte alles ab dem letzten
 *  Schluessel. */
final class PageCursor<V> {

    private final Deque<Frame<V>> stack = new ArrayDeque<>();
    private Page<Long, V> leaf;
    private int leafIndex;

    PageCursor(Page<Long, V> root) {
        if (root.isLeaf()) {
            startLeaf(root);
        } else {
            stack.push(new Frame<>(root, null, null));
        }
    }

    /** @return naechste Zeile oder Luecke, {@code null} am Ende */
    Item<V> next() {
        while (true) {
            if (leaf != null) {
                if (leafIndex < leaf.getKeyCount()) {
                    int i = leafIndex++;
                    return Item.row(leaf.getKey(i), leaf.getValue(i));
                }
                leaf = null;
            }
            Frame<V> frame = stack.peek();
            if (frame == null) {
                return null;
            }
            if (frame.nextChild >= frame.page.getRawChildPageCount()) {
                stack.pop();
                continue;
            }
            int i = frame.nextChild++;
            KeyRange range = frame.childRange(i);
            Page<Long, V> child;
            try {
                child = frame.page.getChildPage(i);
            } catch (Throwable t) {
                rethrowIfFatal(t);
                return Item.gap(range, describe(t));
            }
            // Im Recovery-Modus ersetzt der MVStore unlesbare Seiten stillschweigend durch ein
            // leeres, nie gespeichertes Blatt (Position 0). Von der Platte gelesene Seiten haben
            // immer eine Position.
            if (child.getPos() == 0 && frame.page.getChildPagePos(i) != 0) {
                return Item.gap(range, "Seite unlesbar (vom MVStore durch leere Seite ersetzt)");
            }
            if (child.isLeaf()) {
                String problem = checkLeaf(child, range);
                if (problem != null) {
                    return Item.gap(range, problem);
                }
                startLeaf(child);
            } else {
                stack.push(new Frame<>(child, range.fromInclusive(), range.toExclusive()));
            }
        }
    }

    private void startLeaf(Page<Long, V> page) {
        leaf = page;
        leafIndex = 0;
    }

    /** Eine Seite mit gueltigem Kopf, aber Schluesseln ausserhalb ihres Bereichs ist nicht die
     *  Seite, auf die der Elternknoten zeigen wollte -- ihre Werte sind nicht vertrauenswuerdig. */
    private static <V> String checkLeaf(Page<Long, V> page, KeyRange range) {
        Long previous = null;
        for (int i = 0; i < page.getKeyCount(); i++) {
            Long key = page.getKey(i);
            if (key == null || !range.contains(key) || (previous != null && key <= previous)) {
                return "Seite enthaelt Schluessel " + key + " ausserhalb ihres Bereichs " + range;
            }
            previous = key;
        }
        return null;
    }

    static String describe(Throwable t) {
        String message = t.getMessage();
        String text = t.getClass().getSimpleName() + (message == null ? "" : ": " + message);
        int newline = text.indexOf('\n');
        return newline < 0 ? text : text.substring(0, newline);
    }

    /** Lese- und Dekodierfehler einer kaputten Seite sind erwartbar: H2 wirft je nach Schaden
     *  MVStoreException, DbException, BufferUnderflowException, NegativeArraySizeException,
     *  bei aktivierten Assertions auch AssertionError. Ein OutOfMemoryError kann von einer absurd
     *  grossen Laengenangabe kommen und betrifft nur diese eine Allokation. Alle anderen Errors
     *  werden nicht verschluckt. */
    static void rethrowIfFatal(Throwable t) {
        if (t instanceof Error error && !(error instanceof OutOfMemoryError)
                && !(error instanceof StackOverflowError) && !(error instanceof AssertionError)) {
            throw error;
        }
    }

    private static final class Frame<V> {
        private final Page<Long, V> page;
        private final Long from;
        private final Long to;
        private int nextChild;

        private Frame(Page<Long, V> page, Long from, Long to) {
            this.page = page;
            this.from = from;
            this.to = to;
        }

        private KeyRange childRange(int i) {
            Long lower = i == 0 ? from : page.getKey(i - 1);
            Long upper = i < page.getKeyCount() ? page.getKey(i) : to;
            return new KeyRange(lower, upper);
        }
    }

    /** Eine gelesene Zeile ({@code gap == null}) oder ein unlesbarer Schluesselbereich. */
    record Item<V>(long key, V value, KeyRange gap, String problem) {

        static <V> Item<V> row(long key, V value) {
            return new Item<>(key, value, null, null);
        }

        static <V> Item<V> gap(KeyRange range, String problem) {
            return new Item<>(0, null, range, problem);
        }

        boolean isGap() {
            return gap != null;
        }
    }
}
