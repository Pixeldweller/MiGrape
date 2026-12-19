package com.pixeldweller.migrape.recovery;

import com.pixeldweller.migrape.db.DbDialect;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** Schreibt Zeilen einer Quelle per Batch-Insert in die Zieltabelle.
 *
 *  Zugeordnet wird ueber den Spaltennamen, nicht die Position: Quelle und Ziel duerfen sich
 *  unterscheiden, wenn das Schema der Zieldatei aus der anderen Datei stammt. Berechnete Spalten
 *  ({@code GENERATED ALWAYS AS}) fuellt H2 selbst. {@code OVERRIDING SYSTEM VALUE} erlaubt
 *  die Original-IDs auch in {@code GENERATED ALWAYS AS IDENTITY}-Spalten.
 *
 *  Scheitert eine einzelne Zeile (z.B. ein Label, das es im Ziel-ENUM nicht gibt), macht H2 mit
 *  dem Rest des Batches weiter; die Zeile wird mit ihrem Schluessel gemeldet. */
final class TableInserter implements AutoCloseable {

    private static final int MAX_LOGGED_FAILURES = 10;

    private final Connection target;
    private final PreparedStatement insert;
    private final int[] sourceIndexes;
    private final int batchSize;
    private final List<Long> batchKeys = new ArrayList<>();
    private final List<String> failures = new ArrayList<>();
    private long inserted;
    private long failed;

    /** Spalten der Quelle ohne Gegenstueck im Ziel -- ihre Werte gehen verloren. */
    final List<String> droppedSourceColumns = new ArrayList<>();
    /** Spalten des Ziels, die die Quelle nicht kennt -- sie bekommen ihren DEFAULT. */
    final List<String> defaultedTargetColumns = new ArrayList<>();

    TableInserter(Connection target, TableLayout targetLayout, TableLayout sourceLayout, int batchSize)
            throws SQLException {
        this.target = target;
        this.batchSize = batchSize;
        List<String> columns = new ArrayList<>();
        List<Integer> indexes = new ArrayList<>();
        for (TableLayout.Column column : targetLayout.columns) {
            if (column.computed()) {
                continue;
            }
            int sourceIndex = sourceLayout.indexOf(column.name());
            if (sourceIndex < 0) {
                defaultedTargetColumns.add(column.name());
            } else {
                columns.add(column.name());
                indexes.add(sourceIndex);
            }
        }
        for (TableLayout.Column column : sourceLayout.columns) {
            if (targetLayout.indexOf(column.name()) < 0) {
                droppedSourceColumns.add(column.name());
            }
        }
        if (columns.isEmpty()) {
            throw new SQLException("Keine gemeinsamen Spalten zwischen Quelle und Ziel " + targetLayout.table);
        }
        this.sourceIndexes = indexes.stream().mapToInt(Integer::intValue).toArray();
        String sql = "INSERT INTO " + targetLayout.table.sql() + " ("
                + columns.stream().map(DbDialect.H2::quote).collect(Collectors.joining(", "))
                + ") OVERRIDING SYSTEM VALUE VALUES ("
                + columns.stream().map(c -> "?").collect(Collectors.joining(", ")) + ")";
        this.insert = target.prepareStatement(sql);
    }

    /** @param cells einfuegefertige Zellen in der Spaltenreihenfolge der Quelle
     *               (String, byte[] oder H2-Value) */
    void add(long key, Object[] cells) throws SQLException {
        for (int i = 0; i < sourceIndexes.length; i++) {
            Object value = cells[sourceIndexes[i]];
            if (value instanceof String text) {
                insert.setString(i + 1, text);
            } else if (value instanceof byte[] bytes) {
                insert.setBytes(i + 1, bytes);
            } else {
                // Embedded-H2 nimmt org.h2.value.Value direkt an -- ohne Umweg ueber java.sql-Typen,
                // also ohne Zeitzonen- oder Genauigkeitsverluste.
                insert.setObject(i + 1, value);
            }
        }
        insert.addBatch();
        batchKeys.add(key);
        if (batchKeys.size() >= batchSize) {
            flush();
        }
    }

    void flush() throws SQLException {
        if (batchKeys.isEmpty()) {
            return;
        }
        try {
            insert.executeBatch();
            inserted += batchKeys.size();
        } catch (BatchUpdateException e) {
            int[] counts = e.getUpdateCounts();
            SQLException cause = e.getNextException();
            for (int i = 0; i < batchKeys.size(); i++) {
                if (counts != null && i < counts.length && counts[i] != Statement.EXECUTE_FAILED) {
                    inserted++;
                    continue;
                }
                failed++;
                String message = cause != null ? cause.getMessage() : e.getMessage();
                if (cause != null) {
                    cause = cause.getNextException();
                }
                if (failures.size() < MAX_LOGGED_FAILURES) {
                    failures.add("Schluessel " + batchKeys.get(i) + ": " + firstLine(message));
                }
            }
        }
        target.commit();
        batchKeys.clear();
    }

    long inserted() {
        return inserted;
    }

    long failed() {
        return failed;
    }

    List<String> failures() {
        return failures;
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "unbekannter Fehler";
        }
        int newline = message.indexOf('\n');
        return newline < 0 ? message : message.substring(0, newline);
    }

    @Override
    public void close() throws SQLException {
        insert.close();
    }
}
