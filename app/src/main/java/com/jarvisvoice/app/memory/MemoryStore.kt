package com.jarvisvoice.app.memory

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * Structured memory (defect 7).
 *
 * The old memory was the last 6,000 raw characters of `memory.txt`, cut with
 * `substring`, with no facts, no preferences, no summaries, no separation
 * between Live and offline — and the whole blob was sent to Google inside
 * the system prompt on every session (token cost + privacy).
 *
 * This replaces it with a Room database (`jarvis_memory.db`):
 * - [MemoryFact]: durable structured facts (`kind` + `key` -> `value`),
 *   e.g. kind "preference", key "wake_word", value "جارفيس".
 * - [ChatTurn]: recent conversation turns, capped by summarization.
 * - [ConversationSummary]: rolling summaries of the turns that were
 *   compacted away, so old context survives without the raw text.
 *
 * Live and offline are strictly separate: every row carries a
 * [SessionKind], every query filters on it, and [MemoryRepository]
 * never mixes the two kinds in one prompt context.
 */

/** Which session a memory row belongs to. Live and offline never mix. */
enum class SessionKind {
    LIVE,
    OFFLINE,
}

/** One durable structured fact: `kind` + `key` identify it, `value` is the content. */
@Entity(tableName = "facts")
data class MemoryFact(
    @PrimaryKey val key: String,
    val kind: String,
    val value: String,
    val updatedAt: Long,
    val sessionKind: String,
)

/** A rolling summary of a compacted batch of old turns. */
@Entity(tableName = "summaries")
data class ConversationSummary(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionKind: String,
    val summary: String,
    val turnCount: Int,
    val createdAt: Long,
)

/** One conversation turn (one user utterance or one Jarvis reply). */
@Entity(tableName = "turns")
data class ChatTurn(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionKind: String,
    val role: String,
    val text: String,
    val createdAt: Long,
)

@Dao
interface MemoryDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFact(fact: MemoryFact)

    @Query("SELECT * FROM facts WHERE sessionKind = :sessionKind ORDER BY updatedAt DESC")
    suspend fun getFacts(sessionKind: String): List<MemoryFact>

    @Insert
    suspend fun insertTurn(turn: ChatTurn)

    /** Most recent turns first. */
    @Query(
        "SELECT * FROM turns WHERE sessionKind = :sessionKind " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit",
    )
    suspend fun getRecentTurns(sessionKind: String, limit: Int): List<ChatTurn>

    /**
     * Deletes every turn except the newest [keepCount] (by creation order).
     * Used after summarization so the database stays bounded.
     */
    @Query(
        "DELETE FROM turns WHERE sessionKind = :sessionKind AND id NOT IN " +
            "(SELECT id FROM turns WHERE sessionKind = :sessionKind " +
            "ORDER BY createdAt DESC, id DESC LIMIT :keepCount)",
    )
    suspend fun deleteOldestTurns(sessionKind: String, keepCount: Int)

    @Insert
    suspend fun insertSummary(summary: ConversationSummary)

    @Query(
        "SELECT * FROM summaries WHERE sessionKind = :sessionKind " +
            "ORDER BY createdAt DESC, id DESC LIMIT 1",
    )
    suspend fun getLatestSummary(sessionKind: String): ConversationSummary?

    @Query("DELETE FROM turns WHERE sessionKind = :sessionKind")
    suspend fun deleteAllTurns(sessionKind: String)
}

@Database(
    entities = [MemoryFact::class, ConversationSummary::class, ChatTurn::class],
    version = 1,
    exportSchema = false,
)
abstract class MemoryDatabase : RoomDatabase() {

    abstract fun memoryDao(): MemoryDao

    companion object {
        fun create(context: Context): MemoryDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                MemoryDatabase::class.java,
                "jarvis_memory.db",
            ).build()
        }
    }
}

/**
 * Repository over [MemoryDao]. All queries are scoped to one [SessionKind];
 * callers pass the kind of the session they are in, and the repository
 * never returns rows of the other kind.
 */
class MemoryRepository(private val dao: MemoryDao) {

    suspend fun addFact(kind: String, key: String, value: String, sessionKind: SessionKind) {
        dao.insertFact(
            MemoryFact(
                key = key,
                kind = kind,
                value = value,
                updatedAt = System.currentTimeMillis(),
                sessionKind = sessionKind.name,
            ),
        )
    }

    suspend fun getFacts(sessionKind: SessionKind): List<MemoryFact> {
        return dao.getFacts(sessionKind.name)
    }

    suspend fun appendTurn(sessionKind: SessionKind, role: String, text: String) {
        dao.insertTurn(
            ChatTurn(
                sessionKind = sessionKind.name,
                role = role,
                text = text,
                createdAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun getRecentTurns(sessionKind: SessionKind, limit: Int = 40): List<ChatTurn> {
        return dao.getRecentTurns(sessionKind.name, limit)
    }

    /**
     * When the stored turns for [sessionKind] exceed [maxTurns], summarizes
     * the oldest batch via [MemorySummarizer], stores the summary, and
     * deletes the summarized turns, keeping the newest [maxTurns].
     *
     * Returns the stored summary, or `null` when no summarization was needed.
     */
    suspend fun summarizeIfNeeded(
        sessionKind: SessionKind,
        maxTurns: Int = 100,
    ): ConversationSummary? {
        // Newest first; anything past maxTurns is the oldest batch.
        val recent = dao.getRecentTurns(sessionKind.name, Int.MAX_VALUE)
        if (recent.size <= maxTurns) return null
        val oldestBatch = recent.drop(maxTurns).reversed() // chronological
        if (oldestBatch.isEmpty()) return null
        val summaryText = MemorySummarizer.summarize(oldestBatch)
        val summary = ConversationSummary(
            sessionKind = sessionKind.name,
            summary = summaryText,
            turnCount = oldestBatch.size,
            createdAt = System.currentTimeMillis(),
        )
        dao.insertSummary(summary)
        dao.deleteOldestTurns(sessionKind.name, maxTurns)
        return summary
    }

    /**
     * Builds the memory block for a prompt: facts as `key: value` lines,
     * then the latest summary, then recent turns. Scoped to [sessionKind]
     * only — Live and offline context are never mixed. The result is
     * truncated to at most [maxChars] characters, keeping the most recent
     * content (the tail) when it does not fit.
     */
    suspend fun buildContextForPrompt(
        sessionKind: SessionKind,
        maxChars: Int = 4000,
    ): String {
        val parts = StringBuilder()
        val facts = dao.getFacts(sessionKind.name)
        if (facts.isNotEmpty()) {
            parts.append("حقائق محفوظة:\n")
            for (fact in facts) {
                parts.append(fact.key).append(": ").append(fact.value).append('\n')
            }
        }
        val summary = dao.getLatestSummary(sessionKind.name)
        if (summary != null) {
            parts.append("ملخص محادثات سابقة:\n")
            parts.append(summary.summary).append('\n')
        }
        val turns = dao.getRecentTurns(sessionKind.name, 40)
        if (turns.isNotEmpty()) {
            parts.append("محادثة أخيرة:\n")
            for (turn in turns.reversed()) { // chronological
                parts.append(turn.role).append(": ").append(turn.text).append('\n')
            }
        }
        val full = parts.toString().trimEnd()
        if (full.isEmpty()) return ""
        return if (full.length <= maxChars) full else full.takeLast(maxChars)
    }
}
