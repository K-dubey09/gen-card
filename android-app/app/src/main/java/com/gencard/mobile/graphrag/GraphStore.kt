package com.gencard.mobile.graphrag

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * The GraphRAG knowledge store — a single SQLite file in app-local storage
 * (filesDir/graphrag/gencard-graph.db). This plays the role of the vector db
 * AND the property graph:
 *
 *   documents   one row per indexed document (name + text hash)
 *   chunks      page-aware text chunks + float32 embedding blob  → vector db
 *   entities    canonical concepts + description + embedding      → nodes
 *   relations   typed directed edges (head → tail) with source chunk
 *   chunk_entities  bipartite links chunk ↔ entity (citation path)
 *   communities label-propagation clusters of entities             → GraphRAG
 *   community_members
 *
 * Everything is pure local storage — closed app / reboot never erases it.
 */
class GraphStore(context: Context) : SQLiteOpenHelper(
    context, dbPath(context), null, DB_VERSION
) {

    companion object {
        const val DB_VERSION = 1

        fun dbPath(context: Context): String {
            val dir = java.io.File(context.filesDir, "graphrag")
            dir.mkdirs()
            return java.io.File(dir, "gencard-graph.db").absolutePath
        }

        fun stableHash(text: String): String {
            // FNV-1a 64-bit → hex (cheap content fingerprint for index reuse)
            var h = -0x340d631b7bdddcdbL
            for (i in text.indices) {
                h = h xor text[i].code.toLong()
                h *= 0x100000001b3L
            }
            return java.lang.Long.toHexString(h)
        }
    }

    data class EntityRow(
        val id: Long, val name: String, val type: String, val desc: String,
        val freq: Int, val vec: FloatArray?
    )

    data class RelationRow(
        val id: Long, val headId: Long, val headName: String,
        val tailId: Long, val tailName: String,
        val rel: String, val desc: String, val weight: Int, val page: Int
    )

    data class ChunkRow(
        val id: Long, val page: Int, val ord: Int, val text: String, val vec: FloatArray?
    )

    data class CommunityRow(val id: Long, val size: Int, val summary: String)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE documents(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, text_hash TEXT, " +
                "n_chunks INTEGER, created_at INTEGER)"
        )
        db.execSQL(
            "CREATE TABLE chunks(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id INTEGER, page INTEGER, ord INTEGER, " +
                "text TEXT, vec BLOB)"
        )
        db.execSQL(
            "CREATE TABLE entities(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id INTEGER, name TEXT, type TEXT, " +
                "desc TEXT, freq INTEGER, vec BLOB)"
        )
        db.execSQL(
            "CREATE TABLE relations(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id INTEGER, head_id INTEGER, tail_id INTEGER, " +
                "rel TEXT, desc TEXT, weight INTEGER, page INTEGER, chunk_id INTEGER)"
        )
        db.execSQL(
            "CREATE TABLE chunk_entities(" +
                "chunk_id INTEGER, entity_id INTEGER, " +
                "PRIMARY KEY(chunk_id, entity_id))"
        )
        db.execSQL(
            "CREATE TABLE communities(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id INTEGER, size INTEGER, summary TEXT)"
        )
        db.execSQL(
            "CREATE TABLE community_members(" +
                "community_id INTEGER, entity_id INTEGER, " +
                "PRIMARY KEY(community_id, entity_id))"
        )
        db.execSQL("CREATE INDEX idx_chunks_doc ON chunks(doc_id)")
        db.execSQL("CREATE INDEX idx_entities_doc ON entities(doc_id)")
        db.execSQL("CREATE INDEX idx_relations_doc ON relations(doc_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 schema is the first; future migrations go here.
        onCreate(db)
    }

    // ── documents ──────────────────────────────────────────────────────────

    fun findDoc(name: String, textHash: String): Long? {
        readableDatabase.rawQuery(
            "SELECT id FROM documents WHERE name=? AND text_hash=? LIMIT 1",
            arrayOf(name, textHash)
        ).use { c -> if (c.moveToFirst()) return c.getLong(0) }
        return null
    }

    fun insertDoc(name: String, textHash: String, nChunks: Int): Long =
        writableDatabase.insert(
            "documents", null,
            android.content.ContentValues().apply {
                put("name", name); put("text_hash", textHash)
                put("n_chunks", nChunks); put("created_at", System.currentTimeMillis())
            }
        )

    /** Removes a document and every entity/relation/chunk that belongs to it. */
    fun deleteDoc(docId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val idStr = docId.toString()
            db.execSQL("DELETE FROM chunk_entities WHERE chunk_id IN (SELECT id FROM chunks WHERE doc_id=?)", arrayOf(idStr))
            db.execSQL("DELETE FROM community_members WHERE community_id IN (SELECT id FROM communities WHERE doc_id=?)", arrayOf(idStr))
            db.execSQL("DELETE FROM chunks WHERE doc_id=?", arrayOf(idStr))
            db.execSQL("DELETE FROM relations WHERE doc_id=?", arrayOf(idStr))
            db.execSQL("DELETE FROM entities WHERE doc_id=?", arrayOf(idStr))
            db.execSQL("DELETE FROM communities WHERE doc_id=?", arrayOf(idStr))
            db.execSQL("DELETE FROM documents WHERE id=?", arrayOf(idStr))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun docCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM documents", null).use { c ->
            c.moveToFirst(); return c.getInt(0)
        }
    }

    /** All indexed document ids, oldest first (used by cross-doc chat retrieval). */
    fun docIds(): List<Long> {
        val out = mutableListOf<Long>()
        readableDatabase.rawQuery("SELECT id FROM documents ORDER BY id", null).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0))
        }
        return out
    }

    /** Display name of a document id (null when gone). */
    fun docName(docId: Long): String? {
        readableDatabase.rawQuery(
            "SELECT name FROM documents WHERE id=? LIMIT 1", arrayOf(docId.toString())
        ).use { c -> if (c.moveToFirst()) return c.getString(0) }
        return null
    }

    // ── chunks ─────────────────────────────────────────────────────────────

    fun insertChunk(docId: Long, page: Int, ord: Int, text: String, vec: FloatArray?): Long {
        val cv = android.content.ContentValues().apply {
            put("doc_id", docId); put("page", page); put("ord", ord)
            put("text", text)
            if (vec != null) put("vec", Embedder.toBlob(vec))
        }
        return writableDatabase.insert("chunks", null, cv)
    }

    fun chunksFor(docId: Long): List<ChunkRow> {
        val out = mutableListOf<ChunkRow>()
        readableDatabase.rawQuery(
            "SELECT id, page, ord, text, vec FROM chunks WHERE doc_id=? ORDER BY page, ord",
            arrayOf(docId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val blob = c.getBlob(4)
                out.add(
                    ChunkRow(c.getLong(0), c.getInt(1), c.getInt(2), c.getString(3),
                        blob?.let { Embedder.fromBlob(it) })
                )
            }
        }
        return out
    }

    // ── entities ───────────────────────────────────────────────────────────

    /** Find by case-insensitive name within the doc — used to dedupe/merge. */
    fun entityByName(docId: Long, name: String): EntityRow? {
        readableDatabase.rawQuery(
            "SELECT id, name, type, desc, freq, vec FROM entities WHERE doc_id=? AND lower(name)=lower(?) LIMIT 1",
            arrayOf(docId.toString(), name)
        ).use { c ->
            if (c.moveToFirst()) {
                val blob = c.getBlob(5)
                return EntityRow(
                    c.getLong(0), c.getString(1), c.getString(2) ?: "concept",
                    c.getString(3) ?: "", c.getInt(4), blob?.let { Embedder.fromBlob(it) }
                )
            }
        }
        return null
    }

    fun insertEntity(docId: Long, name: String, type: String, desc: String, freq: Int, vec: FloatArray?): Long {
        val cv = android.content.ContentValues().apply {
            put("doc_id", docId); put("name", name); put("type", type)
            put("desc", desc); put("freq", freq)
            if (vec != null) put("vec", Embedder.toBlob(vec))
        }
        return writableDatabase.insert("entities", null, cv)
    }

    fun bumpEntityFreq(id: Long, extra: Int, betterDesc: String?) {
        val db = writableDatabase
        db.execSQL("UPDATE entities SET freq = freq + ? WHERE id=?", arrayOf(extra, id))
        if (!betterDesc.isNullOrBlank()) {
            db.execSQL(
                "UPDATE entities SET desc = CASE WHEN length(?) > length(desc) THEN ? ELSE desc END WHERE id=?",
                arrayOf(betterDesc, betterDesc, id)
            )
        }
    }

    fun entitiesFor(docId: Long): List<EntityRow> {
        val out = mutableListOf<EntityRow>()
        readableDatabase.rawQuery(
            "SELECT id, name, type, desc, freq, vec FROM entities WHERE doc_id=? ORDER BY freq DESC",
            arrayOf(docId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val blob = c.getBlob(5)
                out.add(
                    EntityRow(
                        c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "concept",
                        c.getString(3) ?: "", c.getInt(4), blob?.let { Embedder.fromBlob(it) }
                    )
                )
            }
        }
        return out
    }

    // ── relations ──────────────────────────────────────────────────────────

    fun insertRelation(
        docId: Long, headId: Long, tailId: Long,
        rel: String, desc: String, weight: Int, page: Int, chunkId: Long
    ) {
        // merge duplicates (same head+tail+rel) by bumping weight
        val db = writableDatabase
        var existing = -1L
        db.rawQuery(
            "SELECT id FROM relations WHERE doc_id=? AND head_id=? AND tail_id=? AND rel=? LIMIT 1",
            arrayOf(docId.toString(), headId.toString(), tailId.toString(), rel)
        ).use { c -> if (c.moveToFirst()) existing = c.getLong(0) }
        if (existing > 0) {
            db.execSQL("UPDATE relations SET weight = weight + 1 WHERE id=?", arrayOf(existing.toString()))
        } else {
            val cv = android.content.ContentValues().apply {
                put("doc_id", docId); put("head_id", headId); put("tail_id", tailId)
                put("rel", rel); put("desc", desc); put("weight", weight)
                put("page", page); put("chunk_id", chunkId)
            }
            db.insert("relations", null, cv)
        }
    }

    fun relationsFor(docId: Long): List<RelationRow> {
        val out = mutableListOf<RelationRow>()
        readableDatabase.rawQuery(
            "SELECT r.id, r.head_id, h.name, r.tail_id, t.name, r.rel, r.desc, r.weight, r.page " +
                "FROM relations r JOIN entities h ON h.id=r.head_id " +
                "JOIN entities t ON t.id=r.tail_id WHERE r.doc_id=? ORDER BY r.weight DESC",
            arrayOf(docId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    RelationRow(
                        c.getLong(0), c.getLong(1), c.getString(2) ?: "",
                        c.getLong(3), c.getString(4) ?: "",
                        c.getString(5) ?: "related to", c.getString(6) ?: "",
                        c.getInt(7), c.getInt(8)
                    )
                )
            }
        }
        return out
    }

    // ── chunk ↔ entity links ───────────────────────────────────────────────

    fun linkChunkEntity(chunkId: Long, entityId: Long) {
        writableDatabase.execSQL(
            "INSERT OR IGNORE INTO chunk_entities(chunk_id, entity_id) VALUES(?,?)",
            arrayOf(chunkId.toString(), entityId.toString())
        )
    }

    fun entityIdsForChunk(chunkId: Long): Set<Long> {
        val out = mutableSetOf<Long>()
        readableDatabase.rawQuery(
            "SELECT entity_id FROM chunk_entities WHERE chunk_id=?",
            arrayOf(chunkId.toString())
        ).use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
        return out
    }

    fun chunkIdsForEntity(entityId: Long): Set<Long> {
        val out = mutableSetOf<Long>()
        readableDatabase.rawQuery(
            "SELECT chunk_id FROM chunk_entities WHERE entity_id=?",
            arrayOf(entityId.toString())
        ).use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
        return out
    }

    // ── communities ────────────────────────────────────────────────────────

    fun insertCommunity(docId: Long, memberIds: List<Long>, summary: String): Long {
        val db = writableDatabase
        val id = db.insert(
            "communities", null,
            android.content.ContentValues().apply {
                put("doc_id", docId); put("size", memberIds.size); put("summary", summary)
            }
        )
        for (m in memberIds) {
            db.execSQL(
                "INSERT OR IGNORE INTO community_members(community_id, entity_id) VALUES(?,?)",
                arrayOf(id.toString(), m.toString())
            )
        }
        return id
    }

    fun communitiesFor(docId: Long): List<CommunityRow> {
        val out = mutableListOf<CommunityRow>()
        readableDatabase.rawQuery(
            "SELECT id, size, summary FROM communities WHERE doc_id=? ORDER BY size DESC",
            arrayOf(docId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(CommunityRow(c.getLong(0), c.getInt(1), c.getString(2) ?: ""))
            }
        }
        return out
    }

    fun communityMembers(communityId: Long): List<EntityRow> {
        val out = mutableListOf<EntityRow>()
        readableDatabase.rawQuery(
            "SELECT e.id, e.name, e.type, e.desc, e.freq, e.vec FROM community_members m " +
                "JOIN entities e ON e.id=m.entity_id WHERE m.community_id=? ORDER BY e.freq DESC",
            arrayOf(communityId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val blob = c.getBlob(5)
                out.add(
                    EntityRow(
                        c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "concept",
                        c.getString(3) ?: "", c.getInt(4), blob?.let { Embedder.fromBlob(it) }
                    )
                )
            }
        }
        return out
    }
}
