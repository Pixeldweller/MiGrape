package com.pixeldweller.migrape.recovery;

import org.h2.engine.MetaRecord;
import org.h2.mvstore.DataUtils;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.Page;
import org.h2.mvstore.db.ValueDataType;
import org.h2.mvstore.tx.TransactionStore;
import org.h2.mvstore.type.ByteArrayDataType;
import org.h2.mvstore.type.LongDataType;
import org.h2.result.SearchRow;
import org.h2.value.VersionedValue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;

/** Beschaedigt gezielt einzelne B-Baum-Seiten einer H2-Datei, wie es ein Absturz oder ein
 *  Plattenfehler tun wuerde. Kaputt gemacht wird der Pruefwert im Seitenkopf (Byte 4-5): H2
 *  erkennt die Seite dann sicher als defekt ("File corrupted in chunk ..."), alle anderen Seiten
 *  bleiben lesbar. */
final class MvFileDamage {

    private static final int BLOCK_SIZE = 4096;

    private MvFileDamage() {
    }

    /** Beschaedigt ein Blatt der Tabellen-Map: unter der Wurzel Kind {@code childIndex}, darunter
     *  (bei tieferen Baeumen) jeweils das zweite Kind -- also eines mitten in der Tabelle.
     *  @return der Schluesselbereich, der damit unlesbar wird */
    static KeyRange damageLeaf(Path mvDb, String table, int childIndex) throws IOException {
        long filePosition;
        Long from = null;
        Long to = null;
        try (MVStore store = new MVStore.Builder().fileName(mvDb.toString()).readOnly().open()) {
            Page<Long, VersionedValue<SearchRow>> page = tableMap(store, table).getRootPage();
            if (page.isLeaf()) {
                throw new IllegalStateException(table + " hat nur eine Seite -- mehr Testdaten noetig");
            }
            int index = childIndex;
            while (!page.isLeaf()) {
                index = Math.min(index, page.getRawChildPageCount() - 1);
                if (index > 0) {
                    from = page.getKey(index - 1);
                }
                if (index < page.getKeyCount()) {
                    to = page.getKey(index);
                }
                page = page.getChildPage(index);
                index = 1;
            }
            filePosition = filePosition(store, page.getPos());
        }
        flipCheckValue(mvDb, filePosition);
        return new KeyRange(from, to);
    }

    /** Beschaedigt die Wurzelseite: die ganze Tabelle wird unlesbar. */
    static void damageRoot(Path mvDb, String table) throws IOException {
        long filePosition;
        try (MVStore store = new MVStore.Builder().fileName(mvDb.toString()).readOnly().open()) {
            filePosition = filePosition(store, tableMap(store, table).getRootPage().getPos());
        }
        flipCheckValue(mvDb, filePosition);
    }

    /** Beschaedigt das erste Blatt der LOB-Datenbloecke (Map lobData): die aeltesten ausgelagerten
     *  LOBs werden unlesbar, die Tabellenseiten bleiben intakt. */
    static void damageFirstLobBlock(Path mvDb) throws IOException {
        long filePosition;
        try (MVStore store = new MVStore.Builder().fileName(mvDb.toString()).readOnly().open()) {
            MVMap<Long, byte[]> lobData = store.openMap("lobData", new MVMap.Builder<Long, byte[]>()
                    .keyType(LongDataType.INSTANCE).valueType(ByteArrayDataType.INSTANCE));
            Page<Long, byte[]> page = lobData.getRootPage();
            if (page.isLeaf()) {
                throw new IllegalStateException("lobData hat nur eine Seite -- mehr LOB-Testdaten noetig");
            }
            while (!page.isLeaf()) {
                page = page.getChildPage(0);
            }
            filePosition = filePosition(store, page.getPos());
        }
        flipCheckValue(mvDb, filePosition);
    }

    static int tableId(MVStore store, String table) {
        TransactionStore tx = new TransactionStore(store, new ValueDataType());
        MVMap<Long, VersionedValue<SearchRow>> meta = tx.openMap("table.0", null, null);
        for (Map.Entry<Long, VersionedValue<SearchRow>> e : meta.entrySet()) {
            MetaRecord r = new MetaRecord(e.getValue().getCurrentValue());
            SchemaRecord record = new SchemaRecord(r.getId(), r.getObjectType(), r.getSQL());
            if (record.tableName().map(n -> n.name().equals(table)).orElse(false)) {
                return r.getId();
            }
        }
        throw new IllegalArgumentException("Tabelle nicht gefunden: " + table);
    }

    private static MVMap<Long, VersionedValue<SearchRow>> tableMap(MVStore store, String table) {
        TransactionStore tx = new TransactionStore(store, new ValueDataType());
        return tx.openMap("table." + tableId(store, table), null, null);
    }

    private static long filePosition(MVStore store, long pagePos) {
        int chunkId = DataUtils.getPageChunkId(pagePos);
        int offset = DataUtils.getPageOffset(pagePos);
        String chunk = store.getLayoutMap().get("chunk." + Integer.toHexString(chunkId));
        long block = Long.parseLong(DataUtils.parseMap(chunk).get("block"), 16);
        return block * BLOCK_SIZE + offset;
    }

    private static void flipCheckValue(Path file, long pagePosition) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer read = ByteBuffer.allocate(2);
            channel.read(read, pagePosition + 4);
            read.flip();
            short check = read.getShort();
            ByteBuffer write = ByteBuffer.allocate(2).putShort((short) ~check);
            write.flip();
            channel.write(write, pagePosition + 4);
        }
    }
}
