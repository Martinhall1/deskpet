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
class DeskPetDb private constructor(ctx: Context, dbName: String = DB_NAME) :
    SQLiteOpenHelper(ctx.applicationContext, dbName, null, DB_VERSION) {

    private val appCtx: Context = ctx.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        createV1(db)
        migrateV1toV2(db, backup = false)
        migrateV2toV3(db)
        migrateV3toV4(db)
        migrateV4toV5(db)
        migrateV5toV6(db)
        migrateV6toV7(db)
        migrateV7toV8(db)
        migrateV8toV9(db)
        migrateV9toV10(db)
        migrateV10toV11(db)
        migrateV11toV12(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Log.i(TAG, "DB_UPGRADE old=$oldVersion new=$newVersion")
        if (oldVersion < 2) migrateV1toV2(db, backup = true)
        if (oldVersion < 3) migrateV2toV3(db)
        if (oldVersion < 4) migrateV3toV4(db)
        if (oldVersion < 5) migrateV4toV5(db)
        if (oldVersion < 6) migrateV5toV6(db)
        if (oldVersion < 7) migrateV6toV7(db)
        if (oldVersion < 8) migrateV7toV8(db)
        if (oldVersion < 9) migrateV8toV9(db)
        if (oldVersion < 10) migrateV9toV10(db)
        if (oldVersion < 11) migrateV10toV11(db)
        if (oldVersion < 12) migrateV11toV12(db)
    }

    /**
     * v12（Phase 9.6）：messages 增加 data_class（real/mock/debug/audio_inject/...）。
     * 自主智能体/日记/反思按数据类别过滤测试消息（9.5.1 查明：audio_test 消息仍入聊天库并污染反思），
     * 不能只检查当前会话的 testSession 标志；历史行默认 real，不做大范围清理。
     */
    private fun migrateV11toV12(db: SQLiteDatabase) {
        addColumn(db, "messages", "data_class TEXT NOT NULL DEFAULT 'real'")
    }

    /**
     * v11（Phase 6.5.1）：实体合并/回滚一致性。
     * - memory_entity_merges 记录被迁移的推论 id 与合并时新增的别名 id，回滚时一并还原，避免部分成功/残留别名。
     */
    private fun migrateV10toV11(db: SQLiteDatabase) {
        addColumn(db, "memory_entity_merges", "moved_inference_ids TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_entity_merges", "added_alias_ids TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_entity_merges", "moved_memory_refs TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_entity_merges", "moved_relation_refs TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_entity_merges", "moved_inference_refs TEXT NOT NULL DEFAULT ''")
    }

    /**
     * v10（Phase 6.4）：通用实体/关系模型 + 时间状态演变 + 证据与推论。
     * - memories 增加 subject_ref/predicate/object_ref/evidence_type/valid_from/valid_until/supersedes_id/superseded_by；
     * - memory_sources 增加 evidence_type/speaker；memory_decisions 增加 evidence_type；
     * - memory_candidates 增加 evidence_type/subject_ref；memory_events 增加 owner_pending/related_event_id/source_msg_id/evidence_type；
     * - 新表：memory_entities / memory_entity_aliases / memory_relations / memory_inferences /
     *   memory_versions（历史版本） / memory_entity_merges（错误合并恢复）。
     * 全部幂等加列/建表，不删旧数据；历史记忆 subject_ref 默认 SELF、evidence_type 默认 USER_STATED。
     */
    private fun migrateV9toV10(db: SQLiteDatabase) {
        addColumn(db, "memories", "subject_ref TEXT NOT NULL DEFAULT 'SELF'")
        addColumn(db, "memories", "predicate TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memories", "object_ref TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memories", "evidence_type TEXT NOT NULL DEFAULT 'USER_STATED'")
        addColumn(db, "memories", "valid_from INTEGER NOT NULL DEFAULT 0")
        addColumn(db, "memories", "valid_until INTEGER NOT NULL DEFAULT 0")
        addColumn(db, "memories", "supersedes_id TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memories", "superseded_by TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_sources", "evidence_type TEXT NOT NULL DEFAULT 'USER_STATED'")
        addColumn(db, "memory_sources", "speaker TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_decisions", "evidence_type TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_candidates", "evidence_type TEXT NOT NULL DEFAULT 'UNCONFIRMED'")
        addColumn(db, "memory_candidates", "subject_ref TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_events", "owner_pending INTEGER NOT NULL DEFAULT 0")
        addColumn(db, "memory_events", "related_event_id TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_events", "source_msg_id TEXT NOT NULL DEFAULT ''")
        addColumn(db, "memory_events", "evidence_type TEXT NOT NULL DEFAULT 'USER_STATED'")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_subject ON memories(subject_ref, status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_memories_pred ON memories(subject_ref, predicate, status)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_entities(
                id TEXT PRIMARY KEY,
                owner TEXT NOT NULL DEFAULT '',
                owner_pending INTEGER NOT NULL DEFAULT 0,
                kind TEXT NOT NULL DEFAULT 'PERSON',
                name TEXT NOT NULL,
                canonical_name TEXT NOT NULL DEFAULT '',
                attributes TEXT NOT NULL DEFAULT '{}',
                status TEXT NOT NULL DEFAULT 'ACTIVE',
                merged_into TEXT NOT NULL DEFAULT '',
                source_msg_id TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ment_owner ON memory_entities(owner, status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ment_name ON memory_entities(name)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_entity_aliases(
                id TEXT PRIMARY KEY,
                entity_id TEXT NOT NULL,
                owner TEXT NOT NULL DEFAULT '',
                alias TEXT NOT NULL,
                alias_type TEXT NOT NULL DEFAULT 'NAME',
                status TEXT NOT NULL DEFAULT 'ACTIVE',
                valid_from INTEGER NOT NULL DEFAULT 0,
                valid_until INTEGER NOT NULL DEFAULT 0,
                source_msg_id TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_malias_entity ON memory_entity_aliases(entity_id, status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_malias_alias ON memory_entity_aliases(alias)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_relations(
                id TEXT PRIMARY KEY,
                owner TEXT NOT NULL DEFAULT '',
                owner_pending INTEGER NOT NULL DEFAULT 0,
                from_entity TEXT NOT NULL,
                relation TEXT NOT NULL,
                to_entity TEXT NOT NULL,
                label TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'ACTIVE',
                valid_from INTEGER NOT NULL DEFAULT 0,
                valid_until INTEGER NOT NULL DEFAULT 0,
                source_msg_id TEXT NOT NULL DEFAULT '',
                evidence_type TEXT NOT NULL DEFAULT 'USER_STATED',
                confidence REAL NOT NULL DEFAULT 0.8,
                memory_id TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                version INTEGER NOT NULL DEFAULT 1
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mrel_from ON memory_relations(from_entity, status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mrel_to ON memory_relations(to_entity, status)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_inferences(
                id TEXT PRIMARY KEY,
                owner TEXT NOT NULL DEFAULT '',
                owner_pending INTEGER NOT NULL DEFAULT 0,
                subject_ref TEXT NOT NULL DEFAULT '',
                predicate TEXT NOT NULL DEFAULT '',
                object_ref TEXT NOT NULL DEFAULT '',
                inference TEXT NOT NULL,
                basis_ids TEXT NOT NULL DEFAULT '',
                confidence REAL NOT NULL DEFAULT 0.5,
                status TEXT NOT NULL DEFAULT 'UNCONFIRMED',
                source_msg_id TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_minf_owner ON memory_inferences(owner, status)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_versions(
                id TEXT PRIMARY KEY,
                memory_id TEXT NOT NULL,
                version INTEGER NOT NULL DEFAULT 1,
                op TEXT NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                subject_ref TEXT NOT NULL DEFAULT '',
                predicate TEXT NOT NULL DEFAULT '',
                object_ref TEXT NOT NULL DEFAULT '',
                valid_from INTEGER NOT NULL DEFAULT 0,
                valid_until INTEGER NOT NULL DEFAULT 0,
                evidence_type TEXT NOT NULL DEFAULT '',
                source_msg_id TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mver_memory ON memory_versions(memory_id, created_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_entity_merges(
                id TEXT PRIMARY KEY,
                owner TEXT NOT NULL DEFAULT '',
                from_entity TEXT NOT NULL,
                to_entity TEXT NOT NULL,
                moved_memory_ids TEXT NOT NULL DEFAULT '',
                moved_alias_ids TEXT NOT NULL DEFAULT '',
                moved_relation_ids TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                reverted_at INTEGER NOT NULL DEFAULT 0
            )"""
        )
        val now = System.currentTimeMillis()
        db.execSQL(
            "INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (10, $now, 'v10 generic entity/relation/temporal/evidence model')"
        )
        Log.i(TAG, "DB_MIGRATED v10")
    }

    /**
     * v9（Phase 6.2）：统一记忆决策生命周期。
     * - memory_turn_state：每条用户消息的处理状态（排队/本地推理/候选待校验/已写入/跳过/失败重试），
     *   应用重启后可继续未完成状态；
     * - memory_candidates：本地 0.6B 抽取的候选记忆（待云端/程序校验，不直接污染长期记忆）；
     * - memory_decisions：决策审计（只存正文哈希与长度，不落真实记忆正文）。
     * 只新建表，不删旧数据。
     */
    private fun migrateV8toV9(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_turn_state(
                message_id TEXT PRIMARY KEY,
                session_id INTEGER NOT NULL DEFAULT -1,
                turn_id INTEGER NOT NULL DEFAULT -1,
                owner TEXT NOT NULL DEFAULT '',
                state TEXT NOT NULL DEFAULT 'QUEUED',
                candidate_count INTEGER NOT NULL DEFAULT 0,
                attempts INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                local_latency_ms INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mts_state ON memory_turn_state(state, updated_at)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_candidates(
                id TEXT PRIMARY KEY,
                message_id TEXT NOT NULL,
                owner TEXT NOT NULL DEFAULT '',
                action TEXT NOT NULL DEFAULT 'ADD',
                category TEXT NOT NULL DEFAULT 'FACT',
                subject TEXT NOT NULL DEFAULT 'SELF',
                key TEXT NOT NULL DEFAULT '',
                value TEXT NOT NULL,
                importance REAL NOT NULL DEFAULT 0.5,
                confidence REAL NOT NULL DEFAULT 0.5,
                status TEXT NOT NULL DEFAULT 'CANDIDATE',
                origin TEXT NOT NULL DEFAULT 'local',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mcand_msg ON memory_candidates(message_id, status)")
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS memory_decisions(
                id TEXT PRIMARY KEY,
                message_id TEXT NOT NULL DEFAULT '',
                owner TEXT NOT NULL DEFAULT '',
                action TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT '',
                subject TEXT NOT NULL DEFAULT '',
                key TEXT NOT NULL DEFAULT '',
                value_hash TEXT NOT NULL DEFAULT '',
                value_len INTEGER NOT NULL DEFAULT 0,
                origin TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT '',
                latency_ms INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mdec_msg ON memory_decisions(message_id, created_at)")
        val now = System.currentTimeMillis()
        db.execSQL(
            "INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (9, $now, 'v9 unified memory decision lifecycle')"
        )
        Log.i(TAG, "DB_MIGRATED v9")
    }

    /**
     * v8（P5.7.1）：家庭友好记忆归属。
     * - memories.owner_pending / user_profiles.owner_pending：身份暂未确认（声纹未注册/识别迟到）时
     *   先暂存事实，标记为待归属；身份确认后按来源（消息 uuid）自动归属到对应成员，不丢信息。
     * 只加列，不删数据。
     */
    private fun migrateV7toV8(db: SQLiteDatabase) {
        addColumn(db, "memories", "owner_pending INTEGER NOT NULL DEFAULT 0")
        addColumn(db, "user_profiles", "owner_pending INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msrc_ref ON memory_sources(source_ref)")
        val now = System.currentTimeMillis()
        db.execSQL(
            "INSERT OR IGNORE INTO schema_migrations(version, applied_at, note) VALUES (8, $now, 'v8 pending owner attribution for family-friendly memory')"
        )
        Log.i(TAG, "DB_MIGRATED v8")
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
        const val DB_VERSION = 12

        const val SANDBOX_NAME = "deskpet_mem6_sandbox.db"
        const val PREFS_SANDBOX = "deskpet_mem6"

        @Volatile private var instance: DeskPetDb? = null

        private fun sandboxOn(ctx: Context): Boolean = try {
            ctx.applicationContext.getSharedPreferences(PREFS_SANDBOX, Context.MODE_PRIVATE)
                .getBoolean("sandbox", false)
        } catch (_: Exception) {
            false
        }

        private fun dbNameFor(ctx: Context): String = if (sandboxOn(ctx)) SANDBOX_NAME else DB_NAME

        fun get(ctx: Context): DeskPetDb =
            instance ?: synchronized(this) {
                instance ?: DeskPetDb(ctx, dbNameFor(ctx)).also { instance = it }
            }

        /**
         * 仅供自动化验收（Phase 6）：切换到隔离沙盒数据库，不读写真实记忆数据。
         * 选项持久化在 SharedPreferences，应用重启后仍指向沙盒；off 后切回真实数据库。
         */
        fun setSandbox(ctx: Context, on: Boolean): Boolean {
            val app = ctx.applicationContext
            app.getSharedPreferences(PREFS_SANDBOX, Context.MODE_PRIVATE).edit()
                .putBoolean("sandbox", on).apply()
            resetForTest()
            return try {
                get(app).writableDatabase
                true
            } catch (_: Exception) {
                false
            }
        }

        fun isSandbox(ctx: Context): Boolean = sandboxOn(ctx)

        /** 仅沙盒模式：清空沙盒记忆相关表（不影响真实数据库）。 */
        fun clearSandbox(ctx: Context): Boolean {
            if (!sandboxOn(ctx)) return false
            return try {
                val d = get(ctx).writableDatabase
                for (t in listOf("memories", "memory_sources", "user_profiles", "memory_vectors", "memory_tombstones",
                    "memory_events", "memory_event_links", "memory_turn_state", "memory_candidates", "memory_decisions",
                    "memory_entities", "memory_entity_aliases", "memory_relations", "memory_inferences",
                    "memory_versions", "memory_entity_merges",
                    "household_messages", "household_receipts", "messages", "sessions", "usage_records", "memory_changes")) {
                    try {
                        d.delete(t, null, null)
                    } catch (_: Exception) {
                    }
                }
                // 沙盒会话 id 从 90000 起单调递增：避免与真实 VoiceSession/CaptureStore 的 s<id> 撞号，
                // 否则采集证据会混入历史真实会话（Phase 9.8.1 跨会话验收隔离）。
                try {
                    val n = d.update("sqlite_sequence", ContentValues().apply {
                        put("seq", 90000)
                    }, "name='sessions' AND seq<90000", null)
                    if (n == 0) {
                        d.execSQL("INSERT INTO sqlite_sequence(name,seq) SELECT 'sessions',90000 " +
                            "WHERE NOT EXISTS(SELECT 1 FROM sqlite_sequence WHERE name='sessions')")
                    }
                } catch (_: Exception) {
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        /** 仅供隔离场景自动化测试：关闭并丢弃当前实例，使下一次 get(ctx) 指向测试数据库。 */
        internal fun resetForTest() {
            synchronized(this) {
                try {
                    instance?.close()
                } catch (_: Exception) {
                }
                instance = null
            }
        }
    }
}
