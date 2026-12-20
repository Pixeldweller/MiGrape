package com.pixeldweller.migrape.recovery;

import com.pixeldweller.migrape.util.Log;
import org.h2.mvstore.DataUtils;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.MVStoreException;
import org.h2.mvstore.Page;
import org.h2.mvstore.StreamStore;
import org.h2.mvstore.db.LobStorageMap;
import org.h2.mvstore.db.RowDataType;
import org.h2.mvstore.db.ValueDataType;
import org.h2.mvstore.tx.Transaction;
import org.h2.mvstore.tx.TransactionStore;
import org.h2.mvstore.tx.VersionedValueType;
import org.h2.mvstore.type.ByteArrayDataType;
import org.h2.mvstore.type.LongDataType;
import org.h2.result.RowFactory;
import org.h2.result.SearchRow;
import org.h2.value.CompareMode;
import org.h2.value.VersionedValue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Eine H2-Datei (Format 3, H2 2.2.x), direkt auf MVStore-Ebene und nur lesend geoeffnet.
 *
 *  Bewusst ohne die H2-Engine: die oeffnet eine beschaedigte Datei oft gar nicht erst, und sie
 *  wuerde beim Oeffnen schreiben (Rollback offener Transaktionen, Aufraeumen). Hier wird die Datei
 *  nie veraendert -- auch das Backup nicht.
 *
 *  Zeilen kommen roh, so wie H2 sie speichert: ohne Spalteninformation. Das ist wichtig fuer
 *  ENUM-Spalten: H2 speichert dort nur die Ordinalzahl, und zwar <em>1-basiert</em> (erstes Label
 *  = 1). Werte unter 16 haben sogar dasselbe Byteformat wie ein normaler INTEGER. Die Zuordnung
 *  zum Label macht {@link SourceTable} anhand der Spaltendefinition. */
final class MvStoreSource implements AutoCloseable {

    /** Transaction.LOG_ID_BITS -- in H2 nicht oeffentlich. Die Operation-ID eines unbestaetigten
     *  Wertes enthaelt in den oberen Bits die Transaktions-ID. */
    private static final int LOG_ID_BITS = 40;

    final String label;
    final Path file;
    final boolean recoveryMode;
    private final MVStore store;
    /** Liefert die gespeicherten Datentypen der Maps (Typ-Registry "_"). null, wenn unlesbar. */
    private final TransactionStore txStore;
    private final Set<Integer> committedTransactions;
    private final List<String> problems = new ArrayList<>();

    private boolean lobsOpened;
    private MVMap<Long, LobStorageMap.BlobMeta> lobMap;
    private StreamStore lobStream;
    private String lobProblem;

    private MvStoreSource(String label, Path file, MVStore store, boolean recoveryMode) {
        this.label = label;
        this.file = file;
        this.store = store;
        this.recoveryMode = recoveryMode;

        TransactionStore tx = null;
        try {
            tx = new TransactionStore(store, new ValueDataType());
        } catch (Throwable t) {
            PageCursor.rethrowIfFatal(t);
            problems.add("Typ-Registry nicht lesbar (" + PageCursor.describe(t)
                    + "), Datentypen werden aus dem Schema abgeleitet");
        }
        this.txStore = tx;
        this.committedTransactions = readCommittedTransactions(tx);
    }

    /** Oeffnet erst regulaer (nur lesend). Klappt das nicht, im Recovery-Modus des MVStore: der
     *  durchsucht die ganze Datei nach dem neuesten vollstaendigen Satz von Chunks. */
    static MvStoreSource open(Path file, String label) {
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException(label + ": Datei nicht gefunden: " + file);
        }
        try {
            MVStore store = new MVStore.Builder().fileName(file.toString()).readOnly().open();
            return new MvStoreSource(label, file, store, false);
        } catch (Throwable strict) {
            PageCursor.rethrowIfFatal(strict);
            if (strict instanceof MVStoreException e && e.getErrorCode() == DataUtils.ERROR_FILE_LOCKED) {
                throw new IllegalStateException(label + ": " + file + " ist von einem anderen Prozess geoeffnet "
                        + "(laeuft die Anwendung/Tomcat noch, oder eine H2-Konsole?). Diesen Prozess beenden und "
                        + "erneut versuchen.", e);
            }
            Log.warn(label + ": regulaeres Oeffnen fehlgeschlagen (" + PageCursor.describe(strict)
                    + "), versuche den Recovery-Modus des MVStore");
            try {
                MVStore store = new MVStore.Builder().fileName(file.toString()).readOnly().recoveryMode().open();
                return new MvStoreSource(label, file, store, true);
            } catch (Throwable t) {
                PageCursor.rethrowIfFatal(t);
                throw new IllegalStateException(label + " (" + file + ") ist auch im Recovery-Modus nicht lesbar: "
                        + PageCursor.describe(t), t);
            }
        }
    }

    List<String> problems() {
        return Collections.unmodifiableList(problems);
    }

    /** Liest die Metatabelle (Map {@code table.0}). Auch sie wird seitenweise gelesen: ein
     *  beschaedigter Teil kostet nur die Objekte, die dort standen. */
    MetaSnapshot readMeta() {
        List<SchemaRecord> records = new ArrayList<>();
        List<String> metaProblems = new ArrayList<>();
        TableMap meta = openTable(0, 4);
        if (meta.map() == null) {
            metaProblems.add("Metatabelle nicht lesbar: " + meta.problem());
            return new MetaSnapshot(records, false, metaProblems);
        }
        PageCursor<VersionedValue<SearchRow>> cursor = meta.cursor();
        for (PageCursor.Item<VersionedValue<SearchRow>> item; (item = cursor.next()) != null; ) {
            if (item.isGap()) {
                metaProblems.add("Metatabelle, Schluessel " + item.gap() + ": " + item.problem());
                continue;
            }
            SearchRow row = visibleRow(item.value());
            if (row == null) {
                continue;
            }
            try {
                records.add(new SchemaRecord(row.getValue(0).getInt(), row.getValue(2).getInt(),
                        row.getValue(3).getString()));
            } catch (RuntimeException e) {
                metaProblems.add("Metatabelle, Schluessel " + item.key() + ": " + PageCursor.describe(e));
            }
        }
        return new MetaSnapshot(records, metaProblems.isEmpty(), metaProblems);
    }

    /** IDs aller Tabellen-Maps ({@code table.<id>}) ausser der Metatabelle. */
    Set<Integer> tableMapIds() {
        Set<Integer> ids = new TreeSet<>();
        for (String name : store.getMapNames()) {
            if (name.startsWith("table.")) {
                try {
                    int id = Integer.parseInt(name.substring("table.".length()));
                    if (id != 0) {
                        ids.add(id);
                    }
                } catch (NumberFormatException ignored) {
                    // keine Tabellen-Map
                }
            }
        }
        return ids;
    }

    /** Oeffnet die Daten-Map einer Tabelle.
     *
     *  Zuerst mit den Datentypen aus der Typ-Registry der Datei: die sagen selbst, wie viele
     *  Spalten eine Zeile hat. Ist die Registry beschaedigt, wird der Zeilentyp aus der
     *  Spaltenanzahl des Schemas gebaut ({@code columnCountHint}).
     *
     *  Wichtig: eine Tabellen-Map mit dem Standardtyp zu oeffnen ({@code mvStore.openMap(name)})
     *  liefert Muell bzw. "Unsupported type ..."-Fehler, auch wenn die Datei voellig intakt ist. */
    TableMap openTable(int id, int columnCountHint) {
        String name = "table." + id;
        if (!store.hasMap(name)) {
            return TableMap.failed("Map " + name + " existiert nicht");
        }
        String problem = null;
        if (txStore != null) {
            try {
                MVMap<Long, VersionedValue<SearchRow>> map = txStore.openMap(name, null, null);
                return checkRoot(map);
            } catch (Throwable t) {
                PageCursor.rethrowIfFatal(t);
                problem = PageCursor.describe(t);
            }
        }
        if (columnCountHint > 0) {
            try {
                return checkRoot(store.openMap(name, rowMapBuilder(columnCountHint)));
            } catch (Throwable t) {
                PageCursor.rethrowIfFatal(t);
                String message = PageCursor.describe(t);
                problem = problem == null || problem.equals(message) ? message : problem + "; " + message;
            }
        }
        return TableMap.failed(problem == null ? "Datentyp der Map unbekannt" : problem);
    }

    private static MVMap.Builder<Long, VersionedValue<SearchRow>> rowMapBuilder(int columnCount) {
        RowDataType rowType = RowFactory.getDefaultRowFactory().createRowFactory(null,
                CompareMode.getInstance(null, 0), null, new int[columnCount], null, null, columnCount, false)
                .getRowDataType();
        return new MVMap.Builder<Long, VersionedValue<SearchRow>>()
                .keyType(LongDataType.INSTANCE)
                .valueType(new VersionedValueType<>(rowType));
    }

    private TableMap checkRoot(MVMap<Long, VersionedValue<SearchRow>> map) {
        Page<Long, VersionedValue<SearchRow>> root = map.getRootPage();
        if (root.getPos() == 0 && hasPersistedRoot(map.getId())) {
            return TableMap.failed("Wurzelseite unlesbar (vom MVStore durch leere Seite ersetzt)");
        }
        return new TableMap(map, null);
    }

    private boolean hasPersistedRoot(int mapId) {
        String pos = store.getLayoutMap().get("root." + Integer.toHexString(mapId));
        try {
            return pos != null && Long.parseUnsignedLong(pos, 16) != 0;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    /** Der Stand einer Zeile, den H2 nach dem Oeffnen zeigen wuerde: bestaetigte Werte direkt; bei
     *  Werten einer zum Absturzzeitpunkt offenen Transaktion der zuletzt bestaetigte Wert -- ausser
     *  die Transaktion war schon bestaetigt und nur noch nicht aufgeraeumt.
     *
     *  @return die Zeile oder null, wenn sie in diesem Stand nicht existiert */
    SearchRow visibleRow(VersionedValue<SearchRow> value) {
        if (value == null) {
            return null;
        }
        long operationId = value.getOperationId();
        if (operationId == 0) {
            return value.getCurrentValue();
        }
        int transactionId = (int) (operationId >>> LOG_ID_BITS);
        return committedTransactions.contains(transactionId) ? value.getCurrentValue() : value.getCommittedValue();
    }

    static boolean isPending(VersionedValue<SearchRow> value) {
        return value != null && value.getOperationId() != 0;
    }

    /** Liest einen ausgelagerten LOB komplett ein.
     *  @throws IOException wenn LOB-Verzeichnis oder Datenbloecke unlesbar sind */
    byte[] readLob(long lobId) throws IOException {
        openLobs();
        if (lobMap == null) {
            throw new IOException("LOB-Speicher nicht lesbar: " + lobProblem);
        }
        try {
            LobStorageMap.BlobMeta meta = lobMap.get(lobId);
            if (meta == null) {
                throw new IOException("LOB " + lobId + " fehlt im LOB-Verzeichnis");
            }
            try (InputStream in = lobStream.get(meta.streamStoreId)) {
                return in.readAllBytes();
            }
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            PageCursor.rethrowIfFatal(t);
            throw new IOException("LOB " + lobId + " nicht lesbar: " + PageCursor.describe(t), t);
        }
    }

    private void openLobs() {
        if (lobsOpened) {
            return;
        }
        lobsOpened = true;
        if (!store.hasMap("lobMap") || !store.hasMap("lobData")) {
            lobProblem = "Datei enthaelt keinen LOB-Speicher";
            return;
        }
        try {
            lobMap = store.openMap("lobMap", new MVMap.Builder<Long, LobStorageMap.BlobMeta>()
                    .keyType(LongDataType.INSTANCE).valueType(LobStorageMap.BlobMeta.Type.INSTANCE));
            MVMap<Long, byte[]> lobData = store.openMap("lobData", new MVMap.Builder<Long, byte[]>()
                    .keyType(LongDataType.INSTANCE).valueType(ByteArrayDataType.INSTANCE));
            lobStream = new StreamStore(lobData);
        } catch (Throwable t) {
            PageCursor.rethrowIfFatal(t);
            lobMap = null;
            lobProblem = PageCursor.describe(t);
        }
    }

    // ---- Kennzahlen fuer den Ueberlauf-Check ------------------------------------------------

    Map<String, Object> storeHeader() {
        return store.getStoreHeader();
    }

    int mapCount() {
        return store.getMapNames().size();
    }

    /** Hoechste vergebene Map-ID. Der MVStore zaehlt sie als int hoch; nach dem Oeffnen
     *  startet der Zaehler bei der hoechsten noch vorhandenen ID. */
    int maxMapId() {
        int max = 0;
        for (Map.Entry<String, String> e : store.getMetaMap().entrySet()) {
            if (e.getKey().startsWith("name.")) {
                try {
                    max = Math.max(max, Integer.parseUnsignedInt(e.getValue(), 16));
                } catch (NumberFormatException ignored) {
                    // kein Map-Eintrag
                }
            }
        }
        return max;
    }

    /** Hoechste LOB-ID oder null, wenn es keine LOBs gibt bzw. das Verzeichnis unlesbar ist. */
    Long maxLobId() {
        openLobs();
        try {
            return lobMap == null ? null : lobMap.lastKey();
        } catch (Throwable t) {
            PageCursor.rethrowIfFatal(t);
            return null;
        }
    }

    /** Hoechste Chunk-ID, auf die das Layout verweist, oder -1: die Chunk-Eintraege (der neueste
     *  Chunk traegt sich erst im naechsten ein) und die Wurzelseiten der Maps (die zuletzt
     *  geaenderten liegen im neuesten Chunk, die Seitenposition enthaelt die Chunk-ID). Der
     *  Store-Header zeigt nach einem Absturz oft noch auf einen aelteren Chunk. */
    long lastChunkId() {
        long max = -1;
        for (Map.Entry<String, String> e : store.getLayoutMap().entrySet()) {
            try {
                if (e.getKey().startsWith("chunk.")) {
                    max = Math.max(max, Long.parseLong(e.getKey().substring("chunk.".length()), 16));
                } else if (e.getKey().startsWith("root.")) {
                    max = Math.max(max, DataUtils.getPageChunkId(Long.parseUnsignedLong(e.getValue(), 16)));
                }
            } catch (NumberFormatException ignored) {
                // fremder Eintrag
            }
        }
        return max;
    }

    /** Schreibzeitpunkt eines Chunks in Millisekunden seit Anlage der Datei (Feld "time" des
     *  Layout-Eintrags chunk.&lt;id&gt;), oder null, wenn unbekannt. */
    Long chunkTime(long chunkId) {
        try {
            String chunk = store.getLayoutMap().get("chunk." + Long.toHexString(chunkId));
            String time = chunk == null ? null : DataUtils.parseMap(chunk).get("time");
            return time == null ? null : Long.parseLong(time, 16);
        } catch (RuntimeException e) {
            return null;
        }
    }

    long fileSize() {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return -1;
        }
    }

    @Override
    public void close() {
        try {
            store.closeImmediately();
        } catch (Throwable t) {
            PageCursor.rethrowIfFatal(t);
            Log.warn(label + ": Schliessen fehlgeschlagen (" + PageCursor.describe(t) + ")");
        }
    }

    /** Transaktionen, die zum Absturzzeitpunkt schon bestaetigt, aber noch nicht aufgeraeumt waren.
     *  {@code init()} versucht dabei teils zu schreiben und scheitert an der nur lesend geoeffneten
     *  Datei -- dann helfen die Namen der Undo-Logs: {@code undoLog-<id>} heisst bestaetigt. */
    private Set<Integer> readCommittedTransactions(TransactionStore tx) {
        Set<Integer> committed = new HashSet<>();
        if (tx != null) {
            try {
                tx.init();
            } catch (Throwable t) {
                PageCursor.rethrowIfFatal(t);
            }
            try {
                for (Transaction t : tx.getOpenTransactions()) {
                    if (t.getStatus() == Transaction.STATUS_COMMITTED) {
                        committed.add(t.getId());
                    }
                }
            } catch (Throwable t) {
                PageCursor.rethrowIfFatal(t);
            }
        }
        for (String name : store.getMapNames()) {
            if (name.startsWith("undoLog-")) {
                try {
                    committed.add(Integer.parseInt(name.substring("undoLog-".length())));
                } catch (NumberFormatException ignored) {
                    // anderes Namensschema
                }
            }
        }
        return committed;
    }

    /** Daten-Map einer Tabelle, oder der Grund, warum sie nicht geoeffnet werden konnte. */
    record TableMap(MVMap<Long, VersionedValue<SearchRow>> map, String problem) {

        static TableMap failed(String problem) {
            return new TableMap(null, problem);
        }

        PageCursor<VersionedValue<SearchRow>> cursor() {
            return new PageCursor<>(map.getRootPage());
        }

        /** Anzahl Eintraege laut B-Baum -- steht in den inneren Knoten und ist deshalb auch fuer
         *  unlesbare Seiten bekannt. */
        long expectedEntries() {
            try {
                return map.sizeAsLong();
            } catch (RuntimeException e) {
                return -1;
            }
        }
    }
}
