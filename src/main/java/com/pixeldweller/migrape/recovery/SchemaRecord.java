package com.pixeldweller.migrape.recovery;

import java.util.Comparator;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Ein Eintrag der H2-Metatabelle (Map {@code table.0}): ein Datenbankobjekt mit seiner
 *  Objekt-ID, dem Typ (Konstanten aus {@code org.h2.engine.DbObject}) und dem SQL, mit dem H2 es
 *  beim Oeffnen der Datenbank wieder anlegt.
 *
 *  Die Objekt-ID einer Tabelle ist zugleich der Name ihrer Daten-Map: {@code table.<id>}. */
public record SchemaRecord(int id, int type, String sql) {

    public static final int TABLE_OR_VIEW = 0;
    public static final int INDEX = 1;
    public static final int USER = 2;
    public static final int SEQUENCE = 3;
    public static final int TRIGGER = 4;
    public static final int CONSTRAINT = 5;
    public static final int SETTING = 6;
    public static final int ROLE = 7;
    public static final int RIGHT = 8;
    public static final int FUNCTION_ALIAS = 9;
    public static final int SCHEMA = 10;
    public static final int CONSTANT = 11;
    public static final int DOMAIN = 12;
    public static final int COMMENT = 13;
    public static final int AGGREGATE = 14;
    public static final int SYNONYM = 15;

    /** Nur Tabellen mit gespeicherten Daten. Views, Linked Tables und temporaere Tabellen haben
     *  keine Daten-Map, die man retten koennte. */
    private static final Pattern DATA_TABLE = Pattern.compile("^CREATE (CACHED|MEMORY) TABLE ");
    private static final Pattern SEQUENCE_SQL = Pattern.compile("^CREATE SEQUENCE ");
    private static final Pattern USER_SQL = Pattern.compile(
            "^CREATE USER IF NOT EXISTS (\"(?:[^\"]|\"\")+\") SALT '([0-9a-fA-F]*)' HASH '([0-9a-fA-F]*)'");

    /** Reihenfolge, in der H2 selbst die Objekte beim Oeffnen anlegt (MetaRecord.getCreateOrder). */
    public static final Comparator<SchemaRecord> CREATE_ORDER =
            Comparator.comparingInt(SchemaRecord::createOrder).thenComparingInt(SchemaRecord::id);

    static final int DOMAIN_CREATE_ORDER = 4;

    public int createOrder() {
        return switch (type) {
            case SETTING -> 0;
            case USER -> 1;
            case SCHEMA -> 2;
            case FUNCTION_ALIAS -> 3;
            case DOMAIN -> 4;
            case SEQUENCE -> 5;
            case CONSTANT -> 6;
            case TABLE_OR_VIEW -> 7;
            case INDEX -> 8;
            case CONSTRAINT -> 9;
            case TRIGGER -> 10;
            case SYNONYM -> 11;
            case ROLE -> 12;
            case RIGHT -> 13;
            case AGGREGATE -> 14;
            case COMMENT -> 15;
            default -> 16;
        };
    }

    public boolean isDataTable() {
        return type == TABLE_OR_VIEW && DATA_TABLE.matcher(sql).find();
    }

    /** Name einer Tabelle mit Daten, sonst leer. */
    public Optional<QualifiedName> tableName() {
        Matcher m = DATA_TABLE.matcher(sql);
        return type == TABLE_OR_VIEW && m.find() ? parseQualifiedName(sql, m.end()) : Optional.empty();
    }

    /** Name einer Sequenz, sonst leer. */
    public Optional<QualifiedName> sequenceName() {
        Matcher m = SEQUENCE_SQL.matcher(sql);
        return type == SEQUENCE && m.find() ? parseQualifiedName(sql, m.end()) : Optional.empty();
    }

    /** Fuer {@code CREATE USER}: Name, Salt und Hash, damit der Benutzer, mit dem die Zieldatei
     *  angelegt wurde, wieder sein Original-Passwort bekommt. */
    public Optional<UserCredentials> userCredentials() {
        if (type != USER) {
            return Optional.empty();
        }
        Matcher m = USER_SQL.matcher(sql);
        if (!m.find()) {
            return Optional.empty();
        }
        Optional<String> name = parseQuoted(m.group(1), 0).map(QuotedPart::value);
        return name.map(n -> new UserCredentials(n, m.group(2), m.group(3)));
    }

    /** PK und UNIQUE muessen vor den Fremdschluesseln existieren, die sie referenzieren. */
    public boolean isPrimaryOrUniqueConstraint() {
        if (type != CONSTRAINT) {
            return false;
        }
        String upper = sql.toUpperCase(Locale.ROOT);
        return upper.contains(" PRIMARY KEY(") || upper.contains(" UNIQUE(")
                || upper.contains(" PRIMARY KEY (") || upper.contains(" UNIQUE (")
                || upper.contains(" UNIQUE NULLS ");
    }

    /** Den Index eines Primaerschluessels legt H2 ueber eine interne Syntax an, die nur beim Oeffnen
     *  der Datenbank erlaubt ist. Der PK-Constraint erzeugt ihn beim Einspielen selbst. */
    public boolean isInternalPrimaryKeyIndex() {
        return type == INDEX && sql.startsWith("CREATE PRIMARY KEY ");
    }

    public String shortSql() {
        String flat = sql.replaceAll("\\s+", " ");
        return flat.length() <= 120 ? flat : flat.substring(0, 117) + "...";
    }

    /** Liest {@code "SCHEMA"."NAME"} ab Position {@code start}. H2 quotet in den Meta-SQLs immer. */
    static Optional<QualifiedName> parseQualifiedName(String sql, int start) {
        Optional<QuotedPart> schema = parseQuoted(sql, start);
        if (schema.isEmpty()) {
            return Optional.empty();
        }
        int dot = schema.get().end();
        if (dot >= sql.length() || sql.charAt(dot) != '.') {
            return Optional.empty();
        }
        return parseQuoted(sql, dot + 1).map(name -> new QualifiedName(schema.get().value(), name.value()));
    }

    private static Optional<QuotedPart> parseQuoted(String sql, int start) {
        if (start >= sql.length() || sql.charAt(start) != '"') {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = start + 1; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (ch == '"') {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == '"') {
                    sb.append('"');
                    i++;
                } else {
                    return Optional.of(new QuotedPart(sb.toString(), i + 1));
                }
            } else {
                sb.append(ch);
            }
        }
        return Optional.empty();
    }

    private record QuotedPart(String value, int end) {
    }

    public record UserCredentials(String name, String saltHex, String hashHex) {
    }
}
