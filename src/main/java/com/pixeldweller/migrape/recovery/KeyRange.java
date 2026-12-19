package com.pixeldweller.migrape.recovery;

/** Schluesselbereich {@code [from, to)} in einer MVStore-Map. {@code null} steht fuer eine offene
 *  Grenze. So beschreibt ein Elternknoten im B-Baum, welche Schluessel in einem Kindknoten liegen:
 *  geht der Kindknoten verloren, ist genau dieser Bereich unbekannt. */
public record KeyRange(Long fromInclusive, Long toExclusive) {

    public static final KeyRange ALL = new KeyRange(null, null);

    public boolean contains(long key) {
        return (fromInclusive == null || key >= fromInclusive)
                && (toExclusive == null || key < toExclusive);
    }

    /** true, wenn {@code key} hinter dem Bereich liegt (der Bereich ist dann abgeschlossen). */
    public boolean isBefore(long key) {
        return toExclusive != null && key >= toExclusive;
    }

    @Override
    public String toString() {
        return "[" + (fromInclusive == null ? "Anfang" : fromInclusive) + " .. "
                + (toExclusive == null ? "Ende" : toExclusive) + ")";
    }
}
