package com.pixeldweller.migrape;

import com.pixeldweller.migrape.migration.MigrationService;
import com.pixeldweller.migrape.migration.MigrationState;
import com.pixeldweller.migrape.migration.VerificationResult;
import com.pixeldweller.migrape.recovery.OverflowCheckService;
import com.pixeldweller.migrape.recovery.RecoveryConfig;
import com.pixeldweller.migrape.recovery.RecoveryService;
import com.pixeldweller.migrape.reverse.ReverseMigrationService;
import com.pixeldweller.migrape.util.Log;

import java.nio.file.Path;
import java.util.List;

public final class Main {

    public static void main(String[] args) {
        // Erstes Argument ist das Kommando -- ausser es ist ein Flag, dann gilt der Standard.
        String command = args.length > 0 && !args[0].startsWith("-") ? args[0] : "migrate";
        Path configPath = Path.of(argValue(args, "--config", "config.properties"));

        Log.init(Path.of("migration.log"));
        Log.info("MiGrape H2 -> MariaDB Migrator");
        Log.info("Kommando: " + command + " | Config: " + configPath);

        int exitCode;
        try {
            exitCode = switch (command) {
                // Recovery-Kommandos brauchen keine MariaDB und haben eigene Pflichtwerte.
                case "recover" -> new RecoveryService(RecoveryConfig.load(configPath)).run().exitCode();
                case "check" -> new OverflowCheckService(RecoveryConfig.load(configPath)).run();
                case "schema", "data", "resume", "verify", "migrate", "reverse" -> runMigration(command, configPath);
                default -> {
                    printUsage();
                    yield 1;
                }
            };
            if (exitCode == 0) {
                Log.info("Fertig.");
            }
        } catch (Exception e) {
            Log.error(command + " abgebrochen", e);
            exitCode = 1;
        } finally {
            Log.close();
        }

        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    private static int runMigration(String command, Path configPath) throws Exception {
        MigrationConfig config = MigrationConfig.load(configPath);
        Log.info("MariaDB-SSL: " + config.mariaSsl.describe());
        MigrationService service = new MigrationService(config);
        MigrationState state = new MigrationState(MigrationService.defaultStateFile());

        switch (command) {
            case "schema" -> service.migrateSchema(true);
            case "data" -> {
                state.clear();
                service.migrateData(state, false);
            }
            case "resume" -> service.migrateData(state, true);
            case "verify" -> {
                return printVerification(service.verify(), "H2", "MariaDB");
            }
            case "migrate" -> {
                state.clear();
                service.migrateSchema(true);
                service.migrateData(state, false);
                return printVerification(service.verify(), "H2", "MariaDB");
            }
            case "reverse" -> {
                return printVerification(new ReverseMigrationService(config).run(), "MariaDB", "H2");
            }
            default -> throw new IllegalArgumentException("Unbekanntes Kommando: " + command);
        }
        return 0;
    }

    /** @return 0 wenn alle Tabellen uebereinstimmen, sonst 1 */
    private static int printVerification(List<VerificationResult> results, String sourceLabel,
                                         String targetLabel) {
        Log.info("---- Verifikation ----");
        boolean allOk = true;
        for (VerificationResult r : results) {
            if (!r.ok()) {
                allOk = false;
            }
            if (r.problem() != null) {
                Log.info(String.format("%-30s %-11s %s", r.table(), "FEHLER", r.problem()));
            } else {
                Log.info(String.format("%-30s %-11s %s=%d  %s=%d", r.table(), r.ok() ? "OK" : "ABWEICHUNG",
                        sourceLabel, r.sourceCount(), targetLabel, r.targetCount()));
            }
        }
        if (allOk) {
            Log.info("Alle Tabellen erfolgreich migriert.");
            return 0;
        }
        Log.warn("Es gibt Abweichungen, siehe oben.");
        return 1;
    }

    private static String argValue(String[] args, String flag, String defaultValue) {
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals(flag)) {
                return args[i + 1];
            }
        }
        return defaultValue;
    }

    private static void printUsage() {
        System.out.println("""
                Verwendung: java -jar migrape.jar <kommando> [--config <pfad>]

                Kommandos:
                  migrate   Schema anlegen, Daten kopieren, verifizieren (Standard, setzt Status zurueck)
                  schema    Nur Schema (Tabellen, Schluessel, Indizes) auf MariaDB anlegen
                  data      Nur Daten kopieren, alle Tabellen neu (Schema muss existieren)
                  resume    Wie 'data', ueberspringt aber bereits als DONE markierte Tabellen
                  verify    Nur Zeilenzahlen zwischen H2 und MariaDB vergleichen
                  reverse   Rueckrichtung: Daten von MariaDB in eine BESTEHENDE H2-Datenbank kopieren.
                            Das H2-Schema muss schon existieren (z.B. von Hibernate mit
                            ddl-auto=create angelegt); die betroffenen H2-Tabellen werden geleert,
                            Identity-Spalten und Sequenzen auf den MariaDB-Stand gesetzt.

                H2-Reparatur (ohne MariaDB, Schluessel recover.* in config.properties):
                  recover   Beschaedigte H2-Datei (recover.corrupt) mit Hilfe eines intakten Backups
                            (recover.backup) in eine NEUE Datei (recover.target) retten. Lesbare Daten
                            kommen aus der beschaedigten Datei, Unlesbares aus dem Backup. Beide
                            Quelldateien werden nur gelesen.
                  check     Backup (und ggf. beschaedigte Datei) auf Zahlenspalten, Identity-Spalten,
                            Sequenzen und interne MVStore-Zaehler pruefen, die kurz vor dem Ueberlauf
                            stehen (Warnschwelle check.threshold.percent). Dazu gehoert die Chunk-ID:
                            an ihrer Grenze meldet H2 2.2.x "Invalid chunk id 0" und kann die
                            Datei nicht mehr beschreiben.

                Exit-Code 1 bei Fehlern oder Abweichungen in der Verifikation; bei 'recover', wenn
                nicht jede Tabelle vollstaendig aus der beschaedigten Datei kam; bei 'check', wenn
                etwas die Warnschwelle erreicht.
                Konfiguration ueber config.properties (siehe config.properties.example)
                """);
    }
}
