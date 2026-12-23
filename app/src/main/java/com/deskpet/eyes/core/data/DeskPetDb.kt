package com.deskpet.eyes.core.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.io.File

/**
 * 统一本地数据库（deskpet_chat.db）。
 *
 * v1（Phase 2）：sessions / messages。
 * v2（Phase 3）：保留旧表与自增 id，为 sessions / messages 增加 uuid 等同步字段；
 * 新增 devices / users / households / conversations / memories / memory_sources /
 * user_profiles / conversation_summaries / events / tasks / reminders / tool_definitions /
 * usage_records / sync_outbox / schema_migrations。
 *
 * 迁移原则：只增不删，先备份再迁移（deskpet_chat.db.v1.bak），任何一步失败都不删除旧表。
 */
class DeskPetDb private constructor(ctx: Context) :
    SQLiteOpenHelper(ctx.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appCtx: Context = ctx.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        createV1(db)
        migrateV1toV2(db, backup = false)
        migrateV2toV3(db)
        migrateV3toV4(db)
        migrateV4toV5(db)
        migrateV5toV6(db)
        migrateV6toV7(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Log.i(TAG, "DB_UPGRADE old=$oldVersion new=$newVersion")
        if (oldVersion < 2) migrateV1toV2(db, backup = true)
        if (oldVersion < 3) migrateV2toV3(db)
        if (oldVersion < 4) migrateV3toV4(db)
        if (oldVersion < 5) migrateV4toV5(db)
        if (oldVersion < 6) migrateV5toV6(db)
        if (oldVersion < 7) migrateV6toV7(db)
    }

    /**
     * v7（P5.4/5.5/5.6）：记忆 2.0 与自主智能体。
     * - memory_vectors：本地 BGE 向量（按 memory_id 增量更新，模型更换时按 model 标签重建）；
     * - memory_events / memory_event_links：事件时间线（同一系列事件保留历史进展）；
     * - agent_goals / agent_actions / agent_state：自主目标、行动审计与运行时状态（重启保留）；
     * - persona_diary / persona_traits：日记与缓慢成长的人格偏好（分成员）。
     * 全部 CREATE IF NOT EXISTS，不删旧数据。
     */
    private fun migrateV6toV7(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_vectors(
                memory_id TEXT PRIMARY KEY,
                model TEXT NOT NULL,
                dim INTEGER NOT NULL,
                vec BLOB NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mvec_model ON memory_vectors(model, updated_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_events(
                id TEXT PRIMARY KEY,
                owner TEXT NOT NULL DEFAULT '',
                series_key TEXT NOT NULL DEFAULT '',
                title TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'UNKNOWN',
                summary TEXT NOT NULL DEFAULT '',
                source TEXT NOT NULL DEFAULT 'USER_STATEMENT',
                confidence REAL NOT NULL DEFAULT 0.7,
                importance REAL NOT NULL DEFAULT 0.5,
                occurred_at INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                valid INTEGER NOT NULL DEFAULT 1
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mevent_owner ON memory_events(owner, status, updated_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mevent_series ON memory_events(series_key, updated_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_event_links(
                event_id TEXT NOT NULL,
                memory_id TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'EVIDENCE',
                created_at INTEGER NOT NULL,
                PRIMARY KEY(event_id, memory_id)
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS agent_goals(
                id TEXT PRIMARY KEY,
                owner TEXT NOT NULL DEFAULT '',
                title TEXT NOT NULL,
                detail TEXT NOT NULL DEFAULT '',
                kind TEXT NOT NULL DEFAULT 'SELF',
                status TEXT NOT NULL DEFAULT 'ACTIVE',
                priority INTEGER NOT NULL DEFAULT 5,
                steps TEXT NOT NULL DEFAULT '[]',
                progress TEXT NOT NULL DEFAULT '',
                next_check_at INTEGER NOT NULL DEFAULT 0,
                check_count INTEGER NOT NULL DEFAULT 0,
                last_action_at INTEGER NOT NULL DEFAULT 0,
                source_memory_id TEXT NOT NULL DEFAULT '',
                dedupe_key TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_agoal_status ON agent_goals(status, next_check_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS agent_actions(
                id TEXT PRIMARY KEY,
                goal_id TEXT NOT NULL DEFAULT '',
                kind TEXT NOT NULL,
                payload TEXT NOT NULL DEFAULT '{}',
                result TEXT NOT NULL DEFAULT '{}',
                status TEXT NOT NULL DEFAULT 'DONE',
                cost_ms INTEGER NOT NULL DEFAULT 0,
                tokens INTEGER NOT NULL DEFAULT 0,
                dedupe_key TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_aaction_time ON agent_actions(created_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS agent_state(
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS persona_diary(
                id TEXT PRIMARY KEY,
                day TEXT NOT NULL,
                owner TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL,
                stats TEXT NOT NULL DEFAULT '{}',
                created_at INTEGER NOT NULL,
                UNIQUE(day, owner)
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pdiary_day ON persona_diary(day)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS persona_traits(
                id TEXT PRIMARY KEY,
                owner TEXT NOT NULL DEFAULT '',
                key TEXT NOT NULL,
                value TEXT NOT NULL,
                confidence REAL NOT NULL DEFAULT 0.5,
                evidence_count INTEGER NOT NULL DEFAULT 1,
                updated_at INTEGER NOT NULL,
                UNIQUE(owner, key)
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ptrait_owner ON persona_traits(owner, updated_at)")
        val now = System.currentTimeMillis()
        db.execSQL("INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (7, $now, 'v7 p5.4 memory2 + p5.5 agent + p5.6 persona growth')")
        Log.i(TAG, "DB_MIGRATED v7")
    }

    /**
     * v6（P5.2）：家庭身份隔离与周期留言。
     * - memories/user_profiles 增加 owner（""=家庭共享/未归属，owner_male/owner_female=个人）；
     * - household_messages 增加 repeat_ms（周期投递间隔）。
     * 全部幂等加列，不删旧数据；历史记忆 owner="" 保留，按共享/未归属处理。
     */
    private fun migrateV5toV6(db: SQLiteDatabase) {
        addColumn(db, "memories", "owner TEXT NOT NULL DEFAULT ''")
        addColumn(db, "user_profiles", "owner TEXT NOT NULL DEFAULT ''")
        addColumn(db, "household_messages", "repeat_ms INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_owner ON memories(owner, status, updated_at)")
        val now = System.currentTimeMillis()
        db.execSQL("INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (6, $now, 'v6 p5.2 identity isolation + repeat')")
        Log.i(TAG, "DB_MIGRATED v6")
    }

    /** v5（P5.1）：household_messages 补 deleted_at（多设备同步/撤回预留），幂等加列。 */
    private fun migrateV4toV5(db: SQLiteDatabase) {
        addColumn(db, "household_messages", "deleted_at INTEGER")
        val now = System.currentTimeMillis()
        db.execSQL("INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (5, $now, 'v5 p5.1 household sync fields')")
        Log.i(TAG, "DB_MIGRATED v5")
    }

    /** v3（P4.6）：本地任务系统补充 task_type 字段（幂等加列，不删旧数据）。 */
    /**
     * v4（P5.0/5.1 家庭智能体）：说话人归属 + 加密声纹 + 家庭留言。
     * 幂等加列/建表，不删旧数据；历史消息 speaker 为空表示归属未知，允许后续设置。
     */
    private fun migrateV3toV4(db: SQLiteDatabase) {
        addColumn(db, "messages", "speaker TEXT")
        // 声纹库：embedding 为 AndroidKeyStore AES-GCM 加密后的密文 BLOB，绝不存明文向量，也不存录音
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS household_voiceprints(
                member_id TEXT PRIMARY KEY,
                segments INTEGER NOT NULL DEFAULT 0,
                data BLOB,
                updated_at INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS household_messages(
                id TEXT PRIMARY KEY,
                sender_id TEXT NOT NULL,
                recipient_id TEXT NOT NULL,
                content TEXT NOT NULL,
                privacy TEXT NOT NULL DEFAULT 'NORMAL',
                priority INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'PENDING',
                deliver_after INTEGER NOT NULL DEFAULT 0,
                window_start INTEGER NOT NULL DEFAULT 0,
                window_end INTEGER NOT NULL DEFAULT 0,
                expires_at INTEGER,
                related_id TEXT NOT NULL DEFAULT '',
                attempts INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                delivered_at INTEGER,
                acked_at INTEGER,
                device_id TEXT NOT NULL DEFAULT '',
                version INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_hmsg_recipient ON household_messages(recipient_id, status, updated_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_hmsg_sender ON household_messages(sender_id, status, updated_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS household_receipts(
                id TEXT PRIMARY KEY,
                message_id TEXT NOT NULL,
                event TEXT NOT NULL,
                detail TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_hreceipt_msg ON household_receipts(message_id, created_at)")
        val now = System.currentTimeMillis()
        db.execSQL("INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (4, $now, 'v4 p5.0 household speaker/messages')")
        Log.i(TAG, "DB_MIGRATED v4")
    }

    private fun migrateV2toV3(db: SQLiteDatabase) {
        addColumn(db, "tasks", "task_type TEXT NOT NULL DEFAULT 'REMINDER'")
        val now = System.currentTimeMillis()
        db.execSQL("INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (3, $now, 'v3 p4.6 local tasks')")
        Log.i(TAG, "DB_MIGRATED v3")
    }

    private fun createV1(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS sessions(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                started_at INTEGER NOT NULL,
                ended_at INTEGER,
                model TEXT NOT NULL,
                connect_ms INTEGER DEFAULT 0,
                turns INTEGER DEFAULT 0,
                uplink_ms INTEGER DEFAULT 0,
                downlink_ms INTEGER DEFAULT 0,
                tokens TEXT,
                usage_json TEXT,
                cost_status TEXT DEFAULT 'UNKNOWN',
                end_reason TEXT
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS messages(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id INTEGER NOT NULL,
                ts INTEGER NOT NULL,
                role TEXT NOT NULL,
                text TEXT NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, id)")
    }

    private fun migrateV1toV2(db: SQLiteDatabase, backup: Boolean) {
        if (backup) backupBeforeMigration()
        // 1) 旧表加同步/关联字段（幂等：已存在则跳过）
        addColumn(db, "sessions", "uuid TEXT")
        addColumn(db, "sessions", "conversation_id TEXT")
        addColumn(db, "sessions", "device_id TEXT")
        addColumn(db, "sessions", "updated_at INTEGER")
        addColumn(db, "sessions", "version INTEGER DEFAULT 1")
        addColumn(db, "sessions", "deleted_at INTEGER")
        addColumn(db, "sessions", "schema_version INTEGER DEFAULT 1")
        addColumn(db, "messages", "uuid TEXT")
        addColumn(db, "messages", "conversation_id TEXT")
        addColumn(db, "messages", "updated_at INTEGER")
        addColumn(db, "messages", "version INTEGER DEFAULT 1")
        addColumn(db, "messages", "deleted_at INTEGER")
        addColumn(db, "messages", "schema_version INTEGER DEFAULT 1")

        // 2) 为旧数据补 UUID（SQLite 内置 randomblob，逐行生成）
        db.execSQL("UPDATE sessions SET uuid = lower(hex(randomblob(16))) WHERE uuid IS NULL OR uuid = ''")
        db.execSQL("UPDATE messages SET uuid = lower(hex(randomblob(16))) WHERE uuid IS NULL OR uuid = ''")
        db.execSQL("UPDATE sessions SET updated_at = started_at WHERE updated_at IS NULL")
        db.execSQL("UPDATE messages SET updated_at = ts WHERE updated_at IS NULL")

        // 3) v2 新表
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS devices(
                id TEXT PRIMARY KEY,
                role TEXT NOT NULL,
                name TEXT NOT NULL,
                capabilities TEXT NOT NULL DEFAULT '{}',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS users(
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS households(
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS household_members(
                id TEXT PRIMARY KEY,
                household_id TEXT NOT NULL,
                user_id TEXT NOT NULL,
                member_role TEXT NOT NULL DEFAULT 'owner',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS assistant_profiles(
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL DEFAULT '朵朵',
                persona TEXT NOT NULL DEFAULT '',
                style_json TEXT NOT NULL DEFAULT '{}',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS conversations(
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL,
                assistant_id TEXT NOT NULL,
                household_id TEXT NOT NULL DEFAULT '',
                title TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'active',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memories(
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL,
                assistant_id TEXT NOT NULL,
                source_device_id TEXT NOT NULL DEFAULT '',
                type TEXT NOT NULL,
                content TEXT NOT NULL,
                keywords TEXT NOT NULL DEFAULT '',
                importance REAL NOT NULL DEFAULT 0.5,
                confidence REAL NOT NULL DEFAULT 1.0,
                confirmed INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                last_used_at INTEGER NOT NULL DEFAULT 0,
                expires_at INTEGER,
                status TEXT NOT NULL DEFAULT 'ACTIVE',
                visibility TEXT NOT NULL DEFAULT 'LOCAL_ONLY',
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_status ON memories(status, updated_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_sources(
                id TEXT PRIMARY KEY,
                memory_id TEXT NOT NULL,
                source_type TEXT NOT NULL,
                source_ref TEXT NOT NULL DEFAULT '',
                excerpt TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memory_sources_memory ON memory_sources(memory_id)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS user_profiles(
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL,
                key TEXT NOT NULL,
                value TEXT NOT NULL,
                confidence REAL NOT NULL DEFAULT 1.0,
                confirmed INTEGER NOT NULL DEFAULT 1,
                source_memory_id TEXT,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_profiles_user_key ON user_profiles(user_id, key)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS conversation_summaries(
                id TEXT PRIMARY KEY,
                conversation_id TEXT NOT NULL,
                summary TEXT NOT NULL,
                keywords TEXT NOT NULL DEFAULT '',
                covered_until_message_id INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_summaries_conv ON conversation_summaries(conversation_id, updated_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS events(
                id TEXT PRIMARY KEY,
                event_type TEXT NOT NULL,
                source_device_id TEXT NOT NULL DEFAULT '',
                target_device_id TEXT NOT NULL DEFAULT '',
                user_id TEXT NOT NULL DEFAULT '',
                assistant_id TEXT NOT NULL DEFAULT '',
                timestamp INTEGER NOT NULL,
                payload TEXT NOT NULL DEFAULT '{}',
                schema_version INTEGER NOT NULL DEFAULT 2,
                correlation_id TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_type_time ON events(event_type, timestamp)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS tasks(
                id TEXT PRIMARY KEY,
                user_id TEXT NOT NULL DEFAULT '',
                title TEXT NOT NULL,
                detail TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'open',
                due_at INTEGER,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS reminders(
                id TEXT PRIMARY KEY,
                task_id TEXT,
                message TEXT NOT NULL,
                trigger_at INTEGER NOT NULL,
                repeat_rule TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'pending',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                deleted_at INTEGER,
                schema_version INTEGER NOT NULL DEFAULT 2
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS tool_definitions(
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL UNIQUE,
                description TEXT NOT NULL,
                params_schema TEXT NOT NULL DEFAULT '{}',
                permission TEXT NOT NULL DEFAULT 'local',
                timeout_ms INTEGER NOT NULL DEFAULT 3000,
                confirm_policy TEXT NOT NULL DEFAULT 'none',
                enabled INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS usage_records(
                id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL DEFAULT '',
                conversation_id TEXT NOT NULL DEFAULT '',
                model TEXT NOT NULL DEFAULT '',
                input_tokens INTEGER NOT NULL DEFAULT 0,
                output_tokens INTEGER NOT NULL DEFAULT 0,
                total_tokens INTEGER NOT NULL DEFAULT 0,
                cost_status TEXT NOT NULL DEFAULT 'UNKNOWN',
                created_at INTEGER NOT NULL
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS sync_outbox(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                entity_type TEXT NOT NULL,
                entity_id TEXT NOT NULL,
                op TEXT NOT NULL,
                payload TEXT NOT NULL DEFAULT '{}',
                version INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL,
                synced_at INTEGER
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS schema_migrations(
                version INTEGER PRIMARY KEY,
                applied_at INTEGER NOT NULL,
                note TEXT NOT NULL DEFAULT ''
            )"""
        )
        val now = System.currentTimeMillis()
        db.execSQL("INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (1, $now, 'v1 phase2 chat')")
        db.execSQL("INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (2, $now, 'v2 phase3 memory/sync')")
        Log.i(TAG, "DB_MIGRATED v2 backup=$backup")
    }

    private fun addColumn(db: SQLiteDatabase, table: String, colDef: String) {
        try {
            db.execSQL("ALTER TABLE $table ADD COLUMN $colDef")
        } catch (e: Exception) {
            // 列已存在：迁移幂等
            Log.i(TAG, "DB_COLUMN_SKIP $table ${colDef.substringBefore(" ")}")
        }
    }

    /** 迁移前备份原始数据库文件，失败也不阻断迁移（记录日志）。 */
    private fun backupBeforeMigration() {
        try {
            val src = appCtx.getDatabasePath(DB_NAME)
            if (!src.exists()) return
            val dst = File(src.parentFile, "$DB_NAME.v1.bak")
            if (!dst.exists()) {
                src.copyTo(dst, overwrite = false)
                Log.i(TAG, "DB_BACKUP ${dst.name} bytes=${dst.length()}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "DB_BACKUP_FAIL ${e.javaClass.simpleName}")
        }
    }

    companion object {
        const val TAG = "DeskPetVoice"
        const val DB_NAME = "deskpet_chat.db"
        const val DB_VERSION = 7

        @Volatile private var instance: DeskPetDb? = null

        fun get(ctx: Context): DeskPetDb =
            instance ?: synchronized(this) {
                instance ?: DeskPetDb(ctx).also { instance = it }
            }
    }
}
