package com.pixeldweller.migrape.recovery;

import com.pixeldweller.migrape.migration.ProgressPrinter;
import org.h2.result.SearchRow;
import org.h2.value.ValueNull;
import org.h2.value.VersionedValue;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Stellt eine Tabelle in der Zieldatei wieder her.
 *
 *  Defekte Datei und Backup werden gleichzeitig in Schluesselreihenfolge gelesen (Merge-Join ueber
 *  den Zeilenschluessel), so muss keine Tabelle komplett in den Speicher:
 *  <ul>
 *    <li>Zeilen der defekten Datei sind der neueste Stand und werden uebernommen.</li>
 *    <li>Liegt eine Backup-Zeile in einem unlesbaren Bereich der defekten Datei, ist sie der beste
 *        bekannte Stand dafuer und fuellt die Luecke (Modus {@code merge}).</li>
 *    <li>Backup-Zeilen ausserhalb der Luecken, die in der defekten Datei fehlen, wurden seit dem
 *        Backup geloescht und bleiben draussen.</li>
 *  </ul>
 *  Ueber den Schluessel vergleichbar sind beide Dateien nur, wenn die Tabelle dieselbe Objekt-ID
 *  und dieselben Spalten hat: dann stammen beide Maps vom selben Tabellenobjekt ab. Eine seit dem
 *  Backup neu angelegte oder umgebaute Tabelle (ALTER TABLE kopiert in H2 in eine neue Tabelle)
 *  vergibt Schluessel neu. */
final class TableRecovery {

    private final Connection target;
    private final TableLayout targetLayout;
    private final SourceTable corrupt;
    private final String corruptProblem;
    private final SourceTable backup;
    private final String backupProblem;
    private final RecoveryConfig.DamagedTables mode;
    private final int batchSize;
    private final TableReport report;
    private final ProgressPrinter progress = new ProgressPrinter();
    private long processed;
    private long progressTotal;

    /** @param corrupt null, wenn die Tabelle in der defekten Datei nicht lesbar ist (Grund in corruptProblem)
     *  @param backup  null, wenn die Tabelle im Backup fehlt oder nicht lesbar ist (Grund in backupProblem) */
    TableRecovery(Connection target, TableLayout targetLayout, SourceTable corrupt, String corruptProblem,
                  SourceTable backup, String backupProblem, RecoveryConfig.DamagedTables mode, int batchSize) {
        this.target = target;
        this.targetLayout = targetLayout;
        this.corrupt = corrupt;
        this.corruptProblem = corruptProblem;
        this.backup = backup;
        this.backupProblem = backupProblem;
        this.mode = mode;
        this.batchSize = batchSize;
        this.report = new TableReport(targetLayout.table);
    }

    TableReport run() throws SQLException {
        try {
            return recover();
        } finally {
            progress.finish();
        }
    }

    private TableReport recover() throws SQLException {
        if (corrupt == null) {
            copyAllFromBackup("in der defekten Datei nicht lesbar: " + corruptProblem);
            return report;
        }
        boolean comparable = backup != null && backup.tableId == corrupt.tableId
                && backup.layout.columnNames().equals(corrupt.layout.columnNames());
        if (backup != null && !comparable) {
            report.note("Backup-Zeilen sind nicht ueber den Schluessel zuordenbar (Tabelle seit dem Backup "
                    + "neu angelegt oder umgebaut) -- kein Vergleich, bei Schaden komplett aus dem Backup");
        }
        try {
            readCorrupt(comparable ? backup : null);
        } catch (SourceTable.LayoutMismatchException e) {
            restartFromBackup(e.getMessage());
            return report;
        }

        if (report.gapCount > 0 && !(mode == RecoveryConfig.DamagedTables.MERGE && comparable)) {
            if (mode == RecoveryConfig.DamagedTables.CORRUPT || backup == null) {
                report.status = TableReport.Status.UNVOLLSTAENDIG;
                report.reason = backup == null ? "kein Backup der Tabelle: " + backupProblem
                        : "recover.damaged.tables=corrupt";
            } else {
                restartFromBackup(report.gapCount + " unlesbare(r) Bereich(e)");
            }
            return report;
        }
        // Auch einzelne unlesbare Werte zaehlen: aus dem Backup ersetzt haben sie dessen Stand, und
        // was weder hier noch dort lesbar war, fehlt.
        if (report.cellsNulled > 0 || report.droppedRows > 0 || report.insertFailures > 0) {
            report.status = TableReport.Status.UNVOLLSTAENDIG;
            report.reason = "einzelne Werte oder Zeilen weder aus der defekten Datei noch aus dem Backup "
                    + "uebernehmbar (Details unten)";
        } else if (report.gapCount > 0 || report.cellsFromBackup > 0) {
            report.status = TableReport.Status.ERGAENZT;
        } else {
            report.status = TableReport.Status.VOLLSTAENDIG;
        }
        return report;
    }

    private void readCorrupt(SourceTable join) throws SQLException {
        boolean fill = join != null && mode == RecoveryConfig.DamagedTables.MERGE;
        report.expectedEntries = corrupt.map.expectedEntries();
        startProgress(report.expectedEntries);
        try (TableInserter fromCorrupt = new TableInserter(target, targetLayout, corrupt.layout, batchSize);
             TableInserter fromBackup = join == null ? null
                     : new TableInserter(target, targetLayout, join.layout, batchSize)) {
            noteColumnDifferences(fromCorrupt, "der defekten Datei");
            BackupStream b = join == null ? null : new BackupStream(join);
            PageCursor<VersionedValue<SearchRow>> cursor = corrupt.map.cursor();

            for (PageCursor.Item<VersionedValue<SearchRow>> item; (item = cursor.next()) != null; ) {
                if (item.isGap()) {
                    report.addGap(item.gap(), item.problem());
                    while (b != null && b.hasRowBefore(item.gap().toExclusive())) {
                        BackupStream.Row row = b.take();
                        if (!item.gap().contains(row.key())) {
                            report.onlyInBackup++;
                        } else if (fill) {
                            insertBackupRow(join, row.key(), row.row(), fromBackup);
                        } else {
                            report.note("Backup-Zeile " + row.key() + " liegt in einem unlesbaren Bereich, "
                                    + "nicht uebernommen");
                        }
                    }
                    continue;
                }
                report.entriesSeen++;
                tick();
                BackupStream.Row match = null;
                if (b != null) {
                    while (b.hasRowBefore(item.key())) {
                        b.take();
                        report.onlyInBackup++;
                    }
                    if (b.hasRow() && b.peekKey() == item.key()) {
                        match = b.take();
                    }
                }
                handleCorruptEntry(item.key(), item.value(), match, join, fromCorrupt);
            }
            while (b != null && b.hasRow()) {
                b.take();
                report.onlyInBackup++;
            }
            fromCorrupt.flush();
            collect(fromCorrupt);
            if (fromBackup != null) {
                fromBackup.flush();
                collect(fromBackup);
            }
        }
    }

    private void handleCorruptEntry(long key, VersionedValue<SearchRow> value, BackupStream.Row match,
                                    SourceTable join, TableInserter fromCorrupt) throws SQLException {
        if (MvStoreSource.isPending(value)) {
            report.pendingRows++;
        }
        SearchRow row = corrupt.source.visibleRow(value);
        if (row == null) {
            // Im bestaetigten Stand nicht vorhanden (Einfuegung einer offenen Transaktion).
            if (match != null) {
                report.onlyInBackup++;
            }
            return;
        }
        Object[] cells = corrupt.decode(row);
        Object[] backupCells = null;
        if (match != null) {
            try {
                backupCells = join.decode(match.row());
            } catch (SourceTable.LayoutMismatchException e) {
                report.note("Backup-Zeile " + key + " nicht vergleichbar: " + e.getMessage());
            }
        }
        if (backupCells != null) {
            compare(cells, backupCells);
        } else if (join != null) {
            report.newSinceBackup++;
        }
        Object[] ready = materialize(corrupt, cells, join, backupCells, key);
        if (ready != null) {
            fromCorrupt.add(key, ready);
            report.fromCorrupt++;
        }
    }

    private void compare(Object[] cells, Object[] backupCells) {
        boolean same = true;
        for (int i = 0; i < cells.length; i++) {
            if (!SourceTable.sameCell(cells[i], backupCells[i])) {
                same = false;
                report.columnChanged(corrupt.layout.columns.get(i).name());
            }
        }
        if (same) {
            report.identical++;
        } else {
            report.changed++;
        }
    }

    /** Macht alle Zellen einfuegefertig. Ein unbrauchbarer Wert (LOB unlesbar, ENUM-Ordinalzahl
     *  ungueltig) kostet nicht die Zeile: er kommt aus der Backup-Zeile mit demselben Schluessel,
     *  sonst wird er NULL. Nur bei einer NOT-NULL-Spalte ohne Ersatz wird die Zeile verworfen.
     *
     *  @return die Zellen oder null, wenn die Zeile verworfen wurde */
    private Object[] materialize(SourceTable source, Object[] cells, SourceTable fallbackSource,
                                 Object[] fallbackCells, long key) {
        Object[] ready = new Object[cells.length];
        for (int i = 0; i < cells.length; i++) {
            String problem;
            try {
                ready[i] = source.materialize(cells[i]);
                continue;
            } catch (IOException e) {
                problem = e.getMessage();
            }
            TableLayout.Column column = source.layout.columns.get(i);
            String where = "Schluessel " + key + ", Spalte " + column.name() + ": " + problem;
            if (fallbackCells != null) {
                try {
                    ready[i] = fallbackSource.materialize(fallbackCells[i]);
                    report.cellsFromBackup++;
                    report.note(where + " -> Wert aus dem Backup");
                    continue;
                } catch (IOException ignored) {
                    // auch im Backup nicht brauchbar
                }
            }
            if (nullableInTarget(column)) {
                ready[i] = ValueNull.INSTANCE;
                report.cellsNulled++;
                report.note(where + " -> NULL");
                continue;
            }
            report.droppedRows++;
            report.note(where + " -> Zeile verworfen (NOT NULL)");
            return null;
        }
        return ready;
    }

    private boolean nullableInTarget(TableLayout.Column sourceColumn) {
        int index = targetLayout.indexOf(sourceColumn.name());
        return index < 0 || targetLayout.columns.get(index).nullable();
    }

    private void insertBackupRow(SourceTable source, long key, SearchRow row, TableInserter inserter)
            throws SQLException {
        Object[] ready = materialize(source, source.decode(row), null, null, key);
        if (ready != null) {
            inserter.add(key, ready);
            report.fromBackup++;
        }
    }

    private void restartFromBackup(String reason) throws SQLException {
        try (Statement stmt = target.createStatement()) {
            stmt.execute("TRUNCATE TABLE " + targetLayout.table.sql());
        }
        target.commit();
        report.resetCounters();
        copyAllFromBackup("defekte Datei: " + reason);
    }

    private void copyAllFromBackup(String reason) throws SQLException {
        report.reason = reason;
        if (backup == null) {
            report.status = TableReport.Status.FEHLT;
            report.reason = reason + "; Backup: " + backupProblem;
            return;
        }
        try (TableInserter inserter = new TableInserter(target, targetLayout, backup.layout, batchSize)) {
            noteColumnDifferences(inserter, "dem Backup");
            startProgress(backup.map.expectedEntries());
            PageCursor<VersionedValue<SearchRow>> cursor = backup.map.cursor();
            for (PageCursor.Item<VersionedValue<SearchRow>> item; (item = cursor.next()) != null; ) {
                if (item.isGap()) {
                    report.addBackupGap(item.gap(), item.problem());
                    continue;
                }
                tick();
                SearchRow row = backup.source.visibleRow(item.value());
                if (row != null) {
                    insertBackupRow(backup, item.key(), row, inserter);
                }
            }
            inserter.flush();
            collect(inserter);
            report.status = TableReport.Status.BACKUP;
        } catch (SourceTable.LayoutMismatchException e) {
            report.status = TableReport.Status.FEHLT;
            report.reason = reason + "; Backup: " + e.getMessage();
        }
    }

    private void startProgress(long total) {
        processed = 0;
        progressTotal = total;
    }

    private void tick() {
        if (++processed % 1000 == 0) {
            progress.update(targetLayout.table.toString(), processed, progressTotal);
        }
    }

    private void collect(TableInserter inserter) {
        report.insertFailures += inserter.failed();
        for (String failure : inserter.failures()) {
            report.note("Einfuegen fehlgeschlagen, " + failure);
        }
    }

    private void noteColumnDifferences(TableInserter inserter, String sourceLabel) {
        if (!inserter.droppedSourceColumns.isEmpty()) {
            report.note("Spalten aus " + sourceLabel + " ohne Gegenstueck in der Zieldatei (Werte entfallen): "
                    + inserter.droppedSourceColumns);
        }
        if (!inserter.defaultedTargetColumns.isEmpty()) {
            report.note("Spalten der Zieldatei, die in " + sourceLabel + " fehlen (bekommen DEFAULT/NULL): "
                    + inserter.defaultedTargetColumns);
        }
    }

    /** Die sichtbaren Zeilen des Backups in Schluesselreihenfolge, eine im Voraus gelesen.
     *  Unlesbare Bereiche des Backups werden nur protokolliert. */
    private final class BackupStream {

        private final SourceTable source;
        private final PageCursor<VersionedValue<SearchRow>> cursor;
        private Row next;

        private BackupStream(SourceTable source) {
            this.source = source;
            this.cursor = source.map.cursor();
            advance();
        }

        private void advance() {
            next = null;
            for (PageCursor.Item<VersionedValue<SearchRow>> item; (item = cursor.next()) != null; ) {
                if (item.isGap()) {
                    report.addBackupGap(item.gap(), item.problem());
                    continue;
                }
                SearchRow row = source.source.visibleRow(item.value());
                if (row != null) {
                    next = new Row(item.key(), row);
                    return;
                }
            }
        }

        boolean hasRow() {
            return next != null;
        }

        /** true, wenn die naechste Zeile vor {@code bound} liegt; {@code null} = keine Grenze. */
        boolean hasRowBefore(Long bound) {
            return next != null && (bound == null || next.key() < bound);
        }

        long peekKey() {
            return next.key();
        }

        Row take() {
            Row row = next;
            advance();
            return row;
        }

        record Row(long key, SearchRow row) {
        }
    }
}
