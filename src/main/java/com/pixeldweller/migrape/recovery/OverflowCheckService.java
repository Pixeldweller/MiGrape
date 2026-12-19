package com.pixeldweller.migrape.recovery;

import com.pixeldweller.migrape.util.Log;
import org.h2.result.SearchRow;
import org.h2.value.Value;
import org.h2.value.ValueNull;
import org.h2.value.VersionedValue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Kommando {@code check}: sucht in einer H2-Datei Zaehler und Werte, die kurz vor dem Ende ihres
 *  Wertebereichs stehen.
 *
 *  Geprueft werden
 *  <ul>
 *    <li>ganzzahlige und DECIMAL-Spalten (kleinster/groesster Wert gegen den Typ),</li>
 *    <li>Identity-Spalten und Sequenzen (naechster Wert gegen MAXVALUE/MINVALUE),</li>
 *    <li>Zeilenschluessel (_ROWID_) je Tabelle,</li>
 *    <li>interne Zaehler des MVStore: Map-IDs, Objekt-IDs, LOB-IDs, Version, Chunk-ID.</li>
 *  </ul>
 *  Gelesen wird wie bei {@code recover} roh und nur lesend; auch eine teilweise beschaedigte Datei
 *  laesst sich so pruefen. */
public final class OverflowCheckService {

    /** Chunk.MAX_ID: der MVStore nummeriert Chunks mit 26 Bit, jede Speicherung (Commit bzw.
     *  Hintergrund-Schreiben) verbraucht eine ID, und der Zaehler laeuft ueber Neustarts weiter.
     *  H2 2.2.x berechnet nach MAX_ID die ID 0 und lehnt sie im Chunk-Konstruktor selbst ab
     *  ("Invalid chunk id 0"): die Datei laesst sich dann nur noch lesen, nicht mehr beschreiben.
     *  H2 2.3.x laesst die ID 0 zu. Neu geschriebene Dateien (SHUTDOWN COMPACT, MVStoreTool -compact,
     *  recover) beginnen wieder bei 1. */
    static final long CHUNK_MAX_ID = (1L << 26) - 1;
    static final String CHUNK_ID = "MVStore: Chunk-ID (26 Bit)";
    private static final int TOP_ENTRIES = 15;

    private final RecoveryConfig config;
    private final List<Finding> findings = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();

    public OverflowCheckService(RecoveryConfig config) {
        this.config = config;
    }

    /** @return 0, wenn nichts die Warnschwelle erreicht; 1 sonst */
    public int run() throws SQLException {
        config.requireForCheck();
        if (config.backupFile != null) {
            analyze(config.backupFile, "Backup");
        }
        if (config.corruptFile != null) {
            analyze(config.corruptFile, "Defekte Datei");
        }
        return print();
    }

    List<Finding> findings() {
        return findings;
    }

    private void analyze(Path file, String label) throws SQLException {
        Log.info("---- Ueberlauf-Check: " + label + " (" + file + ") ----");
        try (MvStoreSource source = MvStoreSource.open(file, label)) {
            if (source.recoveryMode) {
                warn(label + ": nur im Recovery-Modus des MVStore lesbar");
            }
            source.problems().forEach(p -> warn(label + ": " + p));
            Map<String, Object> header = source.storeHeader();
            long version = hex(header.get("version"));
            long chunk = Math.max(hex(header.get("chunk")), source.lastChunkId());
            Log.info(String.format("%s: %,d Byte, Format %s, Version %,d, letzter Chunk %,d, %d Maps", label,
                    source.fileSize(), header.get("format"), version, chunk, source.mapCount()));

            add(label, "MVStore: Map-ID (int)", "hoechste vergebene ID", source.maxMapId(), Integer.MAX_VALUE, false);
            add(label, "MVStore: Version (long)", "Anzahl Commits", version, Long.MAX_VALUE, false);
            add(label, CHUNK_ID, chunkDetail(source, chunk), chunk, CHUNK_MAX_ID, false);
            if (chunk >= CHUNK_MAX_ID) {
                warn(label + ": Chunk-ID am Maximum -- H2 2.2.x kann diese Datei nicht mehr beschreiben "
                        + "('Invalid chunk id 0'), lesen geht weiterhin");
            }
            Long maxLob = source.maxLobId();
            if (maxLob != null) {
                add(label, "MVStore: LOB-ID (long)", "hoechste LOB-ID", maxLob, Long.MAX_VALUE, false);
            }

            MetaSnapshot meta = source.readMeta();
            meta.problems().forEach(p -> warn(label + ": " + p));
            int maxObjectId = meta.records().stream().mapToInt(SchemaRecord::id).max().orElse(0);
            add(label, "Objekt-ID (int)", "Tabellen, Indizes, Constraints, Sequenzen ...", maxObjectId,
                    Integer.MAX_VALUE, false);

            try (Connection scratch = DriverManager.getConnection("jdbc:h2:mem:migrape_check_"
                    + UUID.randomUUID().toString().replace("-", ""), "sa", "")) {
                for (SchemaReplay.Failure f : SchemaReplay.createStructure(scratch, meta.records())) {
                    if (f.record().isDataTable()) {
                        warn(label + ": Tabellendefinition nicht einspielbar, Tabelle nicht geprueft: " + f);
                    }
                }
                Map<QualifiedName, TableLayout> layouts = TableLayout.readAll(scratch);
                for (Map.Entry<QualifiedName, Integer> table : meta.tableIds().entrySet()) {
                    TableLayout layout = layouts.get(table.getKey());
                    if (layout != null) {
                        scanTable(label, source, table.getValue(), layout);
                    }
                }
                checkIdentities(label, scratch);
                checkSequences(label, scratch);
            }
        } catch (RuntimeException e) {
            warn(label + ": nicht pruefbar -- " + e.getMessage());
        }
    }

    private void scanTable(String label, MvStoreSource source, int tableId, TableLayout layout) {
        MvStoreSource.TableMap map = source.openTable(tableId, layout.columns.size());
        if (map.map() == null) {
            warn(label + ": " + layout.table + " nicht lesbar (" + map.problem() + ")");
            return;
        }
        int count = layout.columns.size();
        ColumnRange[] ranges = new ColumnRange[count];
        for (int i = 0; i < count; i++) {
            ranges[i] = ColumnRange.of(layout.columns.get(i));
        }
        long maxKey = 0;
        int gaps = 0;
        PageCursor<VersionedValue<SearchRow>> cursor = map.cursor();
        for (PageCursor.Item<VersionedValue<SearchRow>> item; (item = cursor.next()) != null; ) {
            if (item.isGap()) {
                gaps++;
                continue;
            }
            maxKey = Math.max(maxKey, item.key());
            SearchRow row = source.visibleRow(item.value());
            if (row == null) {
                continue;
            }
            if (row.getColumnCount() != count) {
                warn(label + ": " + layout.table + " passt nicht zum Schema (" + row.getColumnCount() + " statt "
                        + count + " Spalten), nicht geprueft");
                return;
            }
            for (int i = 0; i < count; i++) {
                if (ranges[i] != null) {
                    ranges[i].accept(row.getValue(i));
                }
            }
        }
        if (gaps > 0) {
            warn(label + ": " + layout.table + " hat " + gaps + " unlesbare(n) Bereich(e), Werte darin nicht geprueft");
        }
        add(label, "Zeilenschluessel " + layout.table, "_ROWID_ (long)", maxKey, Long.MAX_VALUE, false);
        for (ColumnRange range : ranges) {
            if (range != null && range.hasValues()) {
                findings.add(range.finding(label, layout.table));
            }
        }
    }

    private void checkIdentities(String label, Connection scratch) throws SQLException {
        String sql = "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, DATA_TYPE, IDENTITY_BASE, IDENTITY_INCREMENT, "
                + "IDENTITY_MAXIMUM, IDENTITY_MINIMUM FROM INFORMATION_SCHEMA.COLUMNS WHERE IS_IDENTITY = 'YES'";
        try (Statement stmt = scratch.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                long increment = rs.getLong(6);
                findings.add(new Finding(label, "Identity " + rs.getString(1) + "." + rs.getString(2) + "."
                        + rs.getString(3) + " (" + rs.getString(4) + ")", "naechster Wert",
                        BigDecimal.valueOf(rs.getLong(5)), BigDecimal.valueOf(increment >= 0 ? rs.getLong(7) : rs.getLong(8)),
                        false));
            }
        }
    }

    private void checkSequences(String label, Connection scratch) throws SQLException {
        String sql = "SELECT SEQUENCE_SCHEMA, SEQUENCE_NAME, DATA_TYPE, BASE_VALUE, INCREMENT, MAXIMUM_VALUE, "
                + "MINIMUM_VALUE FROM INFORMATION_SCHEMA.SEQUENCES";
        try (Statement stmt = scratch.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                long increment = rs.getLong(5);
                findings.add(new Finding(label, "Sequenz " + rs.getString(1) + "." + rs.getString(2) + " ("
                        + rs.getString(3) + ")", "naechster Wert", BigDecimal.valueOf(rs.getLong(4)),
                        BigDecimal.valueOf(increment >= 0 ? rs.getLong(6) : rs.getLong(7)), false));
            }
        }
    }

    /** Erklaerung zur Chunk-ID samt grober Prognose aus der bisherigen Rate (Chunks seit Anlage der
     *  Datei durch die Zeit bis zum letzten Chunk). */
    private static String chunkDetail(MvStoreSource source, long chunk) {
        String detail = "H2 2.2.x: danach 'Invalid chunk id 0', Datei nur noch lesbar";
        // Die Metadaten des neuesten Chunks stehen erst im naechsten Chunk im Layout -- dann den
        // vorletzten nehmen.
        long measured = chunk;
        Long millis = measured > 0 ? source.chunkTime(measured) : null;
        if (millis == null && chunk > 1) {
            measured = chunk - 1;
            millis = source.chunkTime(measured);
        }
        if (millis == null || millis < 3_600_000L) {
            return detail; // ohne Zeitangabe oder bei sehr junger Datei keine sinnvolle Rate
        }
        double perDay = measured / (millis / 86_400_000.0);
        detail += String.format("; bisher ~%,.0f Chunks/Tag", perDay);
        if (chunk < CHUNK_MAX_ID) {
            detail += ", Grenze in ca. " + formatDays((CHUNK_MAX_ID - chunk) / perDay);
        }
        return detail;
    }

    static String formatDays(double days) {
        if (days < 1) {
            return "weniger als 1 Tag";
        }
        if (days < 90) {
            return String.format("%.0f Tagen", days);
        }
        if (days < 3 * 365) {
            return String.format("%.0f Monaten", days / 30.44);
        }
        return String.format("%.0f Jahren", days / 365.25);
    }

    private void add(String label, String object, String detail, long value, long limit, boolean informational) {
        findings.add(new Finding(label, object, detail, BigDecimal.valueOf(value), BigDecimal.valueOf(limit),
                informational));
    }

    private void warn(String message) {
        warnings.add(message);
        Log.warn(message);
    }

    private int print() {
        double threshold = config.checkThresholdPercent;
        List<Finding> sorted = findings.stream()
                .sorted(Comparator.comparingDouble(Finding::percent).reversed()).toList();
        List<Finding> flagged = sorted.stream().filter(f -> f.isAbove(threshold)).toList();

        Log.info("---- Ergebnis Ueberlauf-Check (Warnschwelle " + threshold + " %) ----");
        Log.info(String.format("%10s  %-2s %-14s %-58s %26s %26s", "Auslastung", "", "Datei", "Objekt", "Wert", "Grenze"));
        int shown = 0;
        for (Finding f : sorted) {
            boolean above = f.isAbove(threshold);
            if (!above && shown >= TOP_ENTRIES) {
                continue;
            }
            shown++;
            Log.info(String.format("%10s  %-2s %-14s %-58s %,26d %,26d  %s", formatPercent(f.percent()),
                    above ? "!!" : "", f.file(), f.object(), f.value().toBigInteger(), f.limit().toBigInteger(),
                    f.detail()));
        }
        if (sorted.size() > shown) {
            Log.info("... " + (sorted.size() - shown) + " weitere Eintraege unter der Warnschwelle");
        }
        Log.info("Hinweis: Laeuft eine Spalte, Identity oder Sequenz ueber, lehnt H2 das Schreiben mit einem "
                + "SQL-Fehler ab ('Numeric value out of range', 'Sequence ... has run out of numbers'); die Datei "
                + "selbst bleibt dabei intakt. Anders die Chunk-ID: an ihrer Grenze kann H2 2.2.x die ganze Datei "
                + "nicht mehr beschreiben.");
        if (flagged.stream().anyMatch(f -> f.object().equals(CHUNK_ID))) {
            Log.warn("Chunk-ID an oder nahe der Grenze von " + String.format("%,d", CHUNK_MAX_ID) + ". Abhilfe: die "
                    + "Datei neu schreiben, dann beginnen die Chunk-IDs wieder bei 1, die Daten bleiben gleich. "
                    + "Vor der Grenze: SQL 'SHUTDOWN COMPACT'. An der Grenze bewirkt das nichts mehr (kein Fehler, "
                    + "aber die Datei bleibt gesperrt), dann auf einer KOPIE (das Werkzeug ersetzt die Datei): "
                    + "java -cp migrape.jar org.h2.mvstore.MVStoreTool -compact kopie.mv.db -- oder 'recover'. "
                    + "Dauerhaft: H2 2.3.x laesst die Chunk-ID 0 zu.");
        }
        if (flagged.isEmpty()) {
            Log.info("Kein Wert erreicht die Warnschwelle von " + threshold + " %.");
            return warnings.isEmpty() ? 0 : 1;
        }
        Log.warn(flagged.size() + " Wert(e) bei oder ueber " + threshold + " % ihres Wertebereichs");
        return 1;
    }

    private static String formatPercent(double percent) {
        if (percent > 0 && percent < 0.01) {
            return "<0,01 %";
        }
        return String.format("%.2f %%", percent);
    }

    private static long hex(Object value) {
        try {
            return value == null ? -1 : Long.parseLong(value.toString(), 16);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Ein gepruefter Zaehler oder Wert und die Grenze seines Wertebereichs (gleiches Vorzeichen). */
    record Finding(String file, String object, String detail, BigDecimal value, BigDecimal limit,
                   boolean informational) {

        double percent() {
            if (limit.signum() == 0 || value.signum() == 0 || value.signum() != limit.signum()) {
                return 0;
            }
            return value.divide(limit, MathContext.DECIMAL64).doubleValue() * 100;
        }

        boolean isAbove(double threshold) {
            return !informational && percent() >= threshold;
        }
    }

    /** Kleinster und groesster Wert einer Zahlenspalte. */
    private static final class ColumnRange {
        private final TableLayout.Column column;
        private final BigDecimal min;
        private final BigDecimal max;
        private BigDecimal lowest;
        private BigDecimal highest;

        private ColumnRange(TableLayout.Column column, BigDecimal min, BigDecimal max) {
            this.column = column;
            this.min = min;
            this.max = max;
        }

        /** @return null fuer Spalten ohne festen Wertebereich */
        static ColumnRange of(TableLayout.Column column) {
            return switch (column.dataType()) {
                case "TINYINT" -> new ColumnRange(column, BigDecimal.valueOf(Byte.MIN_VALUE), BigDecimal.valueOf(Byte.MAX_VALUE));
                case "SMALLINT" -> new ColumnRange(column, BigDecimal.valueOf(Short.MIN_VALUE), BigDecimal.valueOf(Short.MAX_VALUE));
                case "INTEGER" -> new ColumnRange(column, BigDecimal.valueOf(Integer.MIN_VALUE), BigDecimal.valueOf(Integer.MAX_VALUE));
                case "BIGINT" -> new ColumnRange(column, BigDecimal.valueOf(Long.MIN_VALUE), BigDecimal.valueOf(Long.MAX_VALUE));
                case "NUMERIC", "DECIMAL" -> {
                    Integer precision = column.numericPrecision();
                    int scale = column.numericScale() == null ? 0 : column.numericScale();
                    if (precision == null || precision - scale <= 0) {
                        yield null;
                    }
                    BigDecimal limit = new BigDecimal(BigInteger.TEN.pow(precision - scale));
                    yield new ColumnRange(column, limit.negate(), limit);
                }
                default -> null;
            };
        }

        void accept(Value value) {
            if (value == null || value == ValueNull.INSTANCE) {
                return;
            }
            BigDecimal v;
            try {
                v = value.getBigDecimal();
            } catch (RuntimeException e) {
                return;
            }
            if (lowest == null || v.compareTo(lowest) < 0) {
                lowest = v;
            }
            if (highest == null || v.compareTo(highest) > 0) {
                highest = v;
            }
        }

        boolean hasValues() {
            return highest != null;
        }

        Finding finding(String label, QualifiedName table) {
            String object = "Spalte " + table + "." + column.name() + " (" + column.dataType() + ")";
            Finding high = new Finding(label, object, "MAX", highest, max, false);
            Finding low = new Finding(label, object, "MIN", lowest, min, false);
            return low.percent() > high.percent() ? low : high;
        }
    }
}
