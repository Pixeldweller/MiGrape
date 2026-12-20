package com.pixeldweller.migrape.recovery;

import com.pixeldweller.migrape.util.Log;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/** Kommando {@code recover}: rettet die Daten einer beschaedigten H2-Datei mit Hilfe eines intakten
 *  Backups in eine neue, dritte Datei.
 *
 *  <ol>
 *    <li>Beide Dateien werden nur lesend auf MVStore-Ebene geoeffnet ({@link MvStoreSource}).</li>
 *    <li>Das Schema der Zieldatei stammt aus der defekten Datei, wenn deren Metadaten vollstaendig
 *        lesbar sind (neuester Stand, inkl. Sequenz- und Identity-Zaehler) -- sonst aus dem Backup.</li>
 *    <li>Jede Tabelle wird einzeln wiederhergestellt ({@link TableRecovery}): lesbare Zeilen aus der
 *        defekten Datei, unlesbare Bereiche je nach {@code recover.damaged.tables} aus dem Backup.
 *        Nicht lesbare Tabellen kommen komplett aus dem Backup.</li>
 *    <li>Danach Indizes, Constraints, Trigger, Rechte; Identity/Sequenzen werden nachgezogen und
 *        verwaiste Fremdschluessel gemeldet.</li>
 *  </ol>
 *  Die defekte Datei und das Backup werden nie veraendert. */
public final class RecoveryService {

    private final RecoveryConfig config;
    private final List<String> warnings = new ArrayList<>();

    public RecoveryService(RecoveryConfig config) {
        this.config = config;
    }

    public Result run() throws SQLException, IOException {
        config.requireForRecovery();
        prepareTarget();
        Log.info("Wiederherstellung: defekte Datei " + config.corruptFile + " + Backup " + config.backupFile
                + " -> " + config.targetFile + " (teilweise lesbare Tabellen: "
                + config.damagedTables.name().toLowerCase(Locale.ROOT) + ", ENUM-Ordinalzahlen ab "
                + config.enumOrdinalBase + ")");

        try (MvStoreSource corrupt = MvStoreSource.open(config.corruptFile, "Defekte Datei");
             MvStoreSource backup = openBackup()) {
            logSourceProblems(corrupt);
            logSourceProblems(backup);
            MetaSnapshot corruptMeta = corrupt.readMeta();
            MetaSnapshot backupMeta = backup == null ? new MetaSnapshot(List.of(), false, List.of())
                    : backup.readMeta();
            logMeta("Defekte Datei", corruptMeta);
            if (backup != null) {
                logMeta("Backup", backupMeta);
            }

            try (Connection corruptSchema = openScratch(); Connection backupSchema = openScratch()) {
                List<SchemaReplay.Failure> corruptFailures =
                        SchemaReplay.createStructure(corruptSchema, corruptMeta.records());
                Map<QualifiedName, TableLayout> corruptLayouts = TableLayout.readAll(corruptSchema);
                SchemaReplay.createStructure(backupSchema, backupMeta.records());
                Map<QualifiedName, TableLayout> backupLayouts = TableLayout.readAll(backupSchema);

                Sources sources = new Sources(corrupt, corruptMeta, corruptLayouts, backup, backupMeta, backupLayouts);
                SchemaChoice schema = chooseSchema(corruptMeta, corruptFailures, backupMeta);
                return restoreInto(sources, schema);
            }
        }
    }

    private Result restoreInto(Sources sources, SchemaChoice schema) throws SQLException {
        try (Connection target = createTarget()) {
            for (SchemaReplay.Failure f : SchemaReplay.createStructure(target, schema.records())) {
                warn("Schema: " + f);
            }
            Map<QualifiedName, TableLayout> targetLayouts = TableLayout.readAll(target);
            Map<QualifiedName, Integer> tables = new MetaSnapshot(schema.records(), true, List.of()).tableIds();
            Log.info("Zieldatei angelegt, Schema aus: " + schema.source() + " (" + tables.size() + " Tabelle(n))");

            List<TableReport> reports = new ArrayList<>();
            for (QualifiedName table : tables.keySet()) {
                reports.add(recoverTable(target, table, targetLayouts.get(table), sources));
            }

            for (SchemaReplay.Failure f : SchemaReplay.createDependents(target, schema.records())) {
                warn("Index/Constraint/Trigger/Recht nicht angelegt: " + f);
            }
            for (SchemaReplay.Failure f : SchemaReplay.restoreUserCredentials(target, schema.records())) {
                warn("Passwort nicht uebernommen: " + f);
            }
            TargetChecks.adjustIdentities(target).forEach(Log::info);
            TargetChecks.adjustHibernateSequences(target).forEach(Log::info);
            for (String orphan : TargetChecks.findOrphans(target)) {
                warn("Verwaister Fremdschluessel: " + orphan);
            }

            Map<QualifiedName, Long> counts = new LinkedHashMap<>();
            for (TableReport r : reports) {
                long count = TargetChecks.count(target, r.table);
                counts.put(r.table, count);
                if (count != r.inserted()) {
                    warn(r.table + ": " + count + " Zeilen in der Zieldatei, erwartet " + r.inserted());
                }
            }
            target.commit();

            listUnusedSources(sources, tables.keySet());
            Result result = new Result(reports, counts, List.copyOf(warnings), schema.source());
            printSummary(result);
            return result;
        }
    }

    private TableReport recoverTable(Connection target, QualifiedName table, TableLayout targetLayout,
                                     Sources sources) throws SQLException {
        if (targetLayout == null) {
            TableReport r = new TableReport(table);
            r.reason = "Tabelle konnte in der Zieldatei nicht angelegt werden";
            warn(table + ": " + r.reason);
            return r;
        }
        Resolved corrupt = sources.resolveCorrupt(table);
        Resolved backup = sources.resolveBackup(table);
        try {
            TableReport r = new TableRecovery(target, targetLayout, corrupt.table(), corrupt.problem(),
                    backup.table(), backup.problem(), config.damagedTables, config.batchSize).run();
            if (corrupt.note() != null) {
                r.note(corrupt.note());
            }
            Log.info(String.format("%-32s %-14s %,d aus defekter Datei, %,d aus Backup%s", table, r.status,
                    r.fromCorrupt, r.fromBackup, r.reason == null ? "" : " (" + r.reason + ")"));
            return r;
        } catch (SQLException | RuntimeException e) {
            target.rollback();
            TableReport r = new TableReport(table);
            r.status = TableReport.Status.UNVOLLSTAENDIG;
            r.reason = "Abbruch: " + PageCursor.describe(e);
            Log.error(table + ": Wiederherstellung abgebrochen", e);
            return r;
        }
    }

    /** Schema der Zieldatei: das der defekten Datei, wenn es vollstaendig lesbar ist und sich
     *  einspielen laesst -- es ist der neueste Stand. Sonst das des Backups. */
    private SchemaChoice chooseSchema(MetaSnapshot corruptMeta, List<SchemaReplay.Failure> corruptFailures,
                                      MetaSnapshot backupMeta) {
        List<SchemaReplay.Failure> tableFailures = corruptFailures.stream()
                .filter(f -> f.record().isDataTable()).toList();
        if (corruptMeta.complete() && !corruptMeta.tableIds().isEmpty() && tableFailures.isEmpty()) {
            return new SchemaChoice(corruptMeta.records(), "defekte Datei (Metadaten vollstaendig lesbar)");
        }
        if (backupMeta.records().isEmpty()) {
            throw new IllegalStateException("Weder die defekte Datei noch das Backup liefern ein lesbares Schema");
        }
        tableFailures.forEach(f -> warn("Schema der defekten Datei: " + f));
        warn("Metadaten der defekten Datei unvollstaendig -- Schema der Zieldatei kommt aus dem Backup. "
                + "Seit dem Backup angelegte Tabellen/Spalten fehlen darin.");
        return new SchemaChoice(withFresherSequences(backupMeta, corruptMeta), "Backup (Metadaten der defekten "
                + "Datei unvollstaendig)");
    }

    /** Sequenzstaende stehen im Meta-SQL ({@code RESTART WITH ...}). Ist der Eintrag in der defekten
     *  Datei noch lesbar, ist er neuer als der im Backup. */
    private static List<SchemaRecord> withFresherSequences(MetaSnapshot backupMeta, MetaSnapshot corruptMeta) {
        Map<Integer, SchemaRecord> corruptById = new HashMap<>();
        corruptMeta.records().forEach(r -> corruptById.put(r.id(), r));
        List<SchemaRecord> result = new ArrayList<>();
        int replaced = 0;
        for (SchemaRecord r : backupMeta.records()) {
            SchemaRecord newer = corruptById.get(r.id());
            if (r.type() == SchemaRecord.SEQUENCE && newer != null && newer.type() == SchemaRecord.SEQUENCE
                    && newer.sequenceName().equals(r.sequenceName()) && !newer.sql().equals(r.sql())) {
                result.add(newer);
                replaced++;
            } else {
                result.add(r);
            }
        }
        if (replaced > 0) {
            Log.info(replaced + " Sequenzstand/-staende aus der defekten Datei uebernommen");
        }
        return result;
    }

    private MvStoreSource openBackup() {
        try {
            return MvStoreSource.open(config.backupFile, "Backup");
        } catch (RuntimeException e) {
            warn("Backup nicht lesbar, es wird nur die defekte Datei verwendet: " + e.getMessage());
            return null;
        }
    }

    private void logSourceProblems(MvStoreSource source) {
        if (source == null) {
            return;
        }
        if (source.recoveryMode) {
            warn(source.label + ": nur im Recovery-Modus des MVStore lesbar (aelterer, vollstaendiger Stand der "
                    + "Datei; die letzten Schreibvorgaenge koennen fehlen)");
        }
        source.problems().forEach(p -> warn(source.label + ": " + p));
        noteChunkIdLimit(source);
    }

    /** An der Chunk-ID-Grenze ist eine Datei nicht beschaedigt; H2 2.2.x kann sie nur nicht mehr
     *  beschreiben (siehe {@link OverflowCheckService#CHUNK_MAX_ID}). Die Zieldatei beginnt wieder
     *  bei Chunk 1. Kein Warnzaehler: am Ergebnis aendert das nichts. */
    private static void noteChunkIdLimit(MvStoreSource source) {
        long chunk = source.lastChunkId();
        double percent = 100.0 * chunk / OverflowCheckService.CHUNK_MAX_ID;
        if (chunk >= OverflowCheckService.CHUNK_MAX_ID) {
            Log.warn(source.label + ": Chunk-ID am Maximum (" + String.format("%,d", chunk) + "). Daher kommt "
                    + "'Invalid chunk id 0': H2 2.2.x kann diese Datei nicht mehr beschreiben, lesen geht aber. "
                    + "Die neue Zieldatei beginnt wieder bei Chunk 1.");
        } else if (percent >= 80) {
            Log.warn(source.label + String.format(": Chunk-ID bei %.2f %% der Grenze -- diese Datei nicht ohne ", percent)
                    + "Neuschreiben (SHUTDOWN COMPACT, MVStoreTool -compact) wieder in Betrieb nehmen; H2 2.2.x "
                    + "kann sie an der Grenze nicht mehr beschreiben ('Invalid chunk id 0').");
        }
    }

    private void logMeta(String label, MetaSnapshot meta) {
        Log.info(label + ": " + meta.records().size() + " Schema-Eintraege, " + meta.tableIds().size()
                + " Tabelle(n)" + (meta.complete() ? "" : " -- Metadaten UNVOLLSTAENDIG"));
        meta.problems().forEach(p -> warn(label + ": " + p));
    }

    private void prepareTarget() throws IOException {
        Path target = config.targetFile;
        if (Files.exists(target)) {
            if (!config.overwriteTarget) {
                throw new IllegalStateException("Zieldatei existiert bereits: " + target
                        + " (recover.target.overwrite=true zum Ueberschreiben)");
            }
            Files.delete(target);
            Files.deleteIfExists(sibling(target, ".trace.db"));
        }
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    private Connection createTarget() throws SQLException {
        String url = "jdbc:h2:file:" + baseName(config.targetFile).replace('\\', '/');
        Connection conn = DriverManager.getConnection(url, config.user, config.password);
        conn.setAutoCommit(false);
        return conn;
    }

    private static Connection openScratch() throws SQLException {
        return DriverManager.getConnection("jdbc:h2:mem:migrape_schema_" + UUID.randomUUID().toString()
                .replace("-", ""), "sa", "");
    }

    private static String baseName(Path mvDbFile) {
        String full = mvDbFile.toAbsolutePath().toString();
        return full.substring(0, full.length() - ".mv.db".length());
    }

    private static Path sibling(Path mvDbFile, String suffix) {
        return Path.of(baseName(mvDbFile) + suffix);
    }

    private void listUnusedSources(Sources sources, Set<QualifiedName> targetTables) {
        Set<String> onlyInBackup = new TreeSet<>();
        sources.backupMeta.tableIds().keySet().stream().filter(t -> !targetTables.contains(t))
                .forEach(t -> onlyInBackup.add(t.toString()));
        if (!onlyInBackup.isEmpty()) {
            Log.info("Tabellen nur im Backup (seit dem Backup geloescht, nicht uebernommen): " + onlyInBackup);
        }
        Set<Integer> known = new TreeSet<>();
        sources.corruptMeta.records().forEach(r -> known.add(r.id()));
        sources.used.forEach(known::add);
        Set<Integer> orphanMaps = new TreeSet<>(sources.corrupt.tableMapIds());
        orphanMaps.removeAll(known);
        if (!orphanMaps.isEmpty() && !sources.corruptMeta.complete()) {
            warn("Daten-Maps der defekten Datei ohne lesbare Tabellendefinition (nicht uebernommen): "
                    + orphanMaps.stream().map(id -> "table." + id).collect(Collectors.joining(", ")));
        }
    }

    private void warn(String message) {
        warnings.add(message);
        Log.warn(message);
    }

    private void printSummary(Result result) {
        Log.info("---- Ergebnis der Wiederherstellung ----");
        Log.info("Zieldatei: " + config.targetFile + " | Schema aus: " + result.schemaSource);
        Log.info(String.format("%-32s %-14s %12s %12s %12s %10s %10s %10s", "Tabelle", "Status", "Zeilen",
                "aus Backup", "gleich", "geaendert", "neu", "geloescht"));
        for (TableReport r : result.tables) {
            boolean compared = r.identical + r.changed + r.newSinceBackup + r.onlyInBackup > 0;
            Log.info(String.format("%-32s %-14s %,12d %,12d %12s %10s %10s %10s", r.table, r.status,
                    result.counts.getOrDefault(r.table, 0L), r.fromBackup,
                    compared ? String.format("%,d", r.identical) : "-",
                    compared ? String.format("%,d", r.changed) : "-",
                    compared ? String.format("%,d", r.newSinceBackup) : "-",
                    compared ? String.format("%,d", r.onlyInBackup) : "-"));
        }
        Log.info("gleich/geaendert/neu/geloescht = Vergleich mit dem Backup ueber den Zeilenschluessel "
                + "(geloescht = nur im Backup, seit dem Backup entfernt und nicht uebernommen)");

        for (TableReport r : result.tables) {
            List<String> details = details(r);
            if (!details.isEmpty()) {
                Log.info(r.table + " [" + r.status + ": " + r.status.description + "]");
                details.forEach(d -> Log.info("    " + d));
            }
        }
        long incomplete = result.tables.stream().filter(t -> t.status != TableReport.Status.VOLLSTAENDIG).count();
        if (result.warnings.isEmpty() && incomplete == 0) {
            Log.info("Alle Tabellen vollstaendig aus der defekten Datei gelesen.");
        } else {
            Log.warn(incomplete + " Tabelle(n) nicht vollstaendig aus der defekten Datei, " + result.warnings.size()
                    + " weitere Warnung(en) -- Details oben und in migration.log");
        }
    }

    private static List<String> details(TableReport r) {
        List<String> d = new ArrayList<>();
        if (r.reason != null) {
            d.add("Grund: " + r.reason);
        }
        if (r.gapCount > 0) {
            d.add(r.gapCount + " unlesbare(r) Bereich(e) in der defekten Datei"
                    + (r.lostEntries() > 0 ? ", ca. " + r.lostEntries() + " Eintraege darin" : "") + ":");
            r.gaps.forEach(g -> d.add("  " + g));
            if (r.gapCount > r.gaps.size()) {
                d.add("  ... und " + (r.gapCount - r.gaps.size()) + " weitere");
            }
            if (r.fromBackup > 0) {
                d.add(r.fromBackup + " Zeile(n) dieser Bereiche aus dem Backup eingesetzt -- mit dem Stand des Backups: "
                        + "spaetere Aenderungen, Einfuegungen und Loeschungen in diesen Bereichen sind nicht erkennbar");
            }
        }
        if (r.backupGapCount > 0) {
            d.add(r.backupGapCount + " unlesbare(r) Bereich(e) auch im Backup:");
            r.backupGaps.forEach(g -> d.add("  " + g));
        }
        if (!r.changedColumns.isEmpty()) {
            d.add("Abweichungen zum Backup je Spalte: " + r.changedColumns.entrySet().stream()
                    .map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(", ")));
        }
        if (r.pendingRows > 0) {
            d.add(r.pendingRows + " Zeile(n) mit offener Transaktion zum Absturzzeitpunkt -- letzter "
                    + "bestaetigter Stand uebernommen");
        }
        if (r.cellsFromBackup > 0 || r.cellsNulled > 0 || r.droppedRows > 0 || r.insertFailures > 0) {
            d.add("Einzelwerte aus dem Backup: " + r.cellsFromBackup + ", auf NULL gesetzt: " + r.cellsNulled
                    + ", verworfene Zeilen: " + r.droppedRows + ", fehlgeschlagene Inserts: " + r.insertFailures
                    + (r.cellsFromBackup > 0 ? " (Werte aus dem Backup haben dessen Stand; eine spaetere Aenderung "
                            + "dieser Werte ist verloren)" : ""));
        }
        r.notes.forEach(n -> d.add(n));
        return d;
    }

    // ---- Zuordnung der Zieltabellen zu den Quellen -------------------------------------------

    private record SchemaChoice(List<SchemaRecord> records, String source) {
    }

    private record Resolved(SourceTable table, String problem, String note) {
        static Resolved missing(String problem) {
            return new Resolved(null, problem, null);
        }
    }

    private final class Sources {
        private final MvStoreSource corrupt;
        private final MetaSnapshot corruptMeta;
        private final Map<QualifiedName, TableLayout> corruptLayouts;
        private final MvStoreSource backup;
        private final MetaSnapshot backupMeta;
        private final Map<QualifiedName, TableLayout> backupLayouts;
        private final Set<Integer> used = new TreeSet<>();

        private Sources(MvStoreSource corrupt, MetaSnapshot corruptMeta, Map<QualifiedName, TableLayout> corruptLayouts,
                        MvStoreSource backup, MetaSnapshot backupMeta, Map<QualifiedName, TableLayout> backupLayouts) {
            this.corrupt = corrupt;
            this.corruptMeta = corruptMeta;
            this.corruptLayouts = corruptLayouts;
            this.backup = backup;
            this.backupMeta = backupMeta;
            this.backupLayouts = backupLayouts;
        }

        Resolved resolveCorrupt(QualifiedName table) {
            Integer id = corruptMeta.tableIds().get(table);
            TableLayout layout = corruptLayouts.get(table);
            String note = null;
            if (id == null) {
                // Metadaten unvollstaendig: die Daten-Map kann trotzdem da sein. Hat das Backup die
                // Tabelle unter einer ID, die in der defekten Datei als Map existiert, aber keinen
                // lesbaren Meta-Eintrag hat, ist es mit grosser Wahrscheinlichkeit dieselbe Tabelle.
                Integer backupId = backupMeta.tableIds().get(table);
                if (backupId != null && !corruptMeta.complete() && !corruptMeta.hasRecord(backupId)
                        && corrupt.tableMapIds().contains(backupId)) {
                    id = backupId;
                    layout = backupLayouts.get(table);
                    note = "Metadaten der defekten Datei unvollstaendig: Daten-Map table." + id
                            + " ueber die Objekt-ID des Backups zugeordnet";
                } else {
                    return Resolved.missing("nicht in den Metadaten der defekten Datei");
                }
            }
            used.add(id);
            if (layout == null) {
                return Resolved.missing("Tabellendefinition der defekten Datei nicht einspielbar");
            }
            MvStoreSource.TableMap map = corrupt.openTable(id, layout.columns.size());
            if (map.map() == null) {
                return Resolved.missing("Map table." + id + ": " + map.problem());
            }
            return new Resolved(new SourceTable(corrupt, id, layout, map, config.enumOrdinalBase), null, note);
        }

        Resolved resolveBackup(QualifiedName table) {
            if (backup == null) {
                return Resolved.missing("Backup nicht lesbar");
            }
            Integer id = backupMeta.tableIds().get(table);
            if (id == null) {
                return Resolved.missing("Tabelle nicht im Backup");
            }
            TableLayout layout = backupLayouts.get(table);
            if (layout == null) {
                return Resolved.missing("Tabellendefinition des Backups nicht einspielbar");
            }
            MvStoreSource.TableMap map = backup.openTable(id, layout.columns.size());
            if (map.map() == null) {
                return Resolved.missing("Map table." + id + ": " + map.problem());
            }
            return new Resolved(new SourceTable(backup, id, layout, map, config.enumOrdinalBase), null, null);
        }
    }

    /** Ergebnis eines Laufs. */
    public static final class Result {
        final List<TableReport> tables;
        final Map<QualifiedName, Long> counts;
        final List<String> warnings;
        final String schemaSource;

        Result(List<TableReport> tables, Map<QualifiedName, Long> counts, List<String> warnings, String schemaSource) {
            this.tables = List.copyOf(tables);
            this.counts = Map.copyOf(counts);
            this.warnings = warnings;
            this.schemaSource = schemaSource;
        }

        /** 0 nur, wenn jede Tabelle vollstaendig aus der defekten Datei kam und es keine Warnungen gab. */
        public int exitCode() {
            boolean clean = warnings.isEmpty()
                    && tables.stream().allMatch(t -> t.status == TableReport.Status.VOLLSTAENDIG);
            return clean ? 0 : 1;
        }

        TableReport table(QualifiedName name) {
            return tables.stream().filter(t -> t.table.equals(name)).findFirst().orElseThrow();
        }
    }
}
