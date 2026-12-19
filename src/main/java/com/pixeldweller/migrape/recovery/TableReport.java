package com.pixeldweller.migrape.recovery;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Was mit einer Tabelle passiert ist -- fuer die Zusammenfassung am Ende des Laufs. */
final class TableReport {

    private static final int MAX_LISTED = 10;

    enum Status {
        VOLLSTAENDIG("komplett aus der defekten Datei"),
        ERGAENZT("defekte Datei, unlesbare Bereiche aus dem Backup ergaenzt"),
        UNVOLLSTAENDIG("defekte Datei, unlesbare Bereiche fehlen"),
        BACKUP("komplett aus dem Backup"),
        FEHLT("keine Daten");

        final String description;

        Status(String description) {
            this.description = description;
        }
    }

    final QualifiedName table;
    Status status = Status.FEHLT;
    String reason;

    /** Eintraege laut B-Baum der defekten Datei, inkl. unlesbarer Seiten; -1 = unbekannt. */
    long expectedEntries = -1;
    /** Eintraege, die aus der defekten Datei gelesen werden konnten (auch nicht sichtbare). */
    long entriesSeen;
    long fromCorrupt;
    long fromBackup;

    long identical;
    long changed;
    long newSinceBackup;
    long onlyInBackup;
    final Map<String, Long> changedColumns = new TreeMap<>();

    long pendingRows;
    long droppedRows;
    long cellsFromBackup;
    long cellsNulled;
    long insertFailures;

    int gapCount;
    final List<String> gaps = new ArrayList<>();
    int backupGapCount;
    final List<String> backupGaps = new ArrayList<>();
    final List<String> notes = new ArrayList<>();

    TableReport(QualifiedName table) {
        this.table = table;
    }

    void addGap(KeyRange range, String problem) {
        gapCount++;
        if (gaps.size() < MAX_LISTED) {
            gaps.add(range + ": " + problem);
        }
    }

    void addBackupGap(KeyRange range, String problem) {
        backupGapCount++;
        if (backupGaps.size() < MAX_LISTED) {
            backupGaps.add(range + ": " + problem);
        }
    }

    void note(String text) {
        if (notes.size() < 3 * MAX_LISTED) {
            notes.add(text);
        }
    }

    void columnChanged(String column) {
        changedColumns.merge(column, 1L, Long::sum);
    }

    /** Beim Neustart aus dem Backup: Zeilen- und Vergleichszaehler zuruecksetzen. Die Luecken der
     *  defekten Datei bleiben stehen -- sie sind der Grund fuer den Neustart. */
    void resetCounters() {
        fromCorrupt = 0;
        fromBackup = 0;
        identical = 0;
        changed = 0;
        newSinceBackup = 0;
        onlyInBackup = 0;
        changedColumns.clear();
        droppedRows = 0;
        cellsFromBackup = 0;
        cellsNulled = 0;
        insertFailures = 0;
    }

    long inserted() {
        return fromCorrupt + fromBackup - insertFailures;
    }

    /** Geschaetzte Anzahl Eintraege, die in unlesbaren Seiten lagen. */
    long lostEntries() {
        return expectedEntries < 0 || gapCount == 0 ? 0 : Math.max(0, expectedEntries - entriesSeen);
    }
}
