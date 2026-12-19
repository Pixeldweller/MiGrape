package com.pixeldweller.migrape.recovery;

import org.h2.result.SearchRow;
import org.h2.value.Value;
import org.h2.value.VersionedValue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wie H2 2.2 ENUM-Werte speichert -- und warum eine Zuordnung ueber die rohe Zahl schiefgeht,
 * wenn man nicht weiss, ab welcher Zahl gezaehlt wird.
 */
class EnumStorageTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("H2 speichert die Ordinalzahl 1-basiert, auch ueber 15 (anderes Byteformat)")
    void storedOrdinalIsOneBased() throws Exception {
        Path file = createEnumTable("standard", "");
        List<Value> raw = rawColumn(file, 1);

        assertEquals(List.of(1, 2, 3, 17, 20), raw.stream().map(Value::getInt).toList(),
                "ROT=1, GRUEN=2, BLAU=3, Q=17, T=20");
        raw.forEach(v -> assertEquals(Value.INTEGER, v.getValueType(),
                "ohne Spalteninformation ist ein ENUM nicht von einem INTEGER zu unterscheiden"));

        assertEquals(List.of("ROT", "GRUEN", "BLAU", "Q", "T"), decoded(file, 1));
    }

    @Test
    @DisplayName("Mit ZERO_BASED_ENUMS gespeicherte Daten brauchen recover.enum.ordinal.base=0")
    void zeroBasedEnumsNeedBaseZero() throws Exception {
        Path file = createEnumTable("nullbasiert", ";ZERO_BASED_ENUMS=TRUE");

        assertEquals(List.of(0, 1, 2, 16, 19), rawColumn(file, 1).stream().map(Value::getInt).toList());
        assertEquals(List.of("ROT", "GRUEN", "BLAU", "Q", "T"), decoded(file, 0));

        List<Object> wrongBase = decodedCells(file, 1);
        assertInstanceOf(SourceTable.BadCell.class, wrongBase.get(0), "Ordinalzahl 0 gibt es 1-basiert nicht");
        assertEquals("ROT", wrongBase.get(1), "um eins verschoben -- genau der Fehler aus einem falsch zaehlenden Dump");
    }

    private Path createEnumTable(String name, String urlSuffix) throws SQLException {
        Path file = dir.resolve(name + ".mv.db");
        String labels = "'ROT', 'GRUEN', 'BLAU', 'D', 'E', 'F', 'G', 'H', 'I', 'J', 'K', 'L', 'M', 'N', 'O', 'P', "
                + "'Q', 'R', 'S', 'T'";
        try (Connection c = DriverManager.getConnection(RecoveryFixture.url(file) + urlSuffix, "sa", "");
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE FARBE(ID INT PRIMARY KEY, WERT ENUM(" + labels + "))");
            s.execute("INSERT INTO FARBE VALUES (1, 'ROT'), (2, 'GRUEN'), (3, 'BLAU'), (4, 'Q'), (5, 'T')");
        }
        return file;
    }

    private static List<Value> rawColumn(Path file, int column) {
        List<Value> values = new ArrayList<>();
        try (MvStoreSource source = MvStoreSource.open(file, "Test")) {
            int id = source.readMeta().tableIds().get(new QualifiedName("PUBLIC", "FARBE"));
            PageCursor<VersionedValue<SearchRow>> cursor = source.openTable(id, 0).cursor();
            for (PageCursor.Item<VersionedValue<SearchRow>> item; (item = cursor.next()) != null; ) {
                values.add(source.visibleRow(item.value()).getValue(column));
            }
        }
        return values;
    }

    private static List<String> decoded(Path file, int base) throws SQLException {
        List<Object> cells = decodedCells(file, base);
        cells.forEach(c -> assertTrue(c instanceof String, "kein Label: " + c));
        return cells.stream().map(String.class::cast).toList();
    }

    private static List<Object> decodedCells(Path file, int base) throws SQLException {
        List<Object> cells = new ArrayList<>();
        try (MvStoreSource source = MvStoreSource.open(file, "Test");
             Connection scratch = DriverManager.getConnection("jdbc:h2:mem:enumtest" + base + file.hashCode(), "sa", "")) {
            MetaSnapshot meta = source.readMeta();
            SchemaReplay.createStructure(scratch, meta.records());
            Map<QualifiedName, TableLayout> layouts = TableLayout.readAll(scratch);
            QualifiedName table = new QualifiedName("PUBLIC", "FARBE");
            int id = meta.tableIds().get(table);
            TableLayout layout = layouts.get(table);
            SourceTable sourceTable = new SourceTable(source, id, layout, source.openTable(id, 2), base);
            PageCursor<VersionedValue<SearchRow>> cursor = sourceTable.map.cursor();
            for (PageCursor.Item<VersionedValue<SearchRow>> item; (item = cursor.next()) != null; ) {
                cells.add(sourceTable.decode(source.visibleRow(item.value()))[1]);
            }
        }
        return cells;
    }
}
