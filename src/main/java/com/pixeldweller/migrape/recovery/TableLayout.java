package com.pixeldweller.migrape.recovery;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Spalten einer Tabelle in Speicherreihenfolge. Eine gespeicherte Zeile enthaelt genau diese
 *  Spalten in genau dieser Reihenfolge -- daraus ergibt sich, welcher Rohwert zu welcher Spalte
 *  gehoert und welche ENUM-Labels eine Ordinalzahl bedeutet.
 *
 *  Gelesen wird das Layout aus INFORMATION_SCHEMA einer Datenbank, in die das Meta-SQL der
 *  jeweiligen Datei eingespielt wurde (siehe {@link SchemaReplay}). Das CREATE-TABLE-SQL selbst zu
 *  parsen waere fehleranfaellig (Defaults, Domains, ENUM-Labels mit Kommas ...). */
final class TableLayout {

    final QualifiedName table;
    final List<Column> columns;

    private TableLayout(QualifiedName table, List<Column> columns) {
        this.table = table;
        this.columns = List.copyOf(columns);
    }

    List<String> columnNames() {
        return columns.stream().map(Column::name).toList();
    }

    int indexOf(String columnName) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(columnName)) {
                return i;
            }
        }
        return -1;
    }

    record Column(String name, String dataType, boolean nullable, List<String> enumLabels,
                  boolean identity, boolean computed, Integer numericPrecision, Integer numericScale) {

        Column {
            enumLabels = List.copyOf(enumLabels);
        }

        boolean isEnum() {
            return "ENUM".equals(dataType);
        }

        boolean isClob() {
            return "CHARACTER LARGE OBJECT".equals(dataType);
        }

        boolean isBlob() {
            return "BINARY LARGE OBJECT".equals(dataType);
        }
    }

    static Map<QualifiedName, TableLayout> readAll(Connection conn) throws SQLException {
        Map<String, List<String>> enumLabels = readEnumLabels(conn);
        Map<String, String> domainTypeIds = readDomainTypeIdentifiers(conn);

        String sql = "SELECT c.TABLE_SCHEMA, c.TABLE_NAME, c.COLUMN_NAME, c.DATA_TYPE, c.IS_NULLABLE, "
                + "c.DTD_IDENTIFIER, c.DOMAIN_SCHEMA, c.DOMAIN_NAME, c.IS_IDENTITY, c.IS_GENERATED, "
                + "c.NUMERIC_PRECISION, c.NUMERIC_SCALE "
                + "FROM INFORMATION_SCHEMA.COLUMNS c "
                + "JOIN INFORMATION_SCHEMA.TABLES t "
                + "  ON t.TABLE_SCHEMA = c.TABLE_SCHEMA AND t.TABLE_NAME = c.TABLE_NAME "
                + "WHERE t.TABLE_TYPE = 'BASE TABLE' AND c.TABLE_SCHEMA <> 'INFORMATION_SCHEMA' "
                + "ORDER BY c.TABLE_SCHEMA, c.TABLE_NAME, c.ORDINAL_POSITION";
        Map<QualifiedName, List<Column>> columns = new LinkedHashMap<>();
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                QualifiedName table = new QualifiedName(rs.getString("TABLE_SCHEMA"), rs.getString("TABLE_NAME"));
                String dataType = rs.getString("DATA_TYPE");
                List<String> labels = List.of();
                if ("ENUM".equals(dataType)) {
                    labels = enumLabels.getOrDefault(
                            enumKey(table.schema(), table.name(), "TABLE", rs.getString("DTD_IDENTIFIER")), List.of());
                    String domainSchema = rs.getString("DOMAIN_SCHEMA");
                    String domainName = rs.getString("DOMAIN_NAME");
                    if (labels.isEmpty() && domainName != null) {
                        String typeId = domainTypeIds.get(domainSchema + "\u0000" + domainName);
                        labels = enumLabels.getOrDefault(enumKey(domainSchema, domainName, "DOMAIN", typeId), List.of());
                    }
                }
                columns.computeIfAbsent(table, k -> new ArrayList<>()).add(new Column(
                        rs.getString("COLUMN_NAME"),
                        dataType,
                        "YES".equals(rs.getString("IS_NULLABLE")),
                        labels,
                        "YES".equals(rs.getString("IS_IDENTITY")),
                        "ALWAYS".equals(rs.getString("IS_GENERATED")),
                        (Integer) rs.getObject("NUMERIC_PRECISION"),
                        (Integer) rs.getObject("NUMERIC_SCALE")));
            }
        }
        Map<QualifiedName, TableLayout> result = new LinkedHashMap<>();
        columns.forEach((table, cols) -> result.put(table, new TableLayout(table, cols)));
        return result;
    }

    /** ENUM-Labels nach VALUE_ORDINAL sortiert: Listenindex 0 ist das erste Label. VALUE_ORDINAL
     *  ist in H2 eine VARCHAR-Spalte -- ohne CAST sortiert "10" vor "2" und jedes ENUM mit zehn
     *  oder mehr Labels wuerde falsch zugeordnet. */
    private static Map<String, List<String>> readEnumLabels(Connection conn) throws SQLException {
        Map<String, List<String>> result = new HashMap<>();
        String sql = "SELECT OBJECT_SCHEMA, OBJECT_NAME, OBJECT_TYPE, ENUM_IDENTIFIER, VALUE_NAME "
                + "FROM INFORMATION_SCHEMA.ENUM_VALUES "
                + "ORDER BY OBJECT_SCHEMA, OBJECT_NAME, OBJECT_TYPE, ENUM_IDENTIFIER, CAST(VALUE_ORDINAL AS INTEGER)";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                result.computeIfAbsent(enumKey(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                        k -> new ArrayList<>()).add(rs.getString(5));
            }
        }
        return result;
    }

    private static Map<String, String> readDomainTypeIdentifiers(Connection conn) throws SQLException {
        Map<String, String> result = new HashMap<>();
        String sql = "SELECT DOMAIN_SCHEMA, DOMAIN_NAME, DTD_IDENTIFIER FROM INFORMATION_SCHEMA.DOMAINS";
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                result.put(rs.getString(1) + "\u0000" + rs.getString(2), rs.getString(3));
            }
        }
        return result;
    }

    private static String enumKey(String schema, String object, String type, String identifier) {
        return schema + "\u0000" + object + "\u0000" + type + "\u0000" + identifier;
    }
}
