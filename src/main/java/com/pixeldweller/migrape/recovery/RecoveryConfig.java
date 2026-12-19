package com.pixeldweller.migrape.recovery;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/** Einstellungen fuer die Kommandos {@code recover} und {@code check}. Eigene Klasse, weil diese
 *  Kommandos keine MariaDB brauchen: die Pflichtwerte der Migration (maria.url ...) gelten hier
 *  nicht. Gelesen wird aus derselben config.properties. */
public final class RecoveryConfig {

    /** Was mit einer Tabelle passiert, deren Daten in der defekten Datei nur teilweise lesbar sind. */
    public enum DamagedTables {
        /** Lesbare Zeilen aus der defekten Datei, die unlesbaren Schluesselbereiche aus dem Backup. */
        MERGE,
        /** Die ganze Tabelle aus dem Backup. */
        BACKUP,
        /** Nur die lesbaren Zeilen der defekten Datei, kein Backup. */
        CORRUPT;

        static DamagedTables parse(String raw) {
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Ungueltiger Wert fuer recover.damaged.tables: '" + raw.trim()
                        + "' (erlaubt: merge, backup, corrupt)");
            }
        }
    }

    /** Defekte .mv.db, oder null. */
    public final Path corruptFile;
    /** Intaktes Backup (.mv.db), oder null. */
    public final Path backupFile;
    /** Neu anzulegende .mv.db mit den geretteten Daten, oder null. */
    public final Path targetFile;
    public final boolean overwriteTarget;
    public final DamagedTables damagedTables;
    /** 1 = H2-Standard; 0 nur, wenn die Anwendung H2 mit ZERO_BASED_ENUMS=TRUE betrieben hat. */
    public final int enumOrdinalBase;
    /** Zugangsdaten, mit denen die Zieldatei angelegt wird. */
    public final String user;
    public final String password;
    public final int batchSize;
    /** Ab dieser Auslastung (in Prozent des Wertebereichs) meldet {@code check} eine Warnung. */
    public final double checkThresholdPercent;

    private RecoveryConfig(Properties p) {
        this.corruptFile = path(p, "recover.corrupt");
        this.backupFile = path(p, "recover.backup");
        this.targetFile = path(p, "recover.target");
        this.overwriteTarget = Boolean.parseBoolean(p.getProperty("recover.target.overwrite", "false").trim());
        String mode = p.getProperty("recover.damaged.tables", "");
        this.damagedTables = mode.isBlank() ? DamagedTables.MERGE : DamagedTables.parse(mode);
        this.enumOrdinalBase = enumBase(p.getProperty("recover.enum.ordinal.base", ""));
        this.user = p.getProperty("h2.user", "sa").trim();
        this.password = p.getProperty("h2.password", "");
        this.batchSize = positiveInt(p, "batch.size", 2000);
        this.checkThresholdPercent = percent(p.getProperty("check.threshold.percent", ""));
    }

    public static RecoveryConfig load(Path path) throws IOException {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            props.load(in);
        }
        return new RecoveryConfig(props);
    }

    /** Prueft die Angaben fuer {@code recover}, bevor irgendetwas geschrieben wird. */
    void requireForRecovery() {
        require(corruptFile, "recover.corrupt");
        require(backupFile, "recover.backup");
        require(targetFile, "recover.target");
        if (!targetFile.getFileName().toString().endsWith(".mv.db")) {
            throw new IllegalArgumentException("recover.target muss auf .mv.db enden: " + targetFile);
        }
        Path t = targetFile.toAbsolutePath().normalize();
        if (t.equals(corruptFile.toAbsolutePath().normalize()) || t.equals(backupFile.toAbsolutePath().normalize())) {
            throw new IllegalArgumentException("recover.target darf weder die defekte Datei noch das Backup sein");
        }
    }

    void requireForCheck() {
        if (corruptFile == null && backupFile == null) {
            throw new IllegalArgumentException(
                    "Fuer 'check' fehlt recover.backup (und/oder recover.corrupt) in config.properties");
        }
    }

    private static void require(Path value, String key) {
        if (value == null) {
            throw new IllegalArgumentException("Fehlender Pflichtwert in config.properties: " + key);
        }
    }

    private static Path path(Properties p, String key) {
        String v = p.getProperty(key);
        if (v == null || v.isBlank()) {
            return null;
        }
        String trimmed = v.trim();
        // "C:\daten\app.mv.db" kommt aus einer .properties-Datei als "C:datenapp.mv.db" an.
        if (trimmed.matches("^[A-Za-z]:[^/\\\\].*")) {
            throw new IllegalArgumentException(key + "=" + trimmed + " sieht nach einem Windows-Pfad aus, dessen "
                    + "Backslashes verschluckt wurden. In config.properties C:/pfad/datei.mv.db oder "
                    + "C:\\\\pfad\\\\datei.mv.db schreiben.");
        }
        return Path.of(trimmed);
    }

    private static int enumBase(String raw) {
        if (raw.isBlank()) {
            return 1;
        }
        String v = raw.trim();
        if (v.equals("0") || v.equals("1")) {
            return Integer.parseInt(v);
        }
        throw new IllegalArgumentException("recover.enum.ordinal.base muss 0 oder 1 sein (war: '" + v + "')");
    }

    private static double percent(String raw) {
        if (raw.isBlank()) {
            return 80.0;
        }
        try {
            double value = Double.parseDouble(raw.trim().replace(',', '.'));
            if (value <= 0 || value > 100) {
                throw new IllegalArgumentException("check.threshold.percent muss zwischen 0 und 100 liegen (war: "
                        + raw.trim() + ")");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Ungueltiger Wert fuer check.threshold.percent: '" + raw.trim() + "'");
        }
    }

    private static int positiveInt(Properties p, String key, int defaultValue) {
        String raw = p.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            if (value <= 0) {
                throw new IllegalArgumentException(key + " muss groesser als 0 sein (war: " + value + ")");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Ungueltiger Zahlenwert fuer " + key + ": '" + raw.trim() + "'");
        }
    }
}
