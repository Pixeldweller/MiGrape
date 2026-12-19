package com.pixeldweller.migrape.recovery;

import com.pixeldweller.migrape.db.DbDialect;

/** Schema + Name eines Objekts in einer H2-Datenbank, exakt so geschrieben wie H2 es fuehrt. */
public record QualifiedName(String schema, String name) {

    /** Gequotet fuer H2-SQL: {@code "PUBLIC"."KUNDE"}. */
    public String sql() {
        return DbDialect.H2.quote(schema) + "." + DbDialect.H2.quote(name);
    }

    @Override
    public String toString() {
        return schema + "." + name;
    }
}
