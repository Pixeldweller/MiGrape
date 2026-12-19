package com.pixeldweller.migrape.recovery;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Inhalt der Metatabelle einer Datei. {@code complete} ist false, wenn Teile davon unlesbar waren
 *  -- dann koennen Objekte fehlen und das Schema taugt nicht als Vorlage fuer die Zieldatei. */
record MetaSnapshot(List<SchemaRecord> records, boolean complete, List<String> problems) {

    MetaSnapshot {
        records = List.copyOf(records);
        problems = List.copyOf(problems);
    }

    /** Tabellen mit Daten: Name -> Objekt-ID (= Nummer der Daten-Map {@code table.<id>}). */
    Map<QualifiedName, Integer> tableIds() {
        Map<QualifiedName, Integer> result = new LinkedHashMap<>();
        for (SchemaRecord r : records) {
            r.tableName().ifPresent(name -> result.put(name, r.id()));
        }
        return result;
    }

    boolean hasRecord(int id) {
        for (SchemaRecord r : records) {
            if (r.id() == id) {
                return true;
            }
        }
        return false;
    }
}
