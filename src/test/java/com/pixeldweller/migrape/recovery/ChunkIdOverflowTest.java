package com.pixeldweller.migrape.recovery;

import org.h2.engine.SessionLocal;
import org.h2.jdbc.JdbcConnection;
import org.h2.mvstore.FileStore;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.MVStoreTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ueberlauf der Chunk-ID in H2 2.2.224: Der MVStore nummeriert Chunks mit 26 Bit. Nach
 *  67.108.863 berechnet er die ID 0, und der Chunk-Konstruktor lehnt sie ab ("Invalid chunk id 0").
 *  Der MVStore bricht ab, und auch nach einem Neustart scheitert jeder Schreibversuch. Die Datei
 *  selbst ist intakt.
 *
 *  <p>Bis zur Grenze zu schreiben dauert im Betrieb Monate bis Jahre. Der Test setzt den Zaehler
 *  der laufenden Datenbank deshalb per Reflection kurz davor; geschrieben wird danach ganz normal
 *  ueber SQL. */
class ChunkIdOverflowTest {

    private static final int MAX_ID = (int) OverflowCheckService.CHUNK_MAX_ID;

    @TempDir
    Path dir;

    private Path app;
    private Path backup;
    private SQLException writeFailure;

    @BeforeEach
    void runIntoChunkIdLimit() throws Exception {
        app = dir.resolve("app.mv.db");
        backup = dir.resolve("backup.mv.db");
        try (Connection c = connect(app, "")) {
            execute(c, "CREATE TABLE KUNDE (ID INT PRIMARY KEY, NAME VARCHAR(50))");
            insert(c, 1, 100);
        }
        Files.copy(app, backup);

        try (Connection c = connect(app, "")) {
            setLastChunkId(c, MAX_ID - 1);
            for (int round = 0; round < 3 && writeFailure == null; round++) {
                try {
                    insert(c, 101 + 10 * round, 110 + 10 * round);
                    execute(c, "CHECKPOINT");
                    removeHelperEntry(c, MAX_ID - 1);
                } catch (SQLException e) {
                    writeFailure = e;
                }
            }
        } catch (SQLException closing) {
            // Nach dem Abbruch des MVStore scheitert auch das Schliessen.
        }
    }

    @Test
    @DisplayName("H2 2.2.224 bricht an der Grenze mit 'Invalid chunk id 0' ab, auch nach dem Neustart")
    void h2StopsWritingAtTheLimit() {
        assertNotNull(writeFailure, "H2 haette an der Chunk-ID-Grenze abbrechen muessen");
        assertTrue(messages(writeFailure).contains("Invalid chunk id 0"), messages(writeFailure));

        SQLException afterRestart = assertThrows(SQLException.class, () -> {
            try (Connection c = connect(app, "")) {
                insert(c, 900, 900);
                execute(c, "CHECKPOINT");
            }
        });
        assertTrue(messages(afterRestart).contains("Invalid chunk id 0"), messages(afterRestart));
    }

    @Test
    @DisplayName("Die Datei bleibt lesbar: alles bis zum letzten gespeicherten Chunk ist da")
    void fileStaysReadable() throws Exception {
        Map<Integer, String> rows = readOnly(app);
        assertTrue(rows.keySet().containsAll(IntStream.rangeClosed(1, 110).boxed().toList()),
                "Zeilen bis zum Chunk " + MAX_ID + " muessen gespeichert sein: " + rows.keySet());
    }

    @Test
    @DisplayName("check meldet die Chunk-ID an der Grenze")
    void checkReportsTheChunkId() throws Exception {
        Path config = dir.resolve("check.properties");
        Files.writeString(config, "recover.corrupt=" + slashes(app) + "\nrecover.backup=" + slashes(backup) + "\n");
        OverflowCheckService check = new OverflowCheckService(RecoveryConfig.load(config));

        assertEquals(1, check.run());
        OverflowCheckService.Finding stuck = chunkFinding(check, "Defekte Datei");
        assertEquals(MAX_ID, stuck.value().intValue());
        assertTrue(stuck.isAbove(80));
        assertTrue(chunkFinding(check, "Backup").value().intValue() < 100);
    }

    @Test
    @DisplayName("Abhilfe 1: MVStoreTool -compact auf einer Kopie, danach schreibt H2 wieder")
    void compactedCopyIsWritableAgain() throws Exception {
        Map<Integer, String> before = readOnly(app);
        Path copy = dir.resolve("kopie.mv.db");
        Files.copy(app, copy);

        MVStoreTool.compact(copy.toString(), false);

        try (Connection c = connect(copy, "")) {
            insert(c, 900, 900);
            execute(c, "CHECKPOINT");
        }
        Map<Integer, String> after = readOnly(copy);
        assertEquals("Kunde 900", after.remove(900));
        assertEquals(before, after);
    }

    @Test
    @DisplayName("Abhilfe 2: recover uebernimmt alles aus der Datei in eine neue, beschreibbare Datei")
    void recoverMovesEverythingToAWritableFile() throws Exception {
        Map<Integer, String> before = readOnly(app);
        Path target = dir.resolve("out/gerettet.mv.db");
        Path config = dir.resolve("recover.properties");
        Files.writeString(config, "recover.corrupt=" + slashes(app) + "\nrecover.backup=" + slashes(backup)
                + "\nrecover.target=" + slashes(target) + "\n");

        RecoveryService.Result result = new RecoveryService(RecoveryConfig.load(config)).run();

        assertEquals(TableReport.Status.VOLLSTAENDIG, result.table(new QualifiedName("PUBLIC", "KUNDE")).status);
        assertEquals(0, result.exitCode());
        try (Connection c = connect(target, "")) {
            insert(c, 900, 900);
            execute(c, "CHECKPOINT");
        }
        Map<Integer, String> after = readOnly(target);
        after.remove(900);
        assertEquals(before, after);
    }

    @Test
    @DisplayName("SHUTDOWN COMPACT hilft an der Grenze nicht mehr: kein Fehler, aber die Datei bleibt gesperrt")
    void shutdownCompactNoLongerHelpsAtTheLimit() throws Exception {
        try (Connection c = connect(app, "")) {
            execute(c, "SHUTDOWN COMPACT");
        }

        assertEquals(MAX_ID, lastChunkId(app));
        SQLException write = assertThrows(SQLException.class, () -> {
            try (Connection c = connect(app, "")) {
                insert(c, 900, 900);
                execute(c, "CHECKPOINT");
            }
        });
        assertTrue(messages(write).contains("Invalid chunk id 0"), messages(write));
    }

    @Test
    @DisplayName("Vorbeugung: SHUTDOWN COMPACT vor der Grenze setzt die Chunk-ID zurueck")
    void shutdownCompactBeforeTheLimitResetsTheCounter() throws Exception {
        Path early = dir.resolve("frueh.mv.db");
        Files.copy(backup, early);
        int nearLimit = MAX_ID - 1000;
        try (Connection c = connect(early, "")) {
            setLastChunkId(c, nearLimit);
            insert(c, 101, 110);
            execute(c, "CHECKPOINT");
            removeHelperEntry(c, nearLimit);
        }
        assertTrue(lastChunkId(early) > nearLimit, "Chunk-ID " + lastChunkId(early));

        try (Connection c = connect(early, "")) {
            execute(c, "SHUTDOWN COMPACT");
        }

        assertTrue(lastChunkId(early) < 100, "Chunk-ID nach SHUTDOWN COMPACT: " + lastChunkId(early));
        try (Connection c = connect(early, "")) {
            insert(c, 900, 900);
            execute(c, "CHECKPOINT");
        }
        assertEquals(111, readOnly(early).size());
    }

    // ---- Hilfen ---------------------------------------------------------------------------

    /** Setzt den Zaehler des FileStore. serializeAndStore sucht ueber die letzte ID den letzten Chunk
     *  (fuer dessen Zeitstempel), deshalb kommt der bisherige letzte Chunk voruebergehend auch unter
     *  der neuen ID in die Chunk-Tabelle. */
    private static void setLastChunkId(Connection c, int chunkId) throws Exception {
        FileStore<?> fileStore = fileStore(c);
        ReentrantLock lock = (ReentrantLock) field("serializationLock").get(fileStore);
        lock.lock();
        try {
            Field lastChunkId = field("lastChunkId");
            Map<Integer, Object> chunks = chunks(fileStore);
            chunks.put(chunkId, chunks.get(lastChunkId.getInt(fileStore)));
            lastChunkId.setInt(fileStore, chunkId);
        } finally {
            lock.unlock();
        }
    }

    /** Entfernt den Hilfseintrag von {@link #setLastChunkId}, sobald H2 dahinter einen echten Chunk
     *  geschrieben hat. */
    private static void removeHelperEntry(Connection c, int helperId) throws Exception {
        FileStore<?> fileStore = fileStore(c);
        ReentrantLock lock = (ReentrantLock) field("serializationLock").get(fileStore);
        lock.lock();
        try {
            Map<Integer, Object> chunks = chunks(fileStore);
            Object helper = chunks.get(helperId);
            if (helper != null && field("lastChunkId").getInt(fileStore) > helperId) {
                chunks.remove(helperId, helper);
            }
        } finally {
            lock.unlock();
        }
    }

    private static long lastChunkId(Path mvDb) {
        try (MvStoreSource source = MvStoreSource.open(mvDb, mvDb.getFileName().toString())) {
            return source.lastChunkId();
        }
    }

    private static FileStore<?> fileStore(Connection c) {
        SessionLocal session = (SessionLocal) ((JdbcConnection) c).getSession();
        MVStore store = session.getDatabase().getStore().getMvStore();
        return store.getFileStore();
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, Object> chunks(FileStore<?> fileStore) throws Exception {
        return (Map<Integer, Object>) field("chunks").get(fileStore);
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field f = FileStore.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static OverflowCheckService.Finding chunkFinding(OverflowCheckService check, String file) {
        return check.findings().stream()
                .filter(f -> f.file().equals(file) && f.object().equals(OverflowCheckService.CHUNK_ID))
                .findFirst().orElseThrow();
    }

    private static Connection connect(Path mvDb, String options) throws SQLException {
        return DriverManager.getConnection(RecoveryFixture.url(mvDb) + options, RecoveryFixture.USER,
                RecoveryFixture.PASSWORD);
    }

    private static Map<Integer, String> readOnly(Path mvDb) throws SQLException {
        Map<Integer, String> rows = new TreeMap<>();
        try (Connection c = connect(mvDb, ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r");
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT ID, NAME FROM KUNDE")) {
            while (rs.next()) {
                rows.put(rs.getInt(1), rs.getString(2));
            }
        }
        return rows;
    }

    private static void insert(Connection c, int from, int to) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO KUNDE VALUES (?, ?)")) {
            for (int id = from; id <= to; id++) {
                ps.setInt(1, id);
                ps.setString(2, "Kunde " + id);
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String messages(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            sb.append(cur).append(" | ");
        }
        return sb.toString();
    }

    private static String slashes(Path p) {
        return p.toAbsolutePath().toString().replace('\\', '/');
    }
}
