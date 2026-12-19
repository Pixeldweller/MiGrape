package com.pixeldweller.migrape.recovery;

import com.pixeldweller.migrape.db.DbDialect;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** Spielt die Eintraege einer Metatabelle per SQL in eine Datenbank ein -- so, wie H2 sie beim
 *  Oeffnen einer Datei selbst ausfuehrt, nur in zwei Phasen getrennt:
 *  <ol>
 *    <li>{@link #createStructure Geruest}: Einstellungen, Benutzer, Schemas, Domains, Sequenzen,
 *        Tabellen, Views -- alles, was vor den Daten existieren muss.</li>
 *    <li>{@link #createDependents Abhaengiges}: Indizes, Constraints, Trigger, Rechte, Kommentare.
 *        Erst nach den Daten: Fremdschluessel muessen so nicht in Abhaengigkeitsreihenfolge
 *        befuellt werden, Trigger feuern nicht beim Einfuegen, und ein verletzter Unique-Constraint
 *        betrifft nur diesen Constraint statt die ganze Tabelle.</li>
 *  </ol>
 *  Das SQL in der Metatabelle hat H2 selbst erzeugt; es ist bis auf die interne
 *  {@code CREATE PRIMARY KEY}-Syntax normales H2-SQL. */
final class SchemaReplay {

    private static final Set<Integer> STRUCTURE_TYPES = Set.of(SchemaRecord.SETTING, SchemaRecord.USER,
            SchemaRecord.SCHEMA, SchemaRecord.FUNCTION_ALIAS, SchemaRecord.DOMAIN, SchemaRecord.SEQUENCE,
            SchemaRecord.CONSTANT, SchemaRecord.TABLE_OR_VIEW);

    /** Konstanten wie H2 selbst: PK/UNIQUE vor den Fremdschluesseln, die sich darauf stuetzen. */
    private static final Comparator<SchemaRecord> DEPENDENT_ORDER = Comparator
            .comparingInt(SchemaRecord::createOrder)
            .thenComparing(r -> r.isPrimaryOrUniqueConstraint() ? 0 : 1)
            .thenComparingInt(SchemaRecord::id);

    private SchemaReplay() {
    }

    record Failure(SchemaRecord record, String message) {
        @Override
        public String toString() {
            return record.shortSql() + " -> " + message;
        }
    }

    static List<Failure> createStructure(Connection conn, List<SchemaRecord> records) {
        List<Failure> failures = new ArrayList<>();
        List<SchemaRecord> domains = new ArrayList<>();
        List<SchemaRecord> sorted = records.stream()
                .filter(r -> STRUCTURE_TYPES.contains(r.type()))
                .sorted(SchemaRecord.CREATE_ORDER)
                .toList();
        boolean domainsDone = false;
        for (SchemaRecord r : sorted) {
            if (r.type() == SchemaRecord.DOMAIN) {
                domains.add(r);
                continue;
            }
            if (!domainsDone && r.createOrder() > SchemaRecord.DOMAIN_CREATE_ORDER) {
                createDomains(conn, domains, failures);
                domainsDone = true;
            }
            execute(conn, r, failures);
        }
        if (!domainsDone) {
            createDomains(conn, domains, failures);
        }
        return failures;
    }

    /** Domains koennen auf andere Domains aufbauen: wie H2 so lange wiederholen, bis kein
     *  weiterer Durchlauf mehr etwas anlegt. */
    private static void createDomains(Connection conn, List<SchemaRecord> domains, List<Failure> failures) {
        List<SchemaRecord> pending = new ArrayList<>(domains);
        while (!pending.isEmpty()) {
            List<Failure> round = new ArrayList<>();
            List<SchemaRecord> failed = new ArrayList<>();
            for (SchemaRecord r : pending) {
                int before = round.size();
                execute(conn, r, round);
                if (round.size() > before) {
                    failed.add(r);
                }
            }
            if (failed.size() == pending.size()) {
                failures.addAll(round);
                return;
            }
            pending = failed;
        }
    }

    static List<Failure> createDependents(Connection conn, List<SchemaRecord> records) {
        List<Failure> failures = new ArrayList<>();
        records.stream()
                .filter(r -> !STRUCTURE_TYPES.contains(r.type()))
                .filter(r -> !r.isInternalPrimaryKeyIndex())
                .sorted(DEPENDENT_ORDER)
                .forEach(r -> execute(conn, r, failures));
        return failures;
    }

    /** {@code CREATE USER IF NOT EXISTS} aendert den Benutzer nicht, mit dem die Zieldatei angelegt
     *  wurde. Damit auch er wieder sein Passwort aus der Originaldatei hat, werden Salt und Hash
     *  fuer alle Benutzer explizit gesetzt. */
    static List<Failure> restoreUserCredentials(Connection conn, List<SchemaRecord> records) {
        List<Failure> failures = new ArrayList<>();
        for (SchemaRecord r : records) {
            r.userCredentials().ifPresent(user -> {
                String sql = "ALTER USER " + DbDialect.H2.quote(user.name()) + " SET SALT X'" + user.saltHex()
                        + "' HASH X'" + user.hashHex() + "'";
                execute(conn, new SchemaRecord(r.id(), r.type(), sql), failures);
            });
        }
        return failures;
    }

    private static void execute(Connection conn, SchemaRecord r, List<Failure> failures) {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute(r.sql());
        } catch (SQLException e) {
            String message = e.getMessage() == null ? e.toString() : e.getMessage();
            int newline = message.indexOf('\n');
            failures.add(new Failure(r, newline < 0 ? message : message.substring(0, newline)));
        }
    }
}
