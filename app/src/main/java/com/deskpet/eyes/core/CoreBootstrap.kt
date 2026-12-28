package com.deskpet.eyes.core

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.conversation.ConversationManager
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.device.DeviceIdentity
import com.deskpet.eyes.core.domain.DEFAULT_ASSISTANT_ID
import com.deskpet.eyes.core.domain.DEFAULT_HOUSEHOLD_ID
import com.deskpet.eyes.core.domain.DEFAULT_USER_ID
import com.deskpet.eyes.core.domain.ToolDefinition
import com.deskpet.eyes.core.event.EventBus
import com.deskpet.eyes.core.selftest.CoreSelfTest

/**
 * APP 启动时的一次性初始化：设备注册、默认实体、工具定义、事件总线绑定。
 * 幂等，可重复调用。
 */
object CoreBootstrap {

    private const val TAG = "DeskPetVoice"

    @Volatile var initialized = false
        private set

    fun init(ctx: Context) {
        val appCtx = ctx.applicationContext
        try {
            val db = DeskPetDb.get(appCtx).writableDatabase
            val now = System.currentTimeMillis()
            db.execSQL(
                "INSERT OR IGNORE INTO users(id,name,created_at,updated_at,version,schema_version) VALUES (?,?,?,?,1,2)",
                arrayOf(DEFAULT_USER_ID, "", now, now),
            )
            db.execSQL(
                "INSERT OR IGNORE INTO households(id,name,created_at,updated_at,version,schema_version) VALUES (?,?,?,?,1,2)",
                arrayOf(DEFAULT_HOUSEHOLD_ID, "我的家", now, now),
            )
            db.execSQL(
                "INSERT OR IGNORE INTO household_members(id,household_id,user_id,member_role,created_at,updated_at,version,schema_version) VALUES (?,?,?,?,?,?,1,2)",
                arrayOf("hm-$DEFAULT_HOUSEHOLD_ID-$DEFAULT_USER_ID", DEFAULT_HOUSEHOLD_ID, DEFAULT_USER_ID, "owner", now, now),
            )
            db.execSQL(
                "INSERT OR IGNORE INTO assistant_profiles(id,name,persona,style_json,created_at,updated_at,version,schema_version) VALUES (?,?,?,?,?,?,1,2)",
                arrayOf(DEFAULT_ASSISTANT_ID, "朵朵", "", "{}", now, now),
            )
            val device = DeviceIdentity.ensureRegistered(appCtx)
            // Phase 7.0 运行统计（独立统计库，无需 ADB 持续记录）
            com.deskpet.eyes.core.metrics.RuntimeStats.init(appCtx)
            com.deskpet.eyes.core.metrics.LatencyRegistry.init(appCtx)
            // Phase 9.8.1：记忆整理常驻轻量调度（10 分钟一查，有积压才整理）
            com.deskpet.eyes.core.memory.MemoryConsolidator.ensureScheduler(appCtx)
            // P5.4/P5.5 可注入时钟（只影响智能体/反思/日记等后台逻辑）
            com.deskpet.eyes.core.dev.DevClock.init(appCtx)
            ConversationManager(appCtx).currentId()
            // P4.9 异步任务中心（后台慢任务 + 结果投递队列）
            com.deskpet.eyes.core.tasks.AsyncTaskCenter.init(appCtx)
            // 小爱接入：交互采集 + 局域网 OpenAI 兼容服务（按配置自启动，App 重启后恢复）
            try {
                com.deskpet.eyes.core.capture.CaptureStore.init(appCtx)
                val lan = com.deskpet.eyes.core.chat.TerminalRegistry.get(appCtx)
                if (lan.enabled()) com.deskpet.eyes.core.chat.LocalOpenAiServer.get(appCtx).applyConfig()
            } catch (e: Exception) {
                Log.w(TAG, "LAN_INIT_FAIL ${e.javaClass.simpleName}")
            }
            registerTools(appCtx)
            EventBus.sourceDeviceId = device.id
            EventBus.persistSink = { e -> SqliteRepositories.get(appCtx).events.append(e) }
            if (!initialized) {
                initialized = true
                EventBus.emit(EventBus.Types.DEVICE_ONLINE, org.json.JSONObject().put("role", device.role.wire).put("name", device.name))
                Log.i(TAG, "CORE_INIT device=${device.id} role=${device.role.wire}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "CORE_INIT_FAIL ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun registerTools(ctx: Context) {
        val repos = SqliteRepositories.get(ctx)
        for (t in TOOLS) repos.tools.upsert(t)
    }

    /** 工具注册表：enabled=true 为已实现本地工具，其余为未来 NAS / 多设备预留。 */
    val TOOLS: List<ToolDefinition> = listOf(
        ToolDefinition(name = "set_emotion", description = "设置表情与强度", paramsSchema = """{"emotion":"string","intensity":"0..1","duration_ms":"int"}""", permission = "local", confirmPolicy = "none"),
        ToolDefinition(name = "look_at", description = "视线看向归一化坐标", paramsSchema = """{"x":"-1..1","y":"-1..1"}""", permission = "local", confirmPolicy = "none"),
        ToolDefinition(name = "play_action", description = "播放一次角色动作", paramsSchema = """{"action":"string","duration_ms":"int"}""", permission = "local", confirmPolicy = "none"),
        ToolDefinition(name = "remember", description = "保存用户明确要求记住的信息", paramsSchema = """{"content":"string","type":"string"}""", permission = "local", confirmPolicy = "implicit"),
        ToolDefinition(name = "recall", description = "检索长期记忆", paramsSchema = """{"query":"string","limit":"int"}""", permission = "local", confirmPolicy = "none"),
        ToolDefinition(name = "memory.search", description = "搜索长期记忆", paramsSchema = """{"query":"string"}""", permission = "local", confirmPolicy = "none"),
        ToolDefinition(name = "memory.save", description = "写入长期记忆", paramsSchema = """{"content":"string"}""", permission = "local", confirmPolicy = "implicit"),
        ToolDefinition(name = "memory.forget", description = "遗忘指定记忆", paramsSchema = """{"query":"string"}""", permission = "local", confirmPolicy = "confirm"),
        ToolDefinition(name = "reminder.create", description = "创建提醒", paramsSchema = """{"message":"string","trigger_at":"utc_ms"}""", permission = "local", confirmPolicy = "confirm", enabled = false),
        ToolDefinition(name = "reminder.cancel", description = "取消提醒", paramsSchema = """{"id":"string"}""", permission = "local", confirmPolicy = "none", enabled = false),
        ToolDefinition(name = "reminder.list", description = "列出提醒", paramsSchema = "{}", permission = "local", confirmPolicy = "none", enabled = false),
        ToolDefinition(name = "task.create", description = "创建待办", paramsSchema = """{"title":"string"}""", permission = "local", confirmPolicy = "confirm", enabled = false),
        ToolDefinition(name = "task.complete", description = "完成待办", paramsSchema = """{"id":"string"}""", permission = "local", confirmPolicy = "none", enabled = false),
        ToolDefinition(name = "task.list", description = "列出待办", paramsSchema = "{}", permission = "local", confirmPolicy = "none", enabled = false),
        ToolDefinition(name = "device.list", description = "列出家庭设备", paramsSchema = "{}", permission = "local", confirmPolicy = "none"),
        ToolDefinition(name = "device.expression", description = "让指定设备显示表情", paramsSchema = """{"device_id":"string","emotion":"string"}""", permission = "household", confirmPolicy = "none", enabled = false),
        ToolDefinition(name = "device.speak", description = "指定设备播报", paramsSchema = """{"device_id":"string","text":"string"}""", permission = "household", confirmPolicy = "confirm", enabled = false),
        ToolDefinition(name = "home.control", description = "控制智能家居", paramsSchema = """{"device":"string","action":"string"}""", permission = "household", confirmPolicy = "confirm", enabled = false),
        ToolDefinition(name = "calendar.query", description = "查询日程", paramsSchema = """{"from":"utc_ms","to":"utc_ms"}""", permission = "nas", confirmPolicy = "none", enabled = false),
        ToolDefinition(name = "calendar.create", description = "创建日程", paramsSchema = """{"title":"string","start":"utc_ms"}""", permission = "nas", confirmPolicy = "confirm", enabled = false),
        ToolDefinition(name = "nas.file_search", description = "搜索 NAS 文件", paramsSchema = """{"query":"string"}""", permission = "nas", confirmPolicy = "none", enabled = false),
        ToolDefinition(name = "computer.task_status", description = "查询电脑任务状态", paramsSchema = """{"task_id":"string"}""", permission = "nas", confirmPolicy = "none", enabled = false),
        ToolDefinition(name = "robot.control", description = "控制实体机器人", paramsSchema = """{"action":"string"}""", permission = "robot", confirmPolicy = "confirm", enabled = false),
    )

    fun selfTest(ctx: Context): String = CoreSelfTest.run(ctx)
}
