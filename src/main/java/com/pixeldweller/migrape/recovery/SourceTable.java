package com.pixeldweller.migrape.recovery;

import org.h2.result.SearchRow;
import org.h2.value.Value;
import org.h2.value.ValueLob;
import org.h2.value.ValueNull;
import org.h2.value.lob.LobDataDatabase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Eine Tabelle in einer Quelldatei: ihre Daten-Map und das Spaltenlayout, mit dem die Rohwerte
 *  gelesen werden.
 *
 *  <p><b>ENUM:</b> H2 speichert von einem ENUM-Wert nur die Ordinalzahl -- 1-basiert, solange die Datenbank nicht
 *  mit {@code ZERO_BASED_ENUMS=TRUE} betrieben wurde. Ohne Spalteninformation ist das von einem
 *  INTEGER nicht zu unterscheiden. Werkzeuge, die die Zahl 0-basiert lesen (wie ein Java-Enum mit
 *  {@code ordinal()}), verschieben jeden Wert um eins; der letzte faellt aus dem Wertebereich.
 *  Hier wird die Zahl ueber die Labels <em>dieser</em> Datei aufgeloest und als Label in die
 *  Zieldatei geschrieben -- damit stimmt die Zuordnung auch dann, wenn sich die Label-Liste
 *  zwischen Backup und defekter Datei geaendert hat. */
final class SourceTable {

    final MvStoreSource source;
    final int tableId;
    final TableLayout layout;
    final MvStoreSource.TableMap map;
    private final int enumBase;

    SourceTable(MvStoreSource source, int tableId, TableLayout layout, MvStoreSource.TableMap map, int enumBase) {
        this.source = source;
        this.tableId = tableId;
        this.layout = layout;
        this.map = map;
        this.enumBase = enumBase;
    }

    /** Wandelt eine gespeicherte Zeile in Zellwerte (Layout-Reihenfolge): ENUM als Label (String),
     *  alle anderen Werte als H2-{@link Value}. LOBs bleiben unaufgeloest, siehe {@link #materialize}.
     *  Ein einzelner unbrauchbarer Wert wird als {@link BadCell} markiert statt die Zeile zu verwerfen.
     *
     *  @throws LayoutMismatchException wenn die Spaltenanzahl nicht passt -- das betrifft dann jede
     *          Zeile der Tabelle, denn die Anzahl steht im Datentyp der Map */
    Object[] decode(SearchRow row) {
        int count = layout.columns.size();
        if (row.getColumnCount() != count) {
            throw new LayoutMismatchException("gespeicherte Zeilen haben " + row.getColumnCount()
                    + " Spalten, das Schema von " + layout.table + " hat " + count);
        }
        Object[] cells = new Object[count];
        for (int i = 0; i < count; i++) {
            Value value = row.getValue(i);
            TableLayout.Column column = layout.columns.get(i);
            if (value == null || value == ValueNull.INSTANCE) {
                cells[i] = ValueNull.INSTANCE;
            } else if (column.isEnum() && value.getValueType() == Value.INTEGER) {
                cells[i] = enumLabel(column, value.getInt());
            } else {
                cells[i] = value;
            }
        }
        return cells;
    }

    private Object enumLabel(TableLayout.Column column, int ordinal) {
        if (column.enumLabels().isEmpty()) {
            return new BadCell("ENUM-Labels von " + column.name() + " unbekannt (Ordinalzahl " + ordinal + ")");
        }
        int index = ordinal - enumBase;
        if (index < 0 || index >= column.enumLabels().size()) {
            return new BadCell("ENUM-Ordinalzahl " + ordinal + " in " + column.name() + " liegt ausserhalb "
                    + enumBase + ".." + (column.enumLabels().size() - 1 + enumBase) + " " + column.enumLabels());
        }
        return column.enumLabels().get(index);
    }

    /** Macht eine Zelle einfuegefertig: ausgelagerte LOBs werden aus dem LOB-Speicher der Datei
     *  gelesen und auf ihre gespeicherte Laenge geprueft (CLOB als String, BLOB als byte[]).
     *
     *  @throws IOException wenn der Wert nicht brauchbar ist (LOB unlesbar, {@link BadCell}) */
    Object materialize(Object cell) throws IOException {
        if (cell instanceof BadCell bad) {
            throw new IOException(bad.problem());
        }
        if (!(cell instanceof ValueLob lob)) {
            return cell;
        }
        boolean clob = lob.getValueType() == Value.CLOB;
        long expectedLength = lob.getType().getPrecision();
        if (lob.getLobData() instanceof LobDataDatabase external) {
            byte[] bytes = source.readLob(external.getLobId());
            if (clob) {
                String text = new String(bytes, StandardCharsets.UTF_8);
                if (text.length() != expectedLength) {
                    throw new IOException("CLOB " + external.getLobId() + " unvollstaendig: " + text.length()
                            + " statt " + expectedLength + " Zeichen");
                }
                return text;
            }
            if (bytes.length != expectedLength) {
                throw new IOException("BLOB " + external.getLobId() + " unvollstaendig: " + bytes.length
                        + " statt " + expectedLength + " Byte");
            }
            return bytes;
        }
        return clob ? lob.getString() : lob.getBytesNoCopy();
    }

    /** Vergleich zweier dekodierter Zellen fuer die Statistik gegen das Backup. LOBs werden nur
     *  ueber Typ und Laenge verglichen, damit dafuer nicht jeder LOB gelesen werden muss. */
    static boolean sameCell(Object a, Object b) {
        if (a instanceof ValueLob la && b instanceof ValueLob lb) {
            return la.getValueType() == lb.getValueType()
                    && la.getType().getPrecision() == lb.getType().getPrecision();
        }
        if (a instanceof BadCell || b instanceof BadCell) {
            return false;
        }
        return Objects.equals(a, b);
    }

    /** Ein einzelner unbrauchbarer Wert, z.B. eine ENUM-Ordinalzahl ausserhalb der Labels. */
    record BadCell(String problem) {
    }

    static final class LayoutMismatchException extends RuntimeException {
        LayoutMismatchException(String message) {
            super(message);
        }
    }
}
