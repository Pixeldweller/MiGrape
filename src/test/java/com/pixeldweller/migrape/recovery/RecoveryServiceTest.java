package com.pixeldweller.migrape.recovery;

import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.db.ValueDataType;
import org.h2.mvstore.tx.TransactionStore;
import org.h2.result.SearchRow;
import org.h2.value.VersionedValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wiederherstellung aus beschaedigter Datei + Backup, geprueft gegen den echten Inhalt:
 * Vor der Beschaedigung wird der Stand beider Dateien per JDBC festgehalten. Danach muss die
 * Zieldatei genau das enthalten, was aus diesen beiden Staenden rekonstruierbar ist.
 *
 * Beschaedigt werden ein Blatt von AUFTRAG (ein Schluesselbereich unlesbar) und die Wurzel von
 * PROTOKOLL (ganze Tabelle unlesbar).
 */
class RecoveryServiceTest {

    @TempDir
    Path dir;

    private Path backup;
    private Path corrupt;
    private Path target;
    private Map<String, Map<String, String>> backupContent;
    private Map<String, Map<String, String>> latestContent;
    private KeyRange damagedRange;

    @BeforeEach
    void createDamagedDatabase() throws Exception {
        backup = dir.resolve("backup.mv.db");
        corrupt = dir.resolve("kaputt.mv.db");
        target = dir.resolve("out").resolve("gerettet.mv.db");
        RecoveryFixture.createBackup(backup);
        Files.copy(backup, corrupt);
        RecoveryFixture.modifyAfterBackup(corrupt);

        backupContent = RecoveryFixture.snapshotAll(backup);
        latestContent = RecoveryFixture.snapshotAll(corrupt);

        damagedRange = MvFileDamage.damageLeaf(corrupt, "AUFTRAG", 2);
        MvFileDamage.damageRoot(corrupt, "PROTOKOLL");
    }

    @Test
    @DisplayName("merge: lesbare Zeilen aus der defekten Datei, unlesbarer Bereich aus dem Backup")
    void mergeFillsDamagedRangeFromBackup() throws Exception {
        String corruptHash = sha256(corrupt);
        String backupHash = sha256(backup);

        RecoveryService.Result result = recover("merge");

        assertEquals(TableReport.Status.VOLLSTAENDIG, status(result, "KUNDE"));
        assertEquals(TableReport.Status.VOLLSTAENDIG, status(result, "POSITION"));
        assertEquals(TableReport.Status.ERGAENZT, status(result, "AUFTRAG"));
        assertEquals(TableReport.Status.BACKUP, status(result, "PROTOKOLL"));
        assertEquals(1, result.exitCode(), "nicht alles kam aus der defekten Datei");

        Map<String, String> expectedAuftrag = new TreeMap<>();
        latestContent.get("AUFTRAG").forEach((id, row) -> {
            if (!damagedRange.contains(Long.parseLong(id))) {
                expectedAuftrag.put(id, row);
            }
        });
        Map<String, String> fromBackup = new TreeMap<>();
        backupContent.get("AUFTRAG").forEach((id, row) -> {
            if (damagedRange.contains(Long.parseLong(id))) {
                fromBackup.put(id, row);
            }
        });
        assertFalse(fromBackup.isEmpty(), "der beschaedigte Bereich muss Backup-Zeilen enthalten");
        expectedAuftrag.putAll(fromBackup);

        try (Connection c = RecoveryFixture.open(target)) {
            assertEquals(latestContent.get("KUNDE"), RecoveryFixture.snapshot(c, "KUNDE"),
                    "KUNDE inkl. ENUM, CLOB, BLOB, UUID");
            assertEquals(latestContent.get("POSITION"), RecoveryFixture.snapshot(c, "POSITION"));
            assertEquals(expectedAuftrag, RecoveryFixture.snapshot(c, "AUFTRAG"),
                    "AUFTRAG: neuester Stand ausserhalb, Backup innerhalb von " + damagedRange);
            assertEquals(backupContent.get("PROTOKOLL"), RecoveryFixture.snapshot(c, "PROTOKOLL"));
        }

        TableReport auftrag = result.table(name("AUFTRAG"));
        assertEquals(1, auftrag.gapCount);
        assertEquals(fromBackup.size(), auftrag.fromBackup);
        assertTrue(auftrag.lostEntries() > 0);

        assertEquals(corruptHash, sha256(corrupt), "defekte Datei darf nicht veraendert werden");
        assertEquals(backupHash, sha256(backup), "Backup darf nicht veraendert werden");
    }

    @Test
    @DisplayName("Unlesbare LOB-Werte aus dem Backup ersetzt: Tabelle ERGAENZT, nicht VOLLSTAENDIG")
    void lobValuesFromBackupAreReported() throws Exception {
        MvFileDamage.damageFirstLobBlock(corrupt);

        RecoveryService.Result result = recover("merge");

        TableReport kunde = result.table(name("KUNDE"));
        assertEquals(0, kunde.gapCount, "die Tabellenseiten selbst sind intakt");
        assertTrue(kunde.cellsFromBackup > 0, "unlesbare LOBs muessen aus dem Backup kommen");
        assertEquals(0, kunde.cellsNulled + kunde.droppedRows);
        assertEquals(TableReport.Status.ERGAENZT, kunde.status);
        assertEquals(1, result.exitCode());
        try (Connection c = RecoveryFixture.open(target)) {
            // Die LOB-Spalten wurden seit dem Backup nicht geaendert: Backup-Wert = neuester Wert.
            assertEquals(latestContent.get("KUNDE"), RecoveryFixture.snapshot(c, "KUNDE"));
        }
    }

    @Test
    @DisplayName("Vergleich mit dem Backup stimmt mit dem echten Unterschied ueberein")
    void comparisonWithBackupMatchesRealDifferences() throws Exception {
        RecoveryService.Result result = recover("merge");
        TableReport kunde = result.table(name("KUNDE"));

        Map<String, String> before = backupContent.get("KUNDE");
        Map<String, String> after = latestContent.get("KUNDE");
        long identical = after.keySet().stream().filter(k -> after.get(k).equals(before.get(k))).count();
        long changed = after.keySet().stream().filter(k -> before.containsKey(k) && !after.get(k).equals(before.get(k)))
                .count();
        long added = after.keySet().stream().filter(k -> !before.containsKey(k)).count();

        assertTrue(changed > 0 && added > 0, "Fixture muss Aenderungen enthalten");
        assertEquals(identical, kunde.identical);
        assertEquals(changed, kunde.changed);
        assertEquals(added, kunde.newSinceBackup);
        assertEquals(Map.of("STATUS", changed), kunde.changedColumns,
                "nur STATUS wurde geaendert -- jede andere Spalte deutet auf eine falsche Zuordnung");
    }

    @Test
    @DisplayName("Zieldatei: Constraints, Original-Passwort, Identity und Sequenz zaehlen weiter")
    void targetIsUsableByTheApplication() throws Exception {
        recover("merge");

        // Die Zieldatei wurde mit "anders" angelegt, muss aber das Passwort des Originals haben.
        try (Connection c = RecoveryFixture.open(target); Statement s = c.createStatement()) {
            Set<String> constraints = new TreeSet<>();
            try (ResultSet rs = s.executeQuery("SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS "
                    + "WHERE TABLE_SCHEMA = 'PUBLIC'")) {
                while (rs.next()) {
                    constraints.add(rs.getString(1));
                }
            }
            assertTrue(constraints.containsAll(Set.of("UQ_KUNDE_NAME", "FK_AUFTRAG_KUNDE")), constraints.toString());
            assertEquals(3 + 2, constraints.size(), "3 Primaerschluessel + Unique + Fremdschluessel: " + constraints);

            long maxKunde = scalar(s, "SELECT MAX(ID) FROM KUNDE");
            s.execute("INSERT INTO KUNDE(STATUS, NAME) VALUES ('NEU', 'Neu nach Recovery')");
            assertTrue(scalar(s, "SELECT MAX(ID) FROM KUNDE") > maxKunde);

            long maxAuftrag = scalar(s, "SELECT MAX(ID) FROM AUFTRAG");
            long next = scalar(s, "SELECT NEXT VALUE FOR AUFTRAG_SEQ");
            assertTrue(next - 49 > maxAuftrag, "pooled-Optimizer (INCREMENT 50) darf keine vorhandene ID vergeben: "
                    + next + " vs. " + maxAuftrag);
        }
    }

    @Test
    @DisplayName("backup: beschaedigte Tabelle komplett aus dem Backup")
    void backupModeTakesDamagedTableFromBackup() throws Exception {
        RecoveryService.Result result = recover("backup");

        assertEquals(TableReport.Status.BACKUP, status(result, "AUFTRAG"));
        assertEquals(TableReport.Status.VOLLSTAENDIG, status(result, "KUNDE"));
        try (Connection c = RecoveryFixture.open(target)) {
            assertEquals(backupContent.get("AUFTRAG"), RecoveryFixture.snapshot(c, "AUFTRAG"));
            assertEquals(latestContent.get("KUNDE"), RecoveryFixture.snapshot(c, "KUNDE"));
        }
    }

    @Test
    @DisplayName("corrupt: nur lesbare Zeilen, keine aus dem Backup")
    void corruptModeKeepsOnlyReadableRows() throws Exception {
        RecoveryService.Result result = recover("corrupt");

        assertEquals(TableReport.Status.UNVOLLSTAENDIG, status(result, "AUFTRAG"));
        Map<String, String> expected = new TreeMap<>(latestContent.get("AUFTRAG"));
        expected.keySet().removeIf(id -> damagedRange.contains(Long.parseLong(id)));
        try (Connection c = RecoveryFixture.open(target)) {
            assertEquals(expected, RecoveryFixture.snapshot(c, "AUFTRAG"));
        }
    }

    @Test
    @DisplayName("Recovery-Modus des MVStore: stillschweigend ersetzte Seite wird als Luecke erkannt")
    void silentlyReplacedPageIsReportedAsGap() {
        try (MVStore store = new MVStore.Builder().fileName(corrupt.toString()).readOnly().recoveryMode().open()) {
            MVMap<Long, VersionedValue<SearchRow>> map = new TransactionStore(store, new ValueDataType())
                    .openMap("table." + MvFileDamage.tableId(store, "AUFTRAG"), null, null);

            // Die Groesse kommt aus den Elternknoten und zaehlt die verlorene Seite noch mit.
            assertEquals(latestContent.get("AUFTRAG").size(), map.sizeAsLong());
            if (!org.h2.mvstore.Page.class.desiredAssertionStatus()) {
                // So laeuft H2 im Betrieb: die Zeilen der kaputten Seite fehlen ohne Fehlermeldung.
                // (Mit -ea fuer org.h2 bricht H2 hier stattdessen mit einem AssertionError ab.)
                long viaIterator = 0;
                for (Long ignored : map.keySet()) {
                    viaIterator++;
                }
                assertEquals(latestContent.get("AUFTRAG").size() - countInRange(latestContent.get("AUFTRAG")),
                        viaIterator, "im Recovery-Modus fehlen die Zeilen der kaputten Seite ohne Fehlermeldung");
            }

            List<KeyRange> gaps = new ArrayList<>();
            PageCursor<VersionedValue<SearchRow>> cursor = new PageCursor<>(map.getRootPage());
            for (PageCursor.Item<VersionedValue<SearchRow>> item; (item = cursor.next()) != null; ) {
                if (item.isGap()) {
                    gaps.add(item.gap());
                }
            }
            assertEquals(List.of(damagedRange), gaps);
        }
    }

    @Test
    @DisplayName("Vorhandene Zieldatei wird ohne recover.target.overwrite nicht ueberschrieben")
    void existingTargetIsNotOverwritten() throws Exception {
        Files.createDirectories(target.getParent());
        Files.writeString(target, "nicht anfassen");
        assertThrows(IllegalStateException.class, () -> recover("merge"));
        assertEquals("nicht anfassen", Files.readString(target));
    }

    private long countInRange(Map<String, String> rows) {
        return rows.keySet().stream().filter(id -> damagedRange.contains(Long.parseLong(id))).count();
    }

    private RecoveryService.Result recover(String mode) throws Exception {
        Path config = dir.resolve("recover-" + mode + ".properties");
        Files.writeString(config, """
                recover.corrupt=%s
                recover.backup=%s
                recover.target=%s
                recover.damaged.tables=%s
                h2.user=sa
                h2.password=anders
                batch.size=97
                """.formatted(slashes(corrupt), slashes(backup), slashes(target), mode));
        return new RecoveryService(RecoveryConfig.load(config)).run();
    }

    private static TableReport.Status status(RecoveryService.Result result, String table) {
        return result.table(name(table)).status;
    }

    private static QualifiedName name(String table) {
        return new QualifiedName("PUBLIC", table);
    }

    private static String slashes(Path p) {
        return p.toAbsolutePath().toString().replace('\\', '/');
    }

    private static long scalar(Statement s, String sql) throws SQLException {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
}
