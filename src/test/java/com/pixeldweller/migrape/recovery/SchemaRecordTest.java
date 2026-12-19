package com.pixeldweller.migrape.recovery;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchemaRecordTest {

    @Test
    void parsesTableNameFromH2CreateSql() {
        SchemaRecord r = new SchemaRecord(3, SchemaRecord.TABLE_OR_VIEW,
                "CREATE CACHED TABLE \"PUBLIC\".\"KUNDE\"(\n    \"ID\" BIGINT NOT NULL\n)");
        assertTrue(r.isDataTable());
        assertEquals(Optional.of(new QualifiedName("PUBLIC", "KUNDE")), r.tableName());
    }

    @Test
    void handlesQuotesAndDotsInNames() {
        SchemaRecord r = new SchemaRecord(7, SchemaRecord.TABLE_OR_VIEW,
                "CREATE MEMORY TABLE \"App.Schema\".\"Sag \"\"Hallo\"\"\"(\"X\" INTEGER)");
        assertEquals(Optional.of(new QualifiedName("App.Schema", "Sag \"Hallo\"")), r.tableName());
    }

    @Test
    void viewsAndTemporaryTablesHaveNoData() {
        assertFalse(new SchemaRecord(1, SchemaRecord.TABLE_OR_VIEW,
                "CREATE FORCE VIEW \"PUBLIC\".\"V\"(\"X\") AS SELECT 1").isDataTable());
        assertFalse(new SchemaRecord(1, SchemaRecord.TABLE_OR_VIEW,
                "CREATE CACHED GLOBAL TEMPORARY TABLE \"PUBLIC\".\"T\"(\"X\" INTEGER)").isDataTable());
    }

    @Test
    void readsUserCredentials() {
        SchemaRecord r = new SchemaRecord(2, SchemaRecord.USER,
                "CREATE USER IF NOT EXISTS \"SA\" SALT 'd081a609' HASH 'f5a50abc' ADMIN");
        assertEquals(Optional.of(new SchemaRecord.UserCredentials("SA", "d081a609", "f5a50abc")), r.userCredentials());
    }

    @Test
    void recognisesConstraintKindsAndInternalPrimaryKeyIndex() {
        assertTrue(new SchemaRecord(6, SchemaRecord.CONSTRAINT, "ALTER TABLE \"PUBLIC\".\"K\" ADD CONSTRAINT "
                + "\"PUBLIC\".\"C\" PRIMARY KEY(\"ID\") INDEX \"PUBLIC\".\"PRIMARY_KEY_4\"").isPrimaryOrUniqueConstraint());
        assertFalse(new SchemaRecord(9, SchemaRecord.CONSTRAINT, "ALTER TABLE \"PUBLIC\".\"A\" ADD CONSTRAINT "
                + "\"PUBLIC\".\"F\" FOREIGN KEY(\"K\") REFERENCES \"PUBLIC\".\"K\"(\"ID\") NOCHECK")
                .isPrimaryOrUniqueConstraint());
        assertTrue(new SchemaRecord(5, SchemaRecord.INDEX,
                "CREATE PRIMARY KEY \"PUBLIC\".\"PRIMARY_KEY_4\" ON \"PUBLIC\".\"K\"(\"ID\")").isInternalPrimaryKeyIndex());
    }

    @Test
    void keyRangeBoundaries() {
        KeyRange range = new KeyRange(10L, 20L);
        assertTrue(range.contains(10));
        assertTrue(range.contains(19));
        assertFalse(range.contains(20));
        assertFalse(range.contains(9));
        assertTrue(KeyRange.ALL.contains(Long.MIN_VALUE));
        assertTrue(new KeyRange(null, 5L).contains(-100));
    }
}
