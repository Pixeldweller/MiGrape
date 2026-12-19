package com.pixeldweller.migrape.recovery;

import com.pixeldweller.migrape.db.DbDialect;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Nacharbeiten und Pruefungen an der fertig befuellten Zieldatei. */
final class TargetChecks {

    private static final Set<String> INTEGER_TYPES = Set.of("TINYINT", "SMALLINT", "INTEGER", "BIGINT");

    private TargetChecks() {
    }

    /** Identity-Spalten zaehlen nicht mit, wenn Zeilen mit expliziter ID eingefuegt werden. Stand
     *  das Schema aus einem aelteren Stand (Backup) oder kamen Zeilen dazu, wuerde die naechste
     *  neue Zeile eine vorhandene ID bekommen. */
    static List<String> adjustIdentities(Connection conn) throws SQLException {
        List<String> messages = new ArrayList<>();
        String sql = "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, IDENTITY_BASE, IDENTITY_INCREMENT "
                + "FROM INFORMATION_SCHEMA.COLUMNS WHERE IS_IDENTITY = 'YES' AND TABLE_SCHEMA <> 'INFORMATION_SCHEMA'";
        record Identity(QualifiedName table, String column, long base, long increment) {
        }
        List<Identity> identities = new ArrayList<>();
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                identities.add(new Identity(new QualifiedName(rs.getString(1), rs.getString(2)), rs.getString(3),
                        rs.getLong(4), rs.getLong(5)));
            }
        }
        for (Identity id : identities) {
            if (id.increment() <= 0) {
                continue;
            }
            Long max = max(conn, id.table(), id.column());
            if (max != null && max >= id.base()) {
                long next = max + 1;
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("ALTER TABLE " + id.table().sql() + " ALTER COLUMN " + DbDialect.H2.quote(id.column())
                            + " RESTART WITH " + next);
                }
                messages.add(id.table() + "." + id.column() + ": Identity von " + id.base() + " auf " + next
                        + " angehoben (hoechste ID " + max + ")");
            }
        }
        conn.commit();
        return messages;
    }

    /** Hibernate benennt Sequenzen nach der Tabelle ({@code <TABELLE>_SEQ}). Liegt eine solche
     *  Sequenz nicht ueber der hoechsten ID, vergibt die Anwendung bereits benutzte IDs. Angehoben
     *  wird auf {@code MAX(id) + INCREMENT}: das passt auch zum pooled-Optimizer von Hibernate, der
     *  die IDs {@code [wert - increment + 1, wert]} vergibt. Eine Sequenz anzuheben ist immer
     *  ungefaehrlich -- es werden hoechstens IDs uebersprungen. */
    static List<String> adjustHibernateSequences(Connection conn) throws SQLException {
        List<String> messages = new ArrayList<>();
        Map<String, QualifiedName> tablesByUpperName = new HashMap<>();
        Map<QualifiedName, String> singleIntegerPk = singleIntegerPrimaryKeys(conn);
        singleIntegerPk.keySet().forEach(t -> tablesByUpperName.put(key(t.schema(), t.name()), t));

        String sql = "SELECT SEQUENCE_SCHEMA, SEQUENCE_NAME, BASE_VALUE, INCREMENT FROM INFORMATION_SCHEMA.SEQUENCES";
        record Sequence(QualifiedName name, long base, long increment) {
        }
        List<Sequence> sequences = new ArrayList<>();
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                sequences.add(new Sequence(new QualifiedName(rs.getString(1), rs.getString(2)), rs.getLong(3),
                        rs.getLong(4)));
            }
        }
        for (Sequence seq : sequences) {
            String upper = seq.name().name().toUpperCase(Locale.ROOT);
            if (seq.increment() <= 0 || !upper.endsWith("_SEQ")) {
                continue;
            }
            QualifiedName table = tablesByUpperName.get(key(seq.name().schema(), upper.substring(0, upper.length() - 4)));
            if (table == null) {
                continue;
            }
            String pk = singleIntegerPk.get(table);
            Long max = max(conn, table, pk);
            if (max != null && seq.base() <= max) {
                long next = max + seq.increment();
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("ALTER SEQUENCE " + seq.name().sql() + " RESTART WITH " + next);
                }
                messages.add("Sequenz " + seq.name() + ": von " + seq.base() + " auf " + next + " angehoben (hoechste "
                        + table + "." + pk + " = " + max + ")");
            }
        }
        conn.commit();
        return messages;
    }

    /** Sucht Kindzeilen, deren Fremdschluessel ins Leere zeigt. Die Constraints werden mit
     *  NOCHECK angelegt (so speichert H2 sie) und pruefen vorhandene Daten nicht -- nach einer
     *  Wiederherstellung aus zwei Staenden kann es solche Zeilen aber geben. */
    static List<String> findOrphans(Connection conn) throws SQLException {
        List<String> messages = new ArrayList<>();
        String sql = "SELECT CONSTRAINT_SCHEMA, CONSTRAINT_NAME, UNIQUE_CONSTRAINT_SCHEMA, UNIQUE_CONSTRAINT_NAME "
                + "FROM INFORMATION_SCHEMA.REFERENTIAL_CONSTRAINTS";
        List<String[]> constraints = new ArrayList<>();
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                constraints.add(new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)});
            }
        }
        for (String[] c : constraints) {
            List<KeyColumn> fk = keyColumns(conn, c[0], c[1]);
            List<KeyColumn> referenced = keyColumns(conn, c[2], c[3]);
            if (fk.isEmpty() || referenced.isEmpty()) {
                continue;
            }
            QualifiedName child = fk.get(0).table();
            QualifiedName parent = referenced.get(0).table();
            List<String> conditions = new ArrayList<>();
            for (KeyColumn column : fk) {
                int position = column.positionInUnique() > 0 ? column.positionInUnique() : fk.indexOf(column) + 1;
                if (position > referenced.size()) {
                    conditions.clear();
                    break;
                }
                conditions.add("p." + DbDialect.H2.quote(referenced.get(position - 1).column()) + " = c."
                        + DbDialect.H2.quote(column.column()));
            }
            if (conditions.isEmpty()) {
                continue;
            }
            String notNull = fk.stream().map(k -> "c." + DbDialect.H2.quote(k.column()) + " IS NOT NULL")
                    .collect(Collectors.joining(" AND "));
            String count = "SELECT COUNT(*) FROM " + child.sql() + " c WHERE " + notNull + " AND NOT EXISTS (SELECT 1 FROM "
                    + parent.sql() + " p WHERE " + String.join(" AND ", conditions) + ")";
            try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(count)) {
                rs.next();
                long orphans = rs.getLong(1);
                if (orphans > 0) {
                    messages.add(child + " -> " + parent + " (" + c[1] + "): " + orphans
                            + " Zeile(n) verweisen auf nicht vorhandene Eintraege");
                }
            }
        }
        return messages;
    }

    static long count(Connection conn, QualifiedName table) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table.sql())) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Long max(Connection conn, QualifiedName table, String column) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT MAX(" + DbDialect.H2.quote(column) + ") FROM " + table.sql())) {
            rs.next();
            long value = rs.getLong(1);
            return rs.wasNull() ? null : value;
        }
    }

    private static Map<QualifiedName, String> singleIntegerPrimaryKeys(Connection conn) throws SQLException {
        String sql = "SELECT k.TABLE_SCHEMA, k.TABLE_NAME, MIN(k.COLUMN_NAME), COUNT(*), MIN(c.DATA_TYPE) "
                + "FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS t "
                + "JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE k "
                + "  ON k.CONSTRAINT_SCHEMA = t.CONSTRAINT_SCHEMA AND k.CONSTRAINT_NAME = t.CONSTRAINT_NAME "
                + "JOIN INFORMATION_SCHEMA.COLUMNS c "
                + "  ON c.TABLE_SCHEMA = k.TABLE_SCHEMA AND c.TABLE_NAME = k.TABLE_NAME AND c.COLUMN_NAME = k.COLUMN_NAME "
                + "WHERE t.CONSTRAINT_TYPE = 'PRIMARY KEY' "
                + "GROUP BY k.TABLE_SCHEMA, k.TABLE_NAME";
        Map<QualifiedName, String> result = new LinkedHashMap<>();
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                if (rs.getLong(4) == 1 && INTEGER_TYPES.contains(rs.getString(5))) {
                    result.put(new QualifiedName(rs.getString(1), rs.getString(2)), rs.getString(3));
                }
            }
        }
        return result;
    }

    private record KeyColumn(QualifiedName table, String column, int positionInUnique) {
    }

    private static List<KeyColumn> keyColumns(Connection conn, String schema, String constraint) throws SQLException {
        String sql = "SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, POSITION_IN_UNIQUE_CONSTRAINT "
                + "FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE WHERE CONSTRAINT_SCHEMA = ? AND CONSTRAINT_NAME = ? "
                + "ORDER BY ORDINAL_POSITION";
        List<KeyColumn> result = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schema);
            ps.setString(2, constraint);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new KeyColumn(new QualifiedName(rs.getString(1), rs.getString(2)), rs.getString(3),
                            rs.getInt(4)));
                }
            }
        }
        return result;
    }

    private static String key(String schema, String upperName) {
        return schema + "\u0000" + upperName.toUpperCase(Locale.ROOT);
    }
}
