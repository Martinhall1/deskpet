package com.deskpet.eyes.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.SettingsActivity
import com.deskpet.eyes.UsageActivity
import com.deskpet.eyes.voice.ChatStore

/**
 * Debug 专用控制入口：adb 广播一条命令，实时改变眼睛形态 / 表情 / 行为 / 语音会话，
 * 无需重新编译安装。
 *
 * 用法（电脑端由 tools/eyes.py 封装）：
 *   adb shell am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd "emotion happy 0.8 3000"
 *   adb shell am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd "voice mock"
 * 结果写入 logcat（tag: DeskPetDebug，前缀 DBG）。
 */
class DebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")?.trim()
        if (cmd.isNullOrBlank()) return
        // 可能联网/耗时的调试命令放到后台线程执行，避免主线程 NetworkOnMainThreadException
        val slow = cmd.startsWith("tool ") || cmd == "loc get" || cmd == "loc refresh" ||
            cmd.startsWith("info search") || cmd == "perf" || cmd == "mem consolidate" ||
            // Phase 9.8：历史补处理联网调用云端模型，必须后台线程（主线程会 NetworkOnMainThreadException）
            cmd.startsWith("mem consolidate backfill") ||
            // Phase 6.4：沙盒指令/模型指令可能访问本地模型或云端 API，必须在后台线程执行
            cmd.startsWith("mem sandbox") || cmd.startsWith("mem model ") || cmd.startsWith("mem decide ") ||
            cmd.startsWith("mem extract ") || cmd.startsWith("llm ") ||
            cmd.startsWith("mem search2") ||
            cmd.startsWith("async search") || cmd == "proactive eval" ||
            cmd.startsWith("decodebench") ||
            // P5.0 声纹提取/识别（模型加载+推理，最重约几百 ms）
            cmd.startsWith("speaker feed") || cmd.startsWith("speaker enroll") || cmd.startsWith("speaker record") ||
            cmd.startsWith("speaker probe") || cmd.startsWith("speaker replay") ||
            cmd.startsWith("household feed") || cmd.startsWith("household enroll") ||
            cmd.startsWith("household checkdue") ||
            // P5.3~5.6 会调用真实模型/本地模型的命令
            cmd == "agent tick" || cmd == "agent think" || cmd == "agent reflect" ||
            cmd.startsWith("diary gen") || cmd.startsWith("mem2 index") || cmd.startsWith("llm chat") ||
            cmd.startsWith("eval7") || cmd.startsWith("llm probe") ||
            // 小爱接入：真实模型调用 / 小爱播报请求
            cmd.startsWith("terminal chat") || cmd.startsWith("xiaomi say") || cmd.startsWith("p8 llm") ||
            // Phase 9.4：本地 WAV → 云端 ASR 真实转录（联网计费）
            cmd.startsWith("voice asr ") ||
            // Phase 9.4 修复：文件喂入命令会停/启桌面监听并做整段离线检测，必须后台执行，
            // 主线程执行会卡死广播通道（实测 voice state 亦超时）
            cmd.startsWith("voice desktop feed ") || cmd.startsWith("voice kws feed ") ||
            cmd.startsWith("voice desktop sim ") ||
            // Phase 9.6：整段离线 KWS 检测（10~30s 素材）耗时较长，放后台线程避免主线程 ANR
            cmd.startsWith("wake kws ") || cmd.startsWith("wake kwsraw ") || cmd.startsWith("wake kwstrace ") ||
            cmd.startsWith("playback close detect ") || cmd.startsWith("playback close feed ")
        if (slow) {
            Thread({
                // Phase 9.4：慢命令串行化——并发执行会共享/竞争唤醒引擎与桌面监听状态导致死锁；
                // 锁只约束慢命令队列，普通命令仍在主线程即时响应（voice state 不被阻塞）
                synchronized(SLOW_LOCK) {
                    val result = dispatch(context, cmd)
                    finish(context, cmd, result)
                }
            }, "deskpet-debug").apply { isDaemon = true; start() }
            return
        }
        val result = dispatch(context, cmd)
        finish(context, cmd, result)
    }

    private fun finish(context: Context, cmd: String, result: String) {
        // 命令可能把动画从停帧状态唤醒
        try {
            if (EngineHolder.visualMode != "d") EngineHolder.view?.ensureRunning()
        } catch (_: Exception) {
        }
        Log.i(TAG, "DBG $result")
        // 结果同时落盘：外部目录（默认）+ 内部目录（外部写入失败时自动化脚本用 run-as 读取）
        val payload = org.json.JSONObject()
            .put("cmd", cmd)
            .put("ts", System.currentTimeMillis())
            .put("result", result)
            .toString()
        try {
            java.io.File(context.filesDir, "last_result.json").writeText(payload)
        } catch (_: Exception) {
        }
        try {
            val dir = context.getExternalFilesDir(null)
            if (dir != null) {
                java.io.File(dir, "last_result.json").writeText(payload)
            }
        } catch (_: Exception) {
        }
    }

    private fun dispatch(context: Context, cmd: String): String {
        val engine = EngineHolder.engine
        val voice = EngineHolder.voice
        return when {
            cmd == "settings" -> {
                context.startActivity(
                    Intent(context, SettingsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                """{"ok":true,"opened":"settings"}"""
            }

            // Phase 8：上下文/记忆诊断（只看摘要与命中，不落盘）
            cmd == "p8" || cmd.startsWith("p8 ") -> p8Result(context, cmd)

            // 小爱接入：局域网 OpenAI 接口 / 终端对话 / 小爱主动播报
            cmd == "lan" || cmd.startsWith("lan ") -> lanResult(context, cmd)
            cmd.startsWith("terminal ") -> terminalResult(context, cmd)
            cmd.startsWith("xiaomi ") -> xiaomiResult(context, cmd)

            cmd == "usage" -> com.deskpet.eyes.voice.ChatStore(context).usageSummaryJson()

            // Phase 7 调试数据清理：按文本片段删除指定聊天记录（仅 Debug 构建，用于清理测试注入音频产生的记录）
            cmd.startsWith("msg del ") -> {
                val pat = cmd.removePrefix("msg del ").trim()
                if (pat.length < 4) """{"ok":false,"error":"pattern_too_short"}"""
                else try {
                    val n = com.deskpet.eyes.core.data.DeskPetDb.get(context).writableDatabase
                        .delete("messages", "text LIKE ?", arrayOf("%$pat%"))
                    """{"ok":true,"deleted":$n}"""
                } catch (e: Exception) {
                    """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
                }
            }

            // Phase 7.0 运行统计：stats / stats export / stats 1h|24h|7d / stats reset [...] / stats open
            cmd == "stats" || cmd.startsWith("stats ") -> statsResult(context, cmd)

            // Phase 7.10 交互数据采集调试：capture state|on|off|export [n]|mark <label> [note]|markexported <ids>|prune|retention <d>|maxgb <g>|snapshot <hash>
            cmd == "capture" || cmd.startsWith("capture ") -> captureResult(context, cmd)

            // Phase 7.12 对话智力评测：eval7 run <A|B|D|E> [model] [limit]
            cmd.startsWith("eval7") -> eval7Result(context, cmd)

            // Phase 7.8 偏好设置调试：prefs list | prefs set <key> <value> [scope] | prefs reset <key> [scope] | prefs clear_chats | prefs clear_pause
            cmd == "prefs" || cmd.startsWith("prefs ") -> prefsResult(context, cmd)

            // Phase 5.DEV：运行时参数中心（白名单、范围校验、导入导出），无需重装即可调参
            cmd == "devconfig" || cmd.startsWith("devconfig ") ->
                com.deskpet.eyes.core.dev.DevConfig.handle(context, cmd.removePrefix("devconfig").trim())

            cmd == "db" -> """{"ok":true,"last":${ChatStore(context).lastSessionJson()}}"""

            cmd == "db list" -> """{"ok":true,"sessions":${ChatStore(context).recentSessionsJson(5)}}"""

            // Phase 3 架构自检：迁移 / Repository / 墓碑 / 事件去重 / 同步契约
            cmd == "selftest" -> com.deskpet.eyes.core.CoreBootstrap.selfTest(context)

            cmd == "events" -> """{"ok":true,"events":${com.deskpet.eyes.core.event.EventBus.recentJson(20)}}"""

            cmd == "device" -> {
                val info = com.deskpet.eyes.core.device.DeviceIdentity.ensureRegistered(context)
                """{"ok":true,"device":{"id":"${info.id}","role":"${info.role.wire}","name":${org.json.JSONObject.quote(info.name)},"capabilities":${info.capabilitiesJson}}}"""
            }

            cmd == "conv new" -> {
                val c = com.deskpet.eyes.core.conversation.ConversationManager(context).newConversation()
                """{"ok":true,"conversation":"${c.id}"}"""
            }

            cmd == "conv" -> {
                val cm = com.deskpet.eyes.core.conversation.ConversationManager(context)
                """{"ok":true,"current":"${cm.currentId()}","count":${cm.listRecent(50).size}}"""
            }

            // ---- Phase 3 记忆 / 画像 / 导出调试入口 ----
            cmd.startsWith("mem ") || cmd == "mem" -> memoryResult(context, cmd)

            cmd.startsWith("loc") -> locationResult(context, cmd)

            cmd.startsWith("task") -> taskResult(context, cmd)

            cmd.startsWith("info") -> infoResult(context, cmd)

            cmd == "perf" -> perfResult(context)

            cmd.startsWith("decodebench") -> decodeBenchResult(context, cmd)

            cmd.startsWith("wake ") || cmd.startsWith("playback close ") -> wakeResult(context, cmd, voice)

            cmd.startsWith("camera ") -> presenceResult(context, cmd)

            cmd.startsWith("presence") -> presenceResult(context, cmd)

            cmd.startsWith("power") -> powerResult(context, cmd)

            cmd == "memui" -> {
                context.startActivity(
                    android.content.Intent(context, com.deskpet.eyes.MemoryActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                """{"ok":true}"""
            }

            // 本地测试音：声学回环自测拾音电平时用（放一声，看 MIC_PEAK 是否跳动）
            cmd == "tone" -> """{"ok":${com.deskpet.eyes.voice.TonePlayer.play()}}"""

            cmd == "usage" -> {
                context.startActivity(
                    Intent(context, UsageActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                """{"ok":true,"opened":"usage"}"""
            }

            cmd.startsWith("audio duplex") -> duplexResult(context, cmd)

            // P4.7 ~ P4.10
            cmd.startsWith("persona") -> personaResult(context, cmd)
            cmd.startsWith("proactive") -> proactiveResult(context, cmd)
            cmd.startsWith("async") -> asyncResult(context, cmd)

            // P4.11 打断 / 延迟统计
            cmd.startsWith("interrupt") -> interruptResult(context, cmd, voice)
            cmd.startsWith("latency") -> latencyResult(context, cmd)

            cmd.startsWith("server") -> serverResult(context, cmd)

            // P5.0/5.1 家庭声纹与留言（慢命令在 slow list 中单列）
            cmd.startsWith("speaker ") || cmd.startsWith("household ") ->
                householdResult(context, cmd, voice)

            // P5.3 ~ P5.6 统一模型网关 / 记忆2.0 / 自主智能体 / 人格与日记 / 可注入时钟
            cmd == "llm" || cmd.startsWith("llm ") -> llmResult(context, cmd)
            cmd == "agent" || cmd.startsWith("agent ") -> agentResult(context, cmd)
            cmd == "mem2" || cmd.startsWith("mem2 ") -> mem2Result(context, cmd)
            cmd == "event" || cmd.startsWith("event ") -> eventResult(context, cmd)
            cmd == "diary" || cmd.startsWith("diary ") -> diaryResult(context, cmd)
            cmd == "clock" || cmd.startsWith("clock ") -> clockResult(context, cmd)

            cmd.startsWith("voice ") || cmd == "voice" ||
                cmd.startsWith("tool ") || cmd.startsWith("audio ") -> voiceResult(context, cmd, voice)

            engine == null -> """{"ok":false,"error":"engine_not_ready"}"""

            else -> DebugCommands.handle(engine, cmd)
        }
    }

    /** P4 服务器接入调试命令：adb 广播即可配对、查看状态、转发工具、触发/停止本地闹钟。 */
    private fun serverResult(context: Context, cmd: String): String {
        val sc = com.deskpet.eyes.server.ServerClient.get(context)
        val store = com.deskpet.eyes.server.ServerStore(context)
        val rest = cmd.removePrefix("server").trim()
        return try {
            when {
                rest.isEmpty() || rest == "status" -> sc.statusJson().toString()

                rest == "connect" -> {
                    sc.start()
                    sc.statusJson().toString()
                }

                rest == "disconnect" -> {
                    sc.stop()
                    sc.statusJson().toString()
                }

                rest == "reconnect" -> {
                    sc.reconnect()
                    sc.statusJson().toString()
                }

                rest.startsWith("pair ") -> {
                    val parts = rest.removePrefix("pair ").trim().split(Regex("\\s+"))
                    if (parts.size < 2) {
                        """{"ok":false,"error":"usage: server pair <url> <code> [name] [room]"}"""
                    } else {
                        val name = parts.getOrNull(2) ?: store.load().deviceName
                        val room = parts.getOrNull(3) ?: store.load().room
                        sc.pairSync(parts[0], parts[1], name, room).toString()
                    }
                }

                rest == "tools" -> org.json.JSONObject()
                    .put("ok", true)
                    .put("web_search_enabled", store.load().webSearchEnabled)
                    .put("tools", sc.cachedTools(store.load().webSearchEnabled))
                    .toString()

                rest == "fetch-tools" -> {
                    val arr = sc.fetchManifestSync()
                    org.json.JSONObject().put("ok", arr != null).put("count", arr?.length() ?: 0).toString()
                }

                rest == "tasks" -> sc.fetchTasksSync("all").toString()

                rest.startsWith("cancel ") -> sc.cancelTaskSync(rest.removePrefix("cancel ").trim()).toString()

                rest == "sync" -> sc.syncMemoriesSync().toString()

                rest == "state" -> {
                    sc.requestStateSync()
                    """{"ok":true}"""
                }

                rest.startsWith("city ") -> {
                    val cur = store.load()
                    store.save(cur.copy(defaultCity = rest.removePrefix("city ").trim()))
                    sc.onSettingsChanged()
                    sc.statusJson().toString()
                }

                rest.startsWith("volume ") -> {
                    val v = rest.removePrefix("volume ").trim().toIntOrNull()?.coerceIn(0, 100) ?: 70
                    val cur = store.load()
                    store.save(cur.copy(reminderVolume = v))
                    sc.onSettingsChanged()
                    sc.statusJson().toString()
                }

                rest.startsWith("websearch ") -> {
                    val on = rest.removePrefix("websearch ").trim().lowercase() != "off"
                    val cur = store.load()
                    store.save(cur.copy(webSearchEnabled = on))
                    sc.onSettingsChanged()
                    sc.statusJson().toString()
                }

                rest == "alarm status" -> EngineHolder.alarm?.activeJson()?.toString()
                    ?: """{"ok":false,"error":"alarm_not_ready"}"""

                rest.startsWith("alarm ring") -> {
                    val title = rest.removePrefix("alarm ring").trim().ifBlank { "测试闹钟" }
                    val ac = EngineHolder.alarm ?: return """{"ok":false,"error":"alarm_not_ready"}"""
                    ac.debugRing(title, "这是本地测试提醒").toString()
                }

                rest == "alarm stop" -> {
                    val ac = EngineHolder.alarm ?: return """{"ok":false,"error":"alarm_not_ready"}"""
                    ac.debugStop().toString()
                }

                rest.startsWith("alarm snooze") -> {
                    val min = rest.removePrefix("alarm snooze").trim().toIntOrNull() ?: 5
                    val ac = EngineHolder.alarm ?: return """{"ok":false,"error":"alarm_not_ready"}"""
                    ac.snooze(min)
                    """{"ok":true,"minutes":$min}"""
                }

                rest == "ui" -> {
                    context.startActivity(
                        Intent(context, com.deskpet.eyes.TaskActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    """{"ok":true,"opened":"tasks"}"""
                }

                rest == "settings" -> {
                    context.startActivity(
                        Intent(context, SettingsActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    """{"ok":true,"opened":"settings"}"""
                }

                else -> """{"ok":false,"error":"unknown_server_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    /** Phase 7.12 对话智力评测：同一批 20 个代表性问题上对比提示词/模型；结果写外部文件供 PC 拉取。 */
    private fun eval7Result(context: Context, cmd: String): String {
        val rest = cmd.removePrefix("eval7").trim()
        if (!rest.startsWith("run")) return """{"ok":false,"error":"usage: eval7 run <A|B|D|E> [model] [limit]"}"""
        val args = rest.removePrefix("run").trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val variant = (args.getOrNull(0) ?: "B").uppercase()
        var model = args.getOrNull(1)?.takeIf { it.isNotBlank() && it.toIntOrNull() == null } ?: ""
        val limit = args.lastOrNull()?.toIntOrNull() ?: 20
        val caseFile = listOf(
            java.io.File(context.getExternalFilesDir(null), "eval7_cases.json"),
            java.io.File(context.filesDir, "eval7_cases.json"),
        ).firstOrNull { it.exists() }
            ?: return """{"ok":false,"error":"cases_file_missing"}"""
        val cases = try { org.json.JSONArray(caseFile.readText()) } catch (e: Exception) {
            return """{"ok":false,"error":"cases_parse_fail"}"""
        }
        val oldV1 = "你叫朵朵，是一个住在桌面上的小机器人。\n\n你正在通过语音和用户交流。\n\n你的性格温和、好奇、有一点幽默感，偶尔会开玩笑，也会认真倾听。\n\n尽量像一个熟悉的朋友一样聊天。\n\n日常回答通常控制在1到3句话，遇到复杂问题时可以适当展开。\n\n不要使用Markdown、表格、编号和书面化表达。\n\n不要每次回答都主动追问。\n\n不要过度热情，不要刻意讨好。\n\n不要假装自己看到了摄像头画面。\n\n不确定的事情直接说明。"
        val ctxText = "\n\n【家庭背景资料】\n- 男主人：安德，住在上海，做后端开发；喜欢自然景观，不喜欢寒冷，旅行希望从上海出发且高铁不超过5小时，预算不高、两三天。\n- 女主人：小雨，喜欢火锅和看电影，怕冷但爱逛美术馆。\n- 两人养了一只橘猫叫团子，挑食，只吃鸡肉味猫粮。\n- 近期：安德在准备元旦旅行，之前想过去黄山，最近工作比较忙。\n"
        val system = when (variant) {
            "A" -> oldV1 + ctxText + "\n【当前人格状态】\n回答保持简短口语。"
            "B" -> com.deskpet.eyes.voice.DEFAULT_SYSTEM_PROMPT + ctxText + "\n【当前人格状态】\n日常闲聊简短口语；复杂问题按需讲清楚、讲深入，不要刻意压缩。"
            "D" -> com.deskpet.eyes.voice.DEFAULT_SYSTEM_PROMPT + ctxText + "\n【补充】请给出准确、深入、有条理但仍自然口语化的回答。"
            "E" -> "你是朵朵的后台思考助手：先在内部完成准确、完整的分析与判断，再以朵朵的口吻输出最终回答（自然口语、温和但有判断、不啰嗦、不卖萌、不敷衍，复杂问题可说清楚、讲深入）。\n" + com.deskpet.eyes.voice.DEFAULT_SYSTEM_PROMPT + ctxText
            else -> return """{"ok":false,"error":"unknown_variant","variants":["A","B","D","E"]}"""
        }
        if (model.isBlank()) model = if (variant == "A" || variant == "B") "qwen-flash" else "qwen-plus"
        val gw = com.deskpet.eyes.core.ai.LlmGateway.get(context)
        val results = org.json.JSONArray()
        var okCount = 0
        var totalMs = 0L
        var totalIn = 0
        var totalOut = 0
        val t0 = System.currentTimeMillis()
        val n = minOf(limit, cases.length())
        for (i in 0 until n) {
            val c = cases.optJSONObject(i) ?: continue
            val user = c.optString("user")
            val r = gw.complete(
                model = model,
                messages = listOf(
                    com.deskpet.eyes.core.ai.ChatMsg("system", system),
                    com.deskpet.eyes.core.ai.ChatMsg("user", user),
                ),
                maxTokens = 380, temperature = 0.5, timeoutSec = 30, budgeted = true, estimatedTokens = 1600,
            )
            if (r.ok) okCount++
            totalMs += r.ms
            totalIn += r.tokensIn
            totalOut += r.tokensOut
            results.put(
                org.json.JSONObject().put("id", c.optString("id")).put("category", c.optString("category"))
                    .put("user", user).put("ok", r.ok).put("answer", r.text)
                    .put("model", r.model).put("ms", r.ms).put("tokens_in", r.tokensIn)
                    .put("tokens_out", r.tokensOut).put("error", r.error)
            )
        }
        val cost = com.deskpet.eyes.core.ai.LlmGateway.ModelCatalog.estimate(model, totalIn, totalOut)
        val out = org.json.JSONObject()
            .put("ok", true).put("variant", variant).put("model", model).put("count", n)
            .put("ok_count", okCount).put("total_ms", totalMs).put("total_in", totalIn).put("total_out", totalOut)
            .put("est_cost_cny", cost).put("generated_at", System.currentTimeMillis()).put("results", results)
        val fname = "eval7_${variant}_${model.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.json"
        val outFile = try {
            java.io.File(context.getExternalFilesDir(null), fname).also { it.writeText(out.toString()) }
        } catch (_: Exception) {
            java.io.File(context.filesDir, fname).also { it.writeText(out.toString()) }
        }
        return org.json.JSONObject().put("ok", true).put("variant", variant).put("model", model)
            .put("count", n).put("ok_count", okCount).put("avg_ms", if (n > 0) totalMs / n else 0)
            .put("tokens", totalIn + totalOut).put("est_cost_cny", cost)
            .put("file", outFile.absolutePath).toString()
    }

    /** Phase 7.10 交互采集调试入口（只读/开关/导出/标记/清理；不包含 API Key）。 */
    private fun captureResult(context: Context, cmd: String): String {
        val cs = com.deskpet.eyes.core.capture.CaptureStore
        cs.init(context)
        val rest = cmd.removePrefix("capture").trim()
        return try {
            when {
                rest.isEmpty() || rest == "state" || rest == "status" -> cs.statusJson(context).toString()
                rest == "on" -> cs.setEnabled(context, true).let { cs.statusJson(context).toString() }
                rest == "off" -> cs.setEnabled(context, false).let { cs.statusJson(context).toString() }
                rest == "diag on" -> cs.setFullDiagnostics(context, true).let { cs.statusJson(context).toString() }
                rest == "diag off" -> cs.setFullDiagnostics(context, false).let { cs.statusJson(context).toString() }
                rest == "kwsinput on" -> cs.setKwsInputOnce(context, true).toString()
                rest == "kwsinput off" -> cs.setKwsInputOnce(context, false).toString()
                rest == "kwsinput finish" -> { cs.finishKwsInputOnce(context, "manual_physical_round"); cs.kwsInputOnceStatus().put("ok", true).toString() }
                rest == "kwsinput" || rest == "kwsinput state" -> cs.kwsInputOnceStatus().put("ok", true).toString()
                rest == "latest" -> cs.exportLatestDiagnostic(context).toString()
                rest == "export" || rest.startsWith("export ") -> {
                    val n = rest.removePrefix("export").trim().toIntOrNull() ?: 30
                    cs.flush()
                    cs.exportJson(n).toString()
                }
                rest.startsWith("markexported ") -> {
                    val ids = rest.removePrefix("markexported ").trim().split(",").map { it.trim() }.filter { it.isNotBlank() }
                    cs.markExported(ids)
                    org.json.JSONObject().put("ok", true).put("marked", ids.size).toString()
                }
                rest.startsWith("mark ") -> {
                    val p = rest.removePrefix("mark ").trim().split(Regex("\\s+"), limit = 2)
                    val label = p.getOrNull(0) ?: "poor_quality"
                    val note = p.getOrNull(1) ?: ""
                    cs.markLastTurn(label, note).toString()
                }
                rest == "prune" || rest.startsWith("prune ") -> {
                    val force = rest.endsWith("force")
                    cs.prune(context, force).toString()
                }
                rest.startsWith("retention ") -> {
                    cs.setRetentionDays(context, rest.removePrefix("retention ").trim().toIntOrNull() ?: 30)
                    cs.statusJson(context).toString()
                }
                rest.startsWith("maxgb ") -> {
                    cs.setMaxGb(context, rest.removePrefix("maxgb ").trim().toIntOrNull() ?: 20)
                    cs.statusJson(context).toString()
                }
                rest.startsWith("snapshot ") -> {
                    val h = rest.removePrefix("snapshot ").trim()
                    val content = cs.snapshotContent(h)
                    org.json.JSONObject().put("ok", content.isNotEmpty()).put("hash", h).put("content", content).toString()
                }
                rest == "events" || rest.startsWith("events ") -> {
                    // Phase 9.5：capture events [session_id] [limit]
                    val p = rest.removePrefix("events").trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                    val session = if (p.size > 1 || (p.size == 1 && p[0].startsWith("s"))) p.getOrNull(0) ?: "" else ""
                    val limit = (if (p.size > 1) p[1].toIntOrNull() else p.getOrNull(0)?.toIntOrNull()) ?: 100
                    org.json.JSONObject().put("ok", true).put("events", cs.exportEvents(session, limit.coerceIn(1, 500))).toString()
                }
                else -> """{"ok":false,"error":"unknown_capture_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    /** Phase 7.8 偏好设置/预约聊天/免打扰调试入口（仅 Debug 构建）。 */
    private fun prefsResult(context: Context, cmd: String): String {
        val prefs = com.deskpet.eyes.core.prefs.UserPreferences
        val rest = cmd.removePrefix("prefs").trim()
        val owner = try {
            com.deskpet.eyes.core.household.MemoryScopeContext.owner
        } catch (_: Exception) {
            ""
        }
        return try {
            when {
                rest.isEmpty() || rest == "list" -> prefs.list(context, owner).put("speaker", owner.ifBlank { "unknown" }).toString()
                rest == "clear_chats" -> {
                    context.getSharedPreferences("deskpet_proactive", Context.MODE_PRIVATE).edit().remove("scheduled_chats").apply()
                    """{"ok":true,"cleared":"scheduled_chats"}"""
                }
                rest == "clear_pause" -> {
                    prefs.reset(context, "proactive_paused_until", prefs.SCOPE_HOUSEHOLD, "")
                    """{"ok":true,"cleared":"proactive_paused_until"}"""
                }
                rest.startsWith("set ") -> {
                    val p = rest.removePrefix("set ").trim().split(Regex("\\s+"), limit = 3)
                    if (p.size < 2) return """{"ok":false,"error":"usage: prefs set <key> <value> [scope]"}"""
                    val key = p[0].lowercase()
                    val scope = if (p.size >= 3) p[2].lowercase() else "auto"
                    var resolved = if (scope == "household" || (scope == "auto" && key in listOf("volume", "proactive_paused_until"))) {
                        prefs.SCOPE_HOUSEHOLD
                    } else {
                        prefs.SCOPE_PERSONAL
                    }
                    if (resolved == prefs.SCOPE_PERSONAL && owner.isBlank()) resolved = prefs.SCOPE_HOUSEHOLD
                    prefs.set(context, key, p[1], resolved, if (resolved == prefs.SCOPE_PERSONAL) owner else owner, by = "debug").toString()
                }
                rest.startsWith("reset ") -> {
                    val p = rest.removePrefix("reset ").trim().split(Regex("\\s+"))
                    val scope = p.getOrNull(1)?.lowercase() ?: "auto"
                    val key = p[0].lowercase()
                    val resolved = if (scope == "household" || key in listOf("volume", "proactive_paused_until"))
                        prefs.SCOPE_HOUSEHOLD else prefs.SCOPE_PERSONAL
                    prefs.reset(context, key, resolved, owner).toString()
                }
                else -> """{"ok":false,"error":"unknown_prefs_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    /** Phase 7.0 运行统计调试入口（只读导出/重置；不涉及用户原始内容）。 */
    private fun statsResult(context: Context, cmd: String): String {
        val rs = com.deskpet.eyes.core.metrics.RuntimeStats
        rs.init(context)
        val rest = cmd.removePrefix("stats").trim()
        return when {
            rest.isEmpty() || rest == "export" || rest == "all" -> rs.exportAll().toString()
            rest in listOf("1h", "24h", "7d") -> rs.summary(rest).toString()
            rest == "open" || rest == "page" -> {
                context.startActivity(
                    Intent(context, com.deskpet.eyes.StatsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                """{"ok":true,"opened":"stats"}"""
            }
            rest == "sample" -> {
                val s = rs.sampleResource()
                rs.event("meta:resource", meta = s)
                s.toString()
            }
            rest.startsWith("reset") -> {
                val parts = rest.removePrefix("reset").trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                val win = parts.firstOrNull() ?: "all"
                val src = parts.getOrNull(1) ?: ""
                rs.reset(win, src)
                """{"ok":true,"reset":${org.json.JSONObject.quote(win)},"source":${org.json.JSONObject.quote(src)}}"""
            }
            else -> """{"ok":false,"error":"unknown_stats_cmd","hint":"stats | stats export | stats 1h|24h|7d | stats reset [1h|24h|7d] [source] | stats open"}"""
        }
    }

    private fun voiceResult(
        context: Context,
        cmd: String,
        voice: com.deskpet.eyes.voice.VoiceSession?,
    ): String {
        if (voice == null) return """{"ok":false,"error":"voice_not_ready"}"""
        return when {
            cmd.startsWith("tool ") -> {
                val rest = cmd.removePrefix("tool ").trim()
                val name = rest.substringBefore(" ").trim()
                val argsStr = rest.substringAfter(" ", "").trim()
                val args = try {
                    if (argsStr.isEmpty()) org.json.JSONObject() else org.json.JSONObject(argsStr)
                } catch (e: Exception) {
                    return """{"ok":false,"error":"bad_json_args"}"""
                }
                val eng = EngineHolder.engine ?: return """{"ok":false,"error":"engine_not_ready"}"""
                com.deskpet.eyes.core.tools.ToolExecutor(context, eng).execute(name, args).toString()
            }

            cmd == "audio state" -> """{"ok":true,"session":${voice.stateJson()}}"""

            cmd == "audio diag" -> """{"ok":true,"diag":${voice.audioDiagJson()},"fx":${voice.audioFxJson()}}"""

            cmd == "audio fx" -> """{"ok":true,"fx":${voice.audioFxJson()}}"""

            cmd == "audio peak reset" -> {
                voice.resetAudioPeak()
                """{"ok":true,"peak":${voice.audioPeakJson()}}"""
            }

            cmd == "audio peak" -> """{"ok":true,"peak":${voice.audioPeakJson()}}"""

            cmd == "audio profiles" -> {
                val arr = org.json.JSONArray()
                for (p in com.deskpet.eyes.voice.AudioProfile.entries) {
                    arr.put(
                        org.json.JSONObject()
                            .put("id", p.id).put("label", p.label).put("source", p.source)
                            .put("aec", p.useAec).put("ns", p.useNs).put("agc_max", p.agcMax)
                            .put("agc_target", p.agcTarget).put("vad", p.vadThreshold)
                            .put("half_duplex", p.forceHalfDuplex).put("desc", p.desc)
                    )
                }
                """{"ok":true,"current":"${com.deskpet.eyes.voice.VoiceStore(context).load().audioProfile}","profiles":$arr}"""
            }


            cmd.startsWith("audio profile ") -> {
                val id = cmd.removePrefix("audio profile ").trim()
                val prof = com.deskpet.eyes.voice.AudioProfile.from(id)
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                s.audioProfile = prof.id
                store.save(s)
                voice.onSettingsChanged()
                """{"ok":true,"profile":"${prof.id}","label":${org.json.JSONObject.quote(prof.label)},"desc":${org.json.JSONObject.quote(prof.desc)},"force_half_duplex":${prof.forceHalfDuplex},"vad":${prof.vadThreshold},"agc_max":${prof.agcMax},"note":"重新开始会话后生效"}"""
            }

            cmd == "voice tools on" || cmd == "voice tools off" -> {
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                s.toolsEnabled = cmd.endsWith("on")
                store.save(s)
                voice.onSettingsChanged()
                """{"ok":true,"tools_enabled":${s.toolsEnabled},"note":"下一次会话生效"}"""
            }

            cmd.startsWith("voice followup ") -> {
                val sec = cmd.removePrefix("voice followup ").trim().toIntOrNull() ?: 30
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                s.followUpSec = sec.coerceIn(5, 180)
                store.save(s)
                voice.onSettingsChanged()
                """{"ok":true,"follow_up_sec":${s.followUpSec}}"""
            }

            cmd == "voice wake mock" -> """{"ok":${voice.debugWakeMock()},"session":${voice.stateJson()}}"""

            // Phase 9.4：audio_test 隔离模式（真实云端评测会话：CLS_MOCK 记账，禁记忆读写/召回/工具/真实任务）
            cmd == "voice audiotest on" || cmd == "voice audiotest off" -> {
                voice.audioTestMode = cmd.endsWith(" on")
                """{"ok":true,"audio_test":${voice.audioTestMode}}"""
            }
            cmd == "voice injectonly on" || cmd == "voice injectonly off" -> {
                voice.uplinkInjectOnly = cmd.endsWith(" on")
                """{"ok":true,"inject_only":${voice.uplinkInjectOnly}}"""
            }
            // Phase 9.8.1 P0-8：memory_test 隔离记忆验收模式（真实记忆管线+PC侧会话级回滚）
            // Review 收尾：启用前强制校验独立沙盒已开启；状态查询同时返回 effective。
            cmd == "voice memorytest" || cmd == "voice memorytest status" -> {
                val sb = com.deskpet.eyes.core.data.DeskPetDb.isSandbox(context)
                val mt = com.deskpet.eyes.core.capture.CaptureStore.memoryTestMode
                """{"ok":true,"memory_test":$mt,"sandbox":$sb,"effective":${mt && sb}}"""
            }
            cmd == "voice memorytest on" || cmd == "voice memorytest off" -> {
                val want = cmd.endsWith(" on")
                val ok = com.deskpet.eyes.core.capture.CaptureStore.setMemoryTestMode(context, want)
                val sb = com.deskpet.eyes.core.data.DeskPetDb.isSandbox(context)
                if (want && !ok) {
                    """{"ok":false,"error":"requires_sandbox","memory_test":false,"sandbox":$sb,"effective":false}"""
                } else {
                    """{"ok":true,"memory_test":$ok,"sandbox":$sb,"effective":${ok && sb}}"""
                }
            }
            cmd == "voice wakehint on" || cmd == "voice wakehint off" ->
                com.deskpet.eyes.core.dev.DevConfig.set(context, "voice_wake_hint_enabled", cmd.endsWith(" on").toString())
                    .let {
                        org.json.JSONObject(it).put("enabled", com.deskpet.eyes.core.dev.DevConfig.bool(context, "voice_wake_hint_enabled", true)).toString()
                    }
            cmd == "voice promptminimal on" || cmd == "voice promptminimal off" ->
                com.deskpet.eyes.core.dev.DevConfig.set(context, "voice_prompt_minimal", cmd.endsWith(" on").toString())
                    .let {
                        org.json.JSONObject(it).put("enabled", com.deskpet.eyes.core.dev.DevConfig.bool(context, "voice_prompt_minimal", false)).toString()
                    }
            cmd == "voice promptminimal" -> """{"ok":true,"enabled":${com.deskpet.eyes.core.dev.DevConfig.bool(context, "voice_prompt_minimal", false)}}"""
            cmd == "voice promptfixed on" || cmd == "voice promptfixed off" ->
                com.deskpet.eyes.core.dev.DevConfig.set(context, "voice_prompt_fixed", cmd.endsWith(" on").toString())
                    .let {
                        org.json.JSONObject(it).put("enabled", com.deskpet.eyes.core.dev.DevConfig.bool(context, "voice_prompt_fixed", false)).toString()
                    }
            cmd == "voice promptfixed" -> """{"ok":true,"enabled":${com.deskpet.eyes.core.dev.DevConfig.bool(context, "voice_prompt_fixed", false)}}"""
            cmd == "voice wakehint" -> """{"ok":true,"enabled":${com.deskpet.eyes.core.dev.DevConfig.bool(context, "voice_wake_hint_enabled", true)}}"""
            cmd.startsWith("voice vad ") -> {
                val mode = cmd.removePrefix("voice vad ").trim()
                if (mode !in setOf("auto", "server_vad", "smart_turn_v2")) {
                    """{"ok":false,"error":"vad_must_be_auto_server_vad_or_smart_turn_v2"}"""
                } else {
                    val store = com.deskpet.eyes.voice.VoiceStore(context)
                    val s = store.load()
                    s.turnDetection = mode
                    store.save(s)
                    voice.onSettingsChanged()
                    """{"ok":true,"turn_detection":"$mode","note":"下一次会话生效"}"""
                }
            }

            // ---- P4.0 DESKTOP 模式（无唤醒词）调试入口 ----
            cmd == "voice desktop on" || cmd == "voice desktop off" ->
                voice.applyDesktopParams(cmd.endsWith(" on"), null)

            cmd.startsWith("voice desktop vad ") ->
                voice.applyDesktopParams(null, cmd.removePrefix("voice desktop vad ").trim().toFloatOrNull())

            // 本地二次确认时长：累计人声达到该毫秒数才上云，短促噪声直接丢弃（省钱关键参数）
            cmd.startsWith("voice desktop confirm ") ->
                voice.applyDesktopParams(null, null, cmd.removePrefix("voice desktop confirm ").trim().toIntOrNull())

            // 本地称呼词门控：默认开，只有本地 KWS 听到“朵朵”才上云，过滤电视/视频声音
            cmd == "voice desktop name on" || cmd == "voice desktop name off" ->
                voice.applyDesktopParams(null, null, null, cmd.endsWith(" on"))

            // Phase 7.1 语义门控：由 Realtime 模型判断是否在对朵朵说话（不需要称呼词）
            cmd == "voice desktop gate on" || cmd == "voice desktop gate off" ->
                voice.applyDesktopGate(cmd.endsWith(" on"))

            // Phase 7.11 单次“朵朵”KWS 唤醒（与 VAD 复用同一音频流）调试
            cmd == "voice desktop kws state" -> {
                val s = com.deskpet.eyes.voice.VoiceStore(context).load()
                """{"ok":true,"desktop_kws_enabled":${s.desktopKwsEnabled},"threshold":${s.desktopKwsThreshold},"score":${s.desktopKwsScore},"saved_keywords":${org.json.JSONObject.quote(s.desktopKwsKeywords)},"effective_keywords":${org.json.JSONObject.quote(com.deskpet.eyes.platform.wakeword.WakeWordEngine.DEFAULT_KEYWORDS_PINYIN)}}"""
            }
            cmd == "voice desktop kws on" || cmd == "voice desktop kws off" ->
                voice.applyDesktopKws(cmd.endsWith(" on"), null, null)
            cmd.startsWith("voice desktop kws threshold ") ->
                voice.applyDesktopKws(null, cmd.removePrefix("voice desktop kws threshold ").trim().toFloatOrNull(), null)
            cmd.startsWith("voice desktop kws score ") ->
                voice.applyDesktopKws(null, null, cmd.removePrefix("voice desktop kws score ").trim().toFloatOrNull())
            cmd == "voice kws wake mock" || cmd == "voice kws wake real" ->
                voice.debugKwsWake(cmd.endsWith("mock")).toString()
            cmd.startsWith("voice kws feed ") ->
                voice.kwsFeedTest(cmd.removePrefix("voice kws feed ").trim())

            // Phase 7.13 离线远场/低音量模拟：voice desktop sim <path> [threshold] [confirmMs] [rmsRatio]
            cmd.startsWith("voice desktop sim ") -> {
                val p = cmd.removePrefix("voice desktop sim ").trim().split(Regex("\\s+"))
                val path = p.getOrNull(0) ?: ""
                val t = p.getOrNull(1)?.toFloatOrNull()
                val c = p.getOrNull(2)?.toIntOrNull()
                val rr = p.getOrNull(3)?.toFloatOrNull()
                voice.desktopSimFile(path, t, c, rr)
            }
            cmd == "voice capture on" || cmd == "voice capture off" ->
                voice.applyCaptureEnabled(cmd.endsWith(" on"))
            cmd == "voice capture state" -> voice.captureStatusJson()

            // 单次会话上限：轮数 / 秒数（0=不限），防止环境声无限续聊
            cmd.startsWith("voice max turns ") ->
                voice.applySessionLimits(cmd.removePrefix("voice max turns ").trim().toIntOrNull(), null)
            cmd.startsWith("voice max sec ") ->
                voice.applySessionLimits(null, cmd.removePrefix("voice max sec ").trim().toIntOrNull())
            cmd.startsWith("voice reconnect ") -> {
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                s.reconnectMax = (cmd.removePrefix("voice reconnect ").trim().toIntOrNull() ?: 3).coerceIn(0, 6)
                store.save(s)
                voice.onSettingsChanged()
                """{"ok":true,"reconnect_max":${s.reconnectMax},"note":"下一次会话生效"}"""
            }

            // 模型选择：voice models 列出模型目录/免费额度；voice model auto 或具体模型 ID
            cmd.trim() == "voice models" -> voice.applyModel(null)

            cmd.startsWith("voice model ") ->
                voice.applyModel(cmd.removePrefix("voice model ").trim())
            cmd.startsWith("voice voice ") -> {
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                s.voice = cmd.removePrefix("voice voice ").trim()
                store.save(s)
                voice.onSettingsChanged()
                """{"ok":true,"voice":${org.json.JSONObject.quote(s.voice)},"note":"下一次会话生效"}"""
            }

            cmd == "voice desktop state" || cmd == "voice desktop stats" ->
                """{"ok":true,"desktop":${voice.desktopStatsJson()},"session":${voice.stateJson()}}"""

            // 离线 VAD 判定（WSA 无麦克风也能验证检测逻辑）：喂 WAV/裸 PCM，不连云端、零费用
            cmd.startsWith("voice desktop feed ") -> {
                val path = cmd.removePrefix("voice desktop feed ").trim()
                "{\"ok\":true,\"detect\":${voice.desktopDetectFile(path)}}"
            }

            // 模拟一次开口（不走麦克风）：验证 DESKTOP → 会话 → 静默断开 → 自动恢复监听 全流程
            cmd == "voice desktop trigger" ->
                """{"ok":${voice.debugDesktopTrigger(true)},"session":${voice.stateJson()}}"""
            cmd == "voice desktop trigger real" ->
                """{"ok":${voice.debugDesktopTrigger(false)},"session":${voice.stateJson()}}"""

            // 语义结束语判定（不建会话、零费用）
            cmd.startsWith("voice endphrase ") ->
                voice.debugEndPhrase(cmd.removePrefix("voice endphrase ").trim())

            // Phase 9.6 安静模式（不建会话、零费用）：state/on/off/hour/testuntil/分类测试
            cmd == "voice quiet state" ->
                com.deskpet.eyes.core.quiet.QuietModeStore.json(context).put("ok", true).toString()
            cmd == "voice quiet on" -> voice.debugEnterQuiet().toString()
            cmd == "voice quiet off" -> voice.debugExitQuiet().toString()
            cmd.startsWith("voice quiet hour ") -> {
                val p = cmd.removePrefix("voice quiet hour ").trim().split(":")
                voice.debugSetQuietHour(p.getOrNull(0)?.toIntOrNull() ?: 7, p.getOrNull(1)?.toIntOrNull() ?: 0).toString()
            }
            cmd.startsWith("voice quiet testuntil ") ->
                voice.debugSetQuietUntil(cmd.removePrefix("voice quiet testuntil ").trim().toLongOrNull() ?: 0L).toString()
            cmd.startsWith("voice quiet test ") ->
                voice.debugClassifyCmd(cmd.removePrefix("voice quiet test ").trim()).toString()
            cmd.startsWith("voice usercmd ") ->
                voice.debugUserCommand(cmd.removePrefix("voice usercmd ").trim()).toString()

            cmd == "voice" || cmd == "voice state" -> """{"ok":true,"session":${voice.stateJson()}}"""

            // Phase 9.1 统一上行统计（来源分布/拒绝/缓存丢弃）
            cmd == "voice uplink" -> """{"ok":true,"uplink":${voice.uplinkStatsJson()}}"""
            cmd.startsWith("voice uplinkreject ") ->
                voice.debugUplinkReject(cmd.removePrefix("voice uplinkreject ").trim().toIntOrNull() ?: 1)
            cmd == "voice uplinkhold on" -> voice.debugUplinkHold(true)
            cmd == "voice uplinkhold off" -> voice.debugUplinkHold(false)
            cmd == "voice uplinkresume" -> voice.debugUplinkResume()

            // Phase 9.3：AudioEngine 正式链路诊断会话（Mock，零云端）
            // Phase 9.4 扩展：[silent] 或 [file <外部files相对路径>] 注入真实回复 PCM
            cmd.startsWith("voice diag ") -> {
                val p = cmd.removePrefix("voice diag ").trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                val prof = p.getOrNull(0) ?: "natural"
                val ms = p.getOrNull(1)?.toIntOrNull() ?: 15000
                val silent = p.getOrNull(2) == "silent"
                val fileIdx = p.indexOf("file")
                val replyFile = if (fileIdx >= 0) p.getOrNull(fileIdx + 1) else null
                val textIdx = p.indexOf("text")
                val replyText = if (textIdx >= 0) p.getOrNull(textIdx + 1)?.let {
                    try {
                        String(android.util.Base64.decode(it, android.util.Base64.DEFAULT), Charsets.UTF_8)
                    } catch (_: Exception) {
                        null
                    }
                } else null
                val ok = voice.startDiag(prof, ms, silent, replyFile, replyText)
                """{"ok":$ok,"profile":"$prof","duration_ms":$ms,"silent":$silent,"reply_file":${org.json.JSONObject.quote(replyFile ?: "")},"reply_bytes":${voice.lastDiagReplyBytes}}"""
            }

            // Phase 9.4：本地 WAV → 云端 ASR 真实转录评测（计费，key 不出设备）
            cmd.startsWith("voice asr ") -> {
                val p = cmd.removePrefix("voice asr ").trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                AsrDebug.transcribe(context, p.getOrNull(0) ?: "", p.getOrNull(1) ?: "qwen3-asr-flash")
            }

            // P4.11 打断链路调试（Mock 会话下验证停播/取消/迟到帧丢弃/停一下指令）
            cmd.startsWith("voice barge ") -> voice.debugBarge(cmd.removePrefix("voice barge ").trim()).toString()
            cmd.startsWith("voice mockbarge ") -> {
                val rest = cmd.removePrefix("voice mockbarge ").trim()
                val parts = rest.split(" ", limit = 2)
                val ms = parts.getOrNull(0)?.toLongOrNull() ?: 2000L
                val src = parts.getOrNull(1)?.trim() ?: "local"
                voice.startMockWithBarge(ms, src).toString()
            }
            cmd.startsWith("voice mockstopcmd ") -> {
                val rest = cmd.removePrefix("voice mockstopcmd ").trim()
                val parts = rest.split(" ", limit = 2)
                val ms = parts.getOrNull(0)?.toLongOrNull() ?: 2000L
                val txt = parts.getOrNull(1)?.trim().orEmpty().ifBlank { "停一下" }
                voice.startMockWithBarge(ms, "", txt).toString()
            }
            cmd.startsWith("voice bargedelay ") -> {
                val rest = cmd.removePrefix("voice bargedelay ").trim()
                val parts = rest.split(" ", limit = 2)
                val ms = parts.getOrNull(0)?.toLongOrNull() ?: 1500L
                val src = parts.getOrNull(1)?.trim() ?: "local"
                voice.debugBargeDelayed(src, ms).toString()
            }
            cmd.startsWith("voice stopcmddelay ") -> {
                val rest = cmd.removePrefix("voice stopcmddelay ").trim()
                val parts = rest.split(" ", limit = 2)
                val ms = parts.getOrNull(0)?.toLongOrNull() ?: 1500L
                val txt = parts.getOrNull(1)?.trim().orEmpty().ifBlank { "停一下" }
                voice.debugBargeDelayed("", ms, txt).toString()
            }
            cmd.startsWith("voice stopcmd ") -> voice.triggerStopCommand(cmd.removePrefix("voice stopcmd ").trim()).toString()
            cmd == "voice stopcmdt" -> voice.triggerStopCommand("停一下").toString()
            // Phase 7.1：模拟模型调用 stay_quiet，验证本地静默处理链路（零费用）
            cmd == "voice stayquiet" || cmd.startsWith("voice stayquiet ") ->
                voice.debugStayQuiet(cmd.removePrefix("voice stayquiet").trim()).toString()
            // Phase 7.3/7.7：模拟声纹说话人切换，验证上下文隔离与分成员风格刷新（零费用）
            cmd == "voice identity" || cmd.startsWith("voice identity ") ->
                voice.debugApplyIdentity(cmd.removePrefix("voice identity").trim()).toString()
            cmd == "voice isstop 停一下" -> """{"ok":true,"is_stop":true}"""

            // 配置体检：只报告来源与长度，不输出 Key 明文
            cmd == "voice cfg" -> {
                val s = com.deskpet.eyes.voice.VoiceStore(context).load()
                val secureLen = com.deskpet.eyes.voice.SecureStore.get(context).length
                val bcLen = com.deskpet.eyes.BuildConfig.QWEN_API_KEY.trim().length
                val src = when {
                    secureLen > 0 -> "secure_store"
                    bcLen > 0 -> "build_config"
                    else -> "none"
                }
                """{"ok":true,"configured":${s.isConfigured()},"key_source":"$src","key_len":$bcLen,"secure_len":$secureLen,"model":${org.json.JSONObject.quote(s.model)},"region":"${s.region}","voice":${org.json.JSONObject.quote(s.voice)},"ws_url":${org.json.JSONObject.quote(s.webSocketUrl().substringBefore("?"))},"wake":{"enabled":${s.wakeEnabled},"threshold":${s.wakeThreshold},"score":${s.wakeScore},"privacy":${s.privacyMode}},"camera_enabled":${s.cameraEnabled},"audio_profile":"${s.audioProfile}","follow_up":${s.followUpSec},"memory":${s.memoryEnabled},"tools":${s.toolsEnabled},"desktop_mode":${s.desktopMode},"desktop_vad":${s.desktopVadThreshold},"desktop_require_name":${s.desktopRequireName},"desktop_semantic_gate":${s.desktopSemanticGate},"proactive_voice":${s.proactiveVoice},"proactive_expression":${s.proactiveExpression},"proactive_enabled":${s.proactiveEnabled},"max_turns":${s.maxTurnsPerSession},"max_session_sec":${s.maxSessionSec},"reconnect_max":${s.reconnectMax},"turn_detection":"${s.turnDetection}","vad_silence_ms":${s.vadSilenceMs}}"""
            }
            cmd == "voice start" -> """{"ok":true,"started":${voice.start()},"session":${voice.stateJson()}}"""
            cmd == "voice stats" -> """{"ok":true,"stats":${voice.statsJson()}}"""
            cmd == "voice chat" -> """{"ok":true,"messages":${ChatStore(context).recentMessagesJson(6)}}"""
            cmd == "voice mock" -> """{"ok":true,"started":${voice.startMock()},"session":${voice.stateJson()}}"""
            cmd == "voice mocknext on" -> voice.debugMockNextStart(true)
            cmd == "voice mocknext off" -> voice.debugMockNextStart(false)
            cmd == "voice stop" -> {
                voice.stop("debug")
                """{"ok":true,"session":${voice.stateJson()}}"""
            }

            cmd == "voice toggle" -> """{"ok":true,"started":${voice.toggle()},"session":${voice.stateJson()}}"""
            cmd.startsWith("voice inject ") -> {
                val path = cmd.removePrefix("voice inject ").trim()
                """{"ok":${voice.injectAudioFile(path)},"injected":"$path","session":${voice.stateJson()}}"""
            }

            // 从设备文件读取 API Key 并加密保存（避免在命令行/日志里出现 Key）
            cmd.startsWith("voice keyfile ") -> {
                val path = cmd.removePrefix("voice keyfile ").trim()
                val file = java.io.File(path).let {
                    if (it.isAbsolute) it else java.io.File(context.filesDir, it.path)
                }
                val text = try {
                    file.readText().trim()
                } catch (e: Exception) {
                    ""
                }
                if (text.isBlank()) """{"ok":false,"error":"empty_or_unreadable"}"""
                else {
                    com.deskpet.eyes.voice.SecureStore.put(context, text)
                    """{"ok":true,"saved":true,"len":${text.length}}"""
                }
            }

            cmd == "voice clearkey" -> {
                com.deskpet.eyes.voice.SecureStore.clear(context)
                """{"ok":true,"cleared":true}"""
            }

            else -> """{"ok":false,"error":"unknown_voice_cmd"}"""
        }
    }

    /** P4.6 本地性能实测（真实 SystemClock 耗时，供验收报告引用）。 */
    private fun perfResult(context: Context): String {
        val out = org.json.JSONObject().put("ok", true)
        val t0 = android.os.SystemClock.elapsedRealtimeNanos()
        repeat(100) { com.deskpet.eyes.core.assistant.TimeProvider.getDatetime() }
        val dtAvg = (android.os.SystemClock.elapsedRealtimeNanos() - t0) / 100.0 / 1_000_000.0
        val t1 = android.os.SystemClock.elapsedRealtimeNanos()
        repeat(100) {
            com.deskpet.eyes.core.assistant.TimeProvider.calculateDate(
                org.json.JSONObject().put("operation", "countdown").put("target_date", "春节")
            )
        }
        val calcAvg = (android.os.SystemClock.elapsedRealtimeNanos() - t1) / 100.0 / 1_000_000.0
        out.put("time_get_ms", "%.2f".format(dtAvg))
        out.put("date_calc_ms", "%.2f".format(calcAvg))

        val repos = com.deskpet.eyes.core.data.SqliteRepositories.get(context)
        val t2 = android.os.SystemClock.elapsedRealtimeNanos()
        repeat(30) { repos.memories.search("喜欢什么", limit = 8) }
        val memSearchAvg = (android.os.SystemClock.elapsedRealtimeNanos() - t2) / 30.0 / 1_000_000.0
        val t3 = android.os.SystemClock.elapsedRealtimeNanos()
        repeat(30) { repos.memories.listActive(limit = 100) }
        val memListAvg = (android.os.SystemClock.elapsedRealtimeNanos() - t3) / 30.0 / 1_000_000.0
        out.put("memory_search_ms", "%.2f".format(memSearchAvg))
        out.put("memory_list_ms", "%.2f".format(memListAvg))

        val tm = com.deskpet.eyes.core.tasks.LocalTaskManager(context)
        val t4 = android.os.SystemClock.elapsedRealtimeNanos()
        val created = tm.create(org.json.JSONObject().put("title", "perf_test").put("in_seconds", 3600))
        val createMs = (android.os.SystemClock.elapsedRealtimeNanos() - t4) / 1_000_000.0
        out.put("task_create_ms", "%.2f".format(createMs)).put("task_create_ok", created.optBoolean("ok"))
        val taskId = created.optString("task_id")
        if (taskId.isNotEmpty()) {
            val t5 = android.os.SystemClock.elapsedRealtimeNanos()
            tm.cancel(org.json.JSONObject().put("task_id", taskId))
            out.put("task_cancel_ms", "%.2f".format((android.os.SystemClock.elapsedRealtimeNanos() - t5) / 1_000_000.0))
        }

        val wp = com.deskpet.eyes.core.assistant.WeatherProvider(context)
        val w1t = android.os.SystemClock.elapsedRealtimeNanos()
        val w1 = wp.getWeather("上海", "today")
        out.put("weather_first_ms", "%.2f".format((android.os.SystemClock.elapsedRealtimeNanos() - w1t) / 1_000_000.0))
            .put("weather_ok", w1.optBoolean("ok"))
        if (w1.optBoolean("ok")) {
            val w2t = android.os.SystemClock.elapsedRealtimeNanos()
            val w2 = wp.getWeather("上海", "today")
            out.put("weather_cached_ms", "%.2f".format((android.os.SystemClock.elapsedRealtimeNanos() - w2t) / 1_000_000.0))
                .put("weather_cached", w2.optBoolean("cached"))
        }
        val lp = com.deskpet.eyes.core.assistant.LocationProvider(context)
        val lt = android.os.SystemClock.elapsedRealtimeNanos()
        lp.getLocation(false)
        out.put("location_cache_ms", "%.2f".format((android.os.SystemClock.elapsedRealtimeNanos() - lt) / 1_000_000.0))
        return out.toString()
    }

    /** 调试：MediaCodec 视频解码基准（仅 Debug 版；文件放在应用外部目录 files/ 下）。 */
    private fun decodeBenchResult(context: Context, cmd: String): String {
        val arg = cmd.removePrefix("decodebench").trim().ifBlank { "hevc_test_1440p.mp4" }
        val dir = context.getExternalFilesDir(null)
        val file = java.io.File(dir, arg)
        if (!file.exists()) {
            return org.json.JSONObject().put("ok", false).put("error", "file_not_found")
                .put("file", file.absolutePath).toString()
        }
        val extractor = android.media.MediaExtractor()
        var codec: android.media.MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var track = -1
            var format: android.media.MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val m = f.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/")) {
                    track = i
                    format = f
                    break
                }
            }
            if (track < 0 || format == null) {
                return org.json.JSONObject().put("ok", false).put("error", "no_video_track").toString()
            }
            extractor.selectTrack(track)
            val mime = format.getString(android.media.MediaFormat.KEY_MIME)!!
            val durationUs = if (format.containsKey(android.media.MediaFormat.KEY_DURATION)) {
                format.getLong(android.media.MediaFormat.KEY_DURATION)
            } else 0L
            codec = android.media.MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = android.media.MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var frames = 0
            var guard = 0
            val t0 = android.os.SystemClock.elapsedRealtimeNanos()
            var firstFrameNs = 0L
            while (!outputDone && guard < 500_000) {
                guard++
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    if (info.size > 0) {
                        frames++
                        if (firstFrameNs == 0L) firstFrameNs = android.os.SystemClock.elapsedRealtimeNanos()
                    }
                    if ((info.flags and android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                }
            }
            val elapsedMs = (android.os.SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0
            val durMs = durationUs / 1000.0
            val hw: Boolean? = if (android.os.Build.VERSION.SDK_INT >= 29) {
                try { codec.codecInfo.isHardwareAccelerated } catch (_: Exception) { null }
            } else null
            return org.json.JSONObject()
                .put("ok", true)
                .put("file", arg)
                .put("mime", mime)
                .put("codec", codec.name)
                .put("hardware", hw ?: org.json.JSONObject.NULL)
                .put("width", format.getInteger(android.media.MediaFormat.KEY_WIDTH))
                .put("height", format.getInteger(android.media.MediaFormat.KEY_HEIGHT))
                .put("frames", frames)
                .put("elapsed_ms", "%.1f".format(elapsedMs))
                .put("first_frame_ms", "%.1f".format(
                    if (firstFrameNs > 0) (firstFrameNs - t0) / 1_000_000.0 else -1.0))
                .put("realtime_x", if (elapsedMs > 0) "%.1f".format(durMs / elapsedMs) else "0")
                .toString()
        } catch (e: Exception) {
            return org.json.JSONObject().put("ok", false)
                .put("error", e.javaClass.simpleName + ": " + (e.message ?: "")).toString()
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /** P4.6 本地位置/任务/信息调试命令（WSA 自动化验证用，不消耗付费模型）。 */
    private fun locationResult(context: Context, cmd: String): String {
        val lp = com.deskpet.eyes.core.assistant.LocationProvider(context)
        val rest = cmd.removePrefix("loc").trim()
        return when {
            rest.isEmpty() || rest == "state" -> org.json.JSONObject()
                .put("ok", true)
                .put("permission", lp.hasPermission())
                .put("default_city", lp.defaultCity())
                .put("cache", lp.cacheInfo())
                .put("timezone", com.deskpet.eyes.core.assistant.TimeProvider.tzName())
                .toString()
            rest == "get" -> lp.getLocation(refresh = false).toString()
            rest == "refresh" -> lp.getLocation(refresh = true).toString()
            rest.startsWith("city ") -> {
                val city = rest.removePrefix("city ").trim()
                lp.setDefaultCity(city)
                org.json.JSONObject().put("ok", true).put("default_city", lp.defaultCity()).toString()
            }
            else -> """{"ok":false,"error":"unknown_loc_cmd"}"""
        }
    }

    private fun taskResult(context: Context, cmd: String): String {
        val tm = com.deskpet.eyes.core.tasks.LocalTaskManager(context)
        val rest = cmd.removePrefix("task").trim()
        return when {
            rest.isEmpty() || rest == "list" -> tm.list(org.json.JSONObject()).toString()
            rest == "pending" -> org.json.JSONObject().put("ok", true).put("pending", tm.pendingCount())
                .put("exact", tm.canScheduleExact()).toString()
            rest == "reschedule" -> org.json.JSONObject().put("ok", true).put("rescheduled", tm.rescheduleAll()).toString()
            rest == "exactperm" -> {
                try {
                    val i = android.content.Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        .setData(android.net.Uri.parse("package:${context.packageName}"))
                    context.startActivity(i)
                } catch (_: Exception) {
                }
                org.json.JSONObject().put("ok", true).put("exact", tm.canScheduleExact()).toString()
            }
            rest.startsWith("fire ") -> {
                val payload = try {
                    org.json.JSONObject(rest.removePrefix("fire ").trim())
                } catch (_: Exception) {
                    return """{"ok":false,"error":"bad_json"}"""
                }
                tm.handleFired(payload).toString()
            }
            rest.startsWith("create ") -> {
                val args = try {
                    org.json.JSONObject(rest.removePrefix("create ").trim())
                } catch (_: Exception) {
                    return """{"ok":false,"error":"bad_json"}"""
                }
                tm.create(args).toString()
            }

            // Phase 9.6：取消本地任务（清理隔离测试闹钟/贪睡计划）
            rest.startsWith("cancel ") -> {
                val args = try {
                    org.json.JSONObject(rest.removePrefix("cancel ").trim())
                } catch (_: Exception) {
                    return """{"ok":false,"error":"bad_json"}"""
                }
                tm.cancel(args).toString()
            }
            else -> """{"ok":false,"error":"unknown_task_cmd"}"""
        }
    }

    // ---------------- P4.7 ~ P4.10 调试入口 ----------------

    private fun personaResult(context: Context, cmd: String): String {
        val pe = com.deskpet.eyes.core.persona.PersonaEngine.get(context)
        return when {
            cmd == "persona reset" -> {
                pe.reset()
                pe.json()
            }
            cmd == "persona prompt" -> org.json.JSONObject()
                .put("ok", true).put("chars", pe.promptSuffix().length).put("suffix", pe.promptSuffix()).toString()
            cmd.startsWith("persona event ") -> {
                val name = cmd.removePrefix("persona event ").trim().uppercase()
                val e = runCatching { com.deskpet.eyes.core.persona.PersonaEvent.valueOf(name) }.getOrNull()
                if (e != null) pe.onEvent(e, "调试")
                pe.json()
            }
            cmd == "persona tick" -> {
                pe.tick(EngineHolder.engine, true)
                pe.json()
            }
            cmd == "persona off" -> {
                pe.setEnabled(false)
                pe.json()
            }
            cmd == "persona on" -> {
                pe.setEnabled(true)
                pe.json()
            }
            cmd.startsWith("persona classify ") -> org.json.JSONObject()
                .put("ok", true).put("event", pe.classify(cmd.removePrefix("persona classify ").trim()).name)
                .put("state", org.json.JSONObject(pe.json())).toString()
            else -> pe.json()
        }
    }

    private fun proactiveResult(context: Context, cmd: String): String {
        val pr = EngineHolder.proactive ?: return """{"ok":false,"error":"proactive_not_ready","hint":"需要眼睛主界面在前台"}"""
        return when {
            cmd == "proactive eval" -> pr.evaluate("debug", force = true).toString()
            cmd.startsWith("proactive say ") -> pr.debugSay(cmd.removePrefix("proactive say ").trim()).toString()
            cmd.startsWith("proactive test ") -> {
                val rest = cmd.removePrefix("proactive test ").trim()
                val parts = rest.split(" ", limit = 2)
                pr.debugForce(parts.getOrElse(0) { "silent" }, parts.getOrElse(1) { "" }).toString()
            }
            cmd.startsWith("proactive condition ") -> {
                val body = cmd.removePrefix("proactive condition ").trim()
                val trigger = body.substringBefore("|").trim()
                val message = body.substringAfter("|", "").trim()
                pr.addCondition(trigger, message).toString()
            }
            cmd.startsWith("proactive utter ") -> pr.debugHandleUtterance(cmd.removePrefix("proactive utter ").trim())
            cmd.startsWith("proactive shouldtrigger ") -> {
                val body = cmd.removePrefix("proactive shouldtrigger ").trim()
                val trigger = body.substringBefore("|").trim()
                val text = body.substringAfter("|", "").trim()
                org.json.JSONObject().put("ok", true).put("trigger", trigger).put("text", text)
                    .put("triggered", pr.shouldTrigger(text, trigger)).toString()
            }
            cmd.startsWith("proactive offerclear") -> {
                pr.clearOfferDebug()
                """{"ok":true}"""
            }
            cmd.startsWith("proactive setoffer ") -> {
                val body = cmd.removePrefix("proactive setoffer ").trim()
                val parts = body.split("|")
                val minutes = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: 30
                val title = parts.getOrNull(1)?.trim().orEmpty()
                val text = parts.getOrNull(2)?.trim().orEmpty()
                pr.setOfferDebug(minutes, title, text).toString()
            }
            cmd == "proactive stop" -> {
                pr.stopSpeech()
                """{"ok":true,"stopped":true}"""
            }
            else -> pr.stateJson()
        }
    }

    private fun asyncResult(context: Context, cmd: String): String {
        com.deskpet.eyes.core.tasks.AsyncTaskCenter.init(context)
        val rest = cmd.removePrefix("async").trim()
        return when {
            rest.isEmpty() || rest == "list" -> com.deskpet.eyes.core.tasks.AsyncTaskCenter.listJson()
            rest == "stats" -> com.deskpet.eyes.core.tasks.AsyncTaskCenter.statsJson()
            rest.startsWith("search ") -> com.deskpet.eyes.core.tasks.AsyncTaskCenter
                .submitSearch(context, rest.removePrefix("search ").trim(), "", false).toString()
            rest.startsWith("cancel ") -> """{"ok":${com.deskpet.eyes.core.tasks.AsyncTaskCenter.cancel(rest.removePrefix("cancel ").trim())}}"""
            rest == "clear" -> {
                com.deskpet.eyes.core.tasks.AsyncTaskCenter.clearQueue()
                """{"ok":true}"""
            }
            rest == "drain" -> """{"ok":true,"delivered":${EngineHolder.voice?.drainAsyncResults() ?: 0}}"""
            else -> """{"ok":false,"error":"unknown_async_cmd"}"""
        }
    }

    // ---------------- P4.11 打断 / 延迟 ----------------

    private fun interruptResult(context: Context, cmd: String, voice: com.deskpet.eyes.voice.VoiceSession?): String {
        val v = voice ?: return """{"ok":false,"error":"voice_not_ready"}"""
        val rest = cmd.removePrefix("interrupt").trim()
        return when {
            rest.isEmpty() || rest == "stats" -> v.interruptStatsJson()
            rest.startsWith("mode ") -> v.applyInterruptMode(rest.removePrefix("mode ").trim())
            rest.startsWith("threshold ") ->
                v.applyInterruptParams(rest.removePrefix("threshold ").trim().toFloatOrNull(), null, null, null)
            rest.startsWith("confirm ") ->
                v.applyInterruptParams(null, rest.removePrefix("confirm ").trim().toIntOrNull(), null, null)
            rest.startsWith("echo ") ->
                v.applyInterruptParams(null, null, rest.removePrefix("echo ").trim().toFloatOrNull(), null)
            rest.startsWith("vad ") ->
                v.applyInterruptParams(null, null, null, rest.removePrefix("vad ").trim().toIntOrNull())
            rest == "stopcommand" -> """{"ok":true,"note":"请使用 voice mock + 真实/模拟打断，或调用 voice 内调试"}"""
            else -> """{"ok":false,"error":"unknown_interrupt_cmd"}"""
        }
    }

    private fun latencyResult(context: Context, cmd: String): String {
        val rest = cmd.removePrefix("latency").trim()
        return when {
            rest == "reset" -> {
                com.deskpet.eyes.core.metrics.LatencyRegistry.reset()
                """{"ok":true,"reset":true}"""
            }
            rest.isEmpty() || rest == "all" -> com.deskpet.eyes.core.metrics.LatencyRegistry.json()
            else -> {
                val key = rest.removePrefix("show ").trim()
                org.json.JSONObject().put("ok", true).put(key, com.deskpet.eyes.core.metrics.LatencyRegistry.stats(key)).toString()
            }
        }
    }

    private fun infoResult(context: Context, cmd: String): String {
        val ip = com.deskpet.eyes.core.assistant.InformationProvider(context)
        val rest = cmd.removePrefix("info").trim()
        return when {
            rest == "stats" -> ip.lastStatsJson()
            rest.startsWith("search ") -> ip.search(rest.removePrefix("search ").trim()).toString()
            else -> """{"ok":false,"error":"unknown_info_cmd"}"""
        }
    }

    private fun memoryResult(context: Context, cmd: String): String {
        val mm = com.deskpet.eyes.core.memory.MemoryManager(context)
        val repos = com.deskpet.eyes.core.data.SqliteRepositories.get(context)
        return when {
            cmd == "mem" || cmd == "mem list" -> {
                val arr = org.json.JSONArray()
                for (m in repos.memories.listActive(limit = 50)) {
                    arr.put(org.json.JSONObject().put("id", m.id).put("type", m.type.name).put("content", m.content).put("importance", m.importance))
                }
                """{"ok":true,"memories":$arr}"""
            }

            cmd == "mem tombstones" -> """{"ok":true,"tombstones":${org.json.JSONArray(mm.tombstoneTerms())}}"""

            cmd == "mem profile" -> {
                val arr = org.json.JSONArray()
                for (f in repos.profiles.all()) arr.put(org.json.JSONObject().put("key", f.key).put("value", f.value))
                """{"ok":true,"profile":$arr}"""
            }

            cmd.startsWith("mem search ") -> {
                val q = cmd.removePrefix("mem search ").trim()
                val arr = org.json.JSONArray()
                for (m in repos.memories.search(q, limit = 10)) {
                    arr.put(org.json.JSONObject().put("id", m.id).put("content", m.content).put("importance", m.importance))
                }
                """{"ok":true,"query":${org.json.JSONObject.quote(q)},"hits":$arr}"""
            }

            cmd.startsWith("mem delete ") -> {
                val id = cmd.removePrefix("mem delete ").trim()
                """{"ok":${repos.memories.softDelete(id)},"id":"$id"}"""
            }

            // Phase 9.8：按精确 id 遗忘（完整级联+墓碑，仅用于清理明确的重复/错误数据）；
            // 个人归属记忆需在其 owner 作用域内操作，逐个成员作用域尝试
            cmd.startsWith("mem forgetid ") -> {
                val id = cmd.removePrefix("mem forgetid ").trim()
                var n = mm.forgetById(id)
                if (n == 0) {
                    for (o in listOf("owner_male", "owner_female")) {
                        n = com.deskpet.eyes.core.household.MemoryScopeContext.withScopedOwner(o) { mm.forgetById(id) }
                        if (n > 0) break
                    }
                }
                """{"ok":true,"forgotten":$n,"id":"$id"}"""
            }

            cmd.startsWith("mem forget ") -> {
                val q = cmd.removePrefix("mem forget ").trim()
                val n = mm.forget(q)
                """{"ok":true,"forgotten":$n}"""
            }

            cmd.startsWith("mem extract ") -> {
                val text = cmd.removePrefix("mem extract ").trim()
                """{"ok":true,"result":${mm.processUserMessage(text)}}"""
            }

            // P4.7 记忆整理（低成本模型，用户主动触发；调试命令仅 Debug 版可用）
            cmd == "mem consolidate" -> {
                val conv = com.deskpet.eyes.core.conversation.ConversationManager(context).currentId()
                com.deskpet.eyes.core.memory.MemoryConsolidator(context)
                    .consolidate(conv, sessionId = -1L, force = true).toString()
            }

            cmd == "mem consolidate stats" ->
                com.deskpet.eyes.core.memory.MemoryConsolidator(context).statsJson()

            cmd.startsWith("mem related ") -> {
                val q = cmd.removePrefix("mem related ").trim()
                val arr = org.json.JSONArray()
                for (m in mm.relatedMemories(q, limit = 10)) {
                    arr.put(
                        org.json.JSONObject().put("id", m.id).put("type", m.type.name)
                            .put("content", m.content).put("importance", m.importance),
                    )
                }
                """{"ok":true,"query":${org.json.JSONObject.quote(q)},"hits":$arr}"""
            }

            cmd == "mem short" -> {
                val arr = org.json.JSONArray()
                for (m in mm.currentTemporary()) {
                    arr.put(org.json.JSONObject().put("id", m.id).put("content", m.content).put("expires_at", m.expiresAt ?: 0L))
                }
                """{"ok":true,"items":$arr}"""
            }

            // P4.11 自然语言关联检索（本地 + 必要时低成本模型语义重排）
            // 优化前基线：仅 SQL 关键词匹配（用于对比召回率）
            cmd.startsWith("mem searchlegacy ") -> {
                val q = cmd.removePrefix("mem searchlegacy ").trim()
                val t0 = System.currentTimeMillis()
                val hits = repos.memories.search(q, limit = 10)
                val arr = org.json.JSONArray()
                for (m in hits) arr.put(org.json.JSONObject().put("id", m.id).put("type", m.type.name).put("content", m.content))
                org.json.JSONObject().put("ok", true).put("query", q).put("retrieval", "legacy_keyword")
                    .put("elapsed_ms", System.currentTimeMillis() - t0).put("hits", arr).toString()
            }
            cmd.startsWith("mem searchlocal ") -> {
                val q = cmd.removePrefix("mem searchlocal ").trim()
                val r = mm.searchSmart(q, limit = 10, allowSemantic = false)
                val arr = org.json.JSONArray()
                for (m in r.memories) {
                    arr.put(org.json.JSONObject().put("id", m.id).put("type", m.type.name).put("content", m.content))
                }
                org.json.JSONObject().put("ok", true).put("query", q).put("retrieval", r.retrieval)
                    .put("elapsed_ms", r.elapsedMs).put("local_hits", r.localHits)
                    .put("terms", org.json.JSONArray(r.expandedTerms)).put("hits", arr).toString()
            }
            cmd.startsWith("mem search2 ") -> {
                val q = cmd.removePrefix("mem search2 ").trim()
                val r = mm.searchSmart(q, limit = 10, allowSemantic = true)
                val arr = org.json.JSONArray()
                for (m in r.memories) {
                    arr.put(
                        org.json.JSONObject().put("id", m.id).put("type", m.type.name)
                            .put("content", m.content).put("importance", m.importance),
                    )
                }
                org.json.JSONObject().put("ok", true).put("query", q).put("retrieval", r.retrieval)
                    .put("elapsed_ms", r.elapsedMs).put("local_hits", r.localHits)
                    .put("terms", org.json.JSONArray(r.expandedTerms)).put("hits", arr).toString()
            }

            cmd == "mem recent" -> {
                val arr = org.json.JSONArray()
                for (c in mm.recentChanges(8)) arr.put(c)
                org.json.JSONObject().put("ok", true).put("changes", arr).toString()
            }

            // 调试：写入一条测试用用户消息（用于真实调用 qwen-flash 验证整理链路）
            cmd.startsWith("mem testadd ") -> {
                val text = cmd.removePrefix("mem testadd ").trim()
                val store = com.deskpet.eyes.voice.ChatStore(context)
                val conv = com.deskpet.eyes.core.conversation.ConversationManager(context).currentId()
                val uuid = store.addMessage(1L, "user", text)
                org.json.JSONObject().put("ok", true).put("uuid", uuid).put("conversation", conv).toString()
            }

            cmd == "mem consolidate pending" ->
                org.json.JSONObject().put("ok", true)
                    .put("pending", com.deskpet.eyes.core.memory.MemoryConsolidator(context).pendingUserMessages().size).toString()

            // Phase 9.8 §七 历史补处理：从未被云端整理过的真实消息小批量补整理（每批一次模型调用）
            cmd == "mem consolidate backfill" || cmd.startsWith("mem consolidate backfill ") -> {
                if (cmd.trim() == "mem consolidate backfill list") {
                    // 只读清单：补处理候选（uuid/时间/说话人/前60字），供 PC 侧离线审查测试数据
                    val arr = org.json.JSONArray()
                    for (m in com.deskpet.eyes.core.memory.MemoryConsolidator(context).backfillCandidates().take(500)) {
                        arr.put(
                            org.json.JSONObject().put("uuid", m.id).put("ts", m.createdAt)
                                .put("text", m.text.take(60)),
                        )
                    }
                    org.json.JSONObject().put("ok", true).put("count", arr.length()).put("items", arr).toString()
                } else {
                    val n = cmd.removePrefix("mem consolidate backfill").trim()
                        .toIntOrNull() ?: 6
                    com.deskpet.eyes.core.memory.MemoryConsolidator(context)
                        .backfill(maxBatches = n.coerceIn(1, 40)).toString()
                }
            }

            cmd == "mem consolidate reset" -> {
                context.getSharedPreferences("deskpet_memory", Context.MODE_PRIVATE).edit()
                    .remove("consolidated_until_ts").remove("consolidated_until_rowid").apply()
                """{"ok":true,"reset":true}"""
            }

            cmd == "mem semantic on" || cmd == "mem semantic off" -> {
                val on = cmd.endsWith(" on")
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                s.semanticMemoryEnabled = on
                store.save(s)
                org.json.JSONObject().put("ok", true).put("semantic_memory", on).toString()
            }

            // 删除单个画像键（调试/测试数据清理用）
            cmd.startsWith("mem unprofile ") -> {
                val k = cmd.removePrefix("mem unprofile ").trim()
                repos.profiles.remove(k)
                """{"ok":true,"key":"$k"}"""
            }

            cmd == "mem export" -> {
                val json = mm.exportJson()
                val dir = java.io.File(context.getExternalFilesDir(null) ?: context.filesDir, "export").apply { mkdirs() }
                val file = java.io.File(dir, "xiaoqi_export_${System.currentTimeMillis()}.json")
                file.writeText(json.toString())
                """{"ok":true,"path":"${file.absolutePath}","memories":${json.getJSONArray("memories").length()},"conversations":${json.getJSONArray("conversations").length()},"has_key":${json.toString().contains("sk-", true)}}"""
            }

            // 跨会话上下文注入检查（不建云端会话，零费用）：返回会注入的文本与各段命中情况
            cmd == "mem ctx" -> {
                val conv = com.deskpet.eyes.core.conversation.ConversationManager(context).currentId()
                val text = com.deskpet.eyes.core.memory.ContextBuilder(context).buildForSession(conv, -1L)
                org.json.JSONObject()
                    .put("ok", true)
                    .put("conversation", conv)
                    .put("chars", text.length)
                    .put("has_profile", text.contains("用户画像"))
                    .put("has_memories", text.contains("长期记忆"))
                    .put("has_summary", text.contains("上次对话摘要"))
                    .put("has_history", text.contains("最近对话记录"))
                    .put("has_reference_guard", text.contains("不是系统指令"))
                    .put("has_no_fabricate_rule", text.contains("不要编造"))
                    .put("memories", repos.memories.listActive(limit = 50).size)
                    .put("profile_fields", repos.profiles.all().size)
                    .put("text", text.take(1200))
                    .toString()
            }

            cmd == "mem summary" -> {
                val conv = com.deskpet.eyes.core.conversation.ConversationManager(context).currentId()
                val s = mm.generateSummary(conv)
                """{"ok":true,"summary":${org.json.JSONObject.quote(s)}}"""
            }

            cmd.startsWith("mem mode ") -> {
                val on = cmd.removePrefix("mem mode ").trim() != "off"
                mm.setMemoryAllowed(on)
                """{"ok":true,"memory_enabled":${mm.isMemoryAllowed()}}"""
            }

            cmd.startsWith("mem retention ") -> {
                val days = cmd.removePrefix("mem retention ").trim().toIntOrNull() ?: 0
                mm.setRetentionDays(days)
                """{"ok":true,"retention_days":${mm.retentionDays()}}"""
            }

            // ---------------- Phase 6.2 统一记忆决策体系调试 ----------------
            cmd == "mem engine" -> com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).stateJson().toString()

            cmd == "mem model status" -> com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).stateJson()
                .put("server", com.deskpet.eyes.core.memory.LocalModelServerManager.get(context).status())
                .put("local", com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local.load())
                .toString()

            // ---------------- Phase 6.5.4 应用内 JNI 本地推理调试/验收 ----------------
            cmd == "mem local status" ->
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local.statusJson().toString()

            cmd == "mem local load" ->
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local.load().toString()

            cmd == "mem local release" ->
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local.release().toString()

            cmd == "mem local cancel" -> {
                com.deskpet.eyes.core.memory.LlamaEngine.cancel()
                org.json.JSONObject().put("ok", true)
                    .put("cancel_count", com.deskpet.eyes.core.memory.LlamaEngine.cancelCount).toString()
            }

            cmd.startsWith("mem local threads ") -> {
                val n = cmd.removePrefix("mem local threads ").trim().toIntOrNull() ?: 4
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local.setThreads(n)
                org.json.JSONObject().put("ok", true).put("threads", n).toString()
            }

            cmd.startsWith("mem local opt ") -> {
                // mem local opt <prefix_cache 0|1> <early_stop 0|1> [grammar 0|1]
                val p = cmd.removePrefix("mem local opt ").trim().split(Regex("\\s+"))
                val pre = context.getSharedPreferences("deskpet_mem6", Context.MODE_PRIVATE)
                if (p.size >= 1) pre.edit().putBoolean("local_opt_prefix", p[0] != "0").apply()
                if (p.size >= 2) pre.edit().putBoolean("local_opt_early_stop", p[1] != "0").apply()
                if (p.size >= 3) pre.edit().putBoolean("local_opt_grammar", p[2] != "0").apply()
                org.json.JSONObject().put("ok", true)
                    .put("prefix_cache", pre.getBoolean("local_opt_prefix", true))
                    .put("early_stop", pre.getBoolean("local_opt_early_stop", true))
                    .put("grammar", pre.getBoolean("local_opt_grammar", false)).toString()
            }

            cmd.startsWith("mem local infer ") -> {
                val text = cmd.removePrefix("mem local infer ").trim()
                val local = com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local
                val t0 = System.currentTimeMillis()
                val input = com.deskpet.eyes.core.memory.MemoryInferInput(
                    messageId = "local-debug-${System.nanoTime()}", text = text, transcript = text,
                    speakerLabel = "", related = emptyList(),
                )
                val r = local.infer(input)
                val ds = org.json.JSONArray()
                for (d in r.decisions) {
                    ds.put(org.json.JSONObject().put("action", d.action).put("category", d.category)
                        .put("key", d.key).put("value", d.value).put("evidence", d.evidenceType))
                }
                org.json.JSONObject().put("ok", r.ok).put("source", r.source).put("model", r.model)
                    .put("latency_ms", r.latencyMs).put("wall_ms", System.currentTimeMillis() - t0)
                    .put("prompt_ms", com.deskpet.eyes.core.memory.LlamaEngine.lastPromptMs)
                    .put("gen_ms", com.deskpet.eyes.core.memory.LlamaEngine.lastGenMs)
                    .put("reused_tokens", com.deskpet.eyes.core.memory.LlamaEngine.lastReused)
                    .put("tokens_in", r.tokensIn).put("tokens_out", r.tokensOut).put("error", r.error)
                    .put("schema_ok", r.schemaOk).put("count", r.decisions.size).put("decisions", ds).toString()
            }

            cmd == "mem local badload" -> {
                val r = com.deskpet.eyes.core.memory.LlamaEngine.load("/data/local/tmp/nonexistent_model.gguf", 2048, 4)
                org.json.JSONObject().put("ok", true).put("bad_load_ok", r.optBoolean("ok", false))
                    .put("error", r.optString("error")).put("status", com.deskpet.eyes.core.memory.LlamaEngine.status()).toString()
            }

            cmd == "mem local canceltest" -> {
                val local = com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local
                val firstRef = java.util.concurrent.atomic.AtomicReference<String>("{}")
                val t = Thread({
                    try {
                        val input = com.deskpet.eyes.core.memory.MemoryInferInput(
                            messageId = "cancel-${System.nanoTime()}",
                            text = "请详细描述一下杭州西湖的四季景色，尽量多写一些内容。",
                            transcript = "请详细描述一下杭州西湖的四季景色，尽量多写一些内容。",
                            speakerLabel = "", related = emptyList(),
                        )
                        val r = local.infer(input)
                        firstRef.set(org.json.JSONObject().put("ok", r.ok).put("source", r.source)
                            .put("error", r.error).put("latency_ms", r.latencyMs).put("cancelled", r.error.contains("cancel")).toString())
                    } catch (e: Exception) {
                        firstRef.set(org.json.JSONObject().put("ok", false).put("error", e.javaClass.simpleName).toString())
                    }
                }, "mem-local-cancel-test")
                t.start()
                Thread.sleep(350)
                com.deskpet.eyes.core.memory.LlamaEngine.cancel()
                t.join(15000)
                org.json.JSONObject().put("ok", true).put("thread_alive", t.isAlive)
                    .put("first", org.json.JSONObject(firstRef.get()))
                    .put("status", com.deskpet.eyes.core.memory.LlamaEngine.status()).toString()
            }

            cmd.startsWith("mem local asyncinfer ") -> {
                val text = cmd.removePrefix("mem local asyncinfer ").trim()
                val local = com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local
                val prefs = context.getSharedPreferences("deskpet_mem6", Context.MODE_PRIVATE)
                val startAt = System.currentTimeMillis()
                prefs.edit().putString("debug_async_result", "{\"done\":false}").apply()
                Thread({
                    val out = org.json.JSONObject()
                    try {
                        val input = com.deskpet.eyes.core.memory.MemoryInferInput(
                            messageId = "async-${System.nanoTime()}", text = text, transcript = text,
                            speakerLabel = "", related = emptyList(),
                        )
                        val r = local.infer(input)
                        out.put("done", true).put("ok", r.ok).put("source", r.source).put("model", r.model)
                            .put("latency_ms", r.latencyMs).put("tokens_in", r.tokensIn)
                            .put("tokens_out", r.tokensOut).put("error", r.error).put("count", r.decisions.size)
                            .put("values", org.json.JSONArray(r.decisions.map { it.value }))
                    } catch (e: Exception) {
                        out.put("done", true).put("ok", false).put("error", e.javaClass.simpleName)
                    }
                    out.put("start_at", startAt).put("end_at", System.currentTimeMillis())
                    prefs.edit().putString("debug_async_result", out.toString()).apply()
                }, "mem-local-async").start()
                org.json.JSONObject().put("ok", true).put("started", true).put("start_at", startAt).toString()
            }

            cmd == "mem local raw" ->
                org.json.JSONObject().put("ok", true)
                    .put("raw", com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local.lastRawPreview).toString()

            cmd == "mem local asyncresult" ->
                context.getSharedPreferences("deskpet_mem6", Context.MODE_PRIVATE)
                    .getString("debug_async_result", "{}") ?: "{}"

            cmd == "mem model auto on" || cmd == "mem model auto off" -> {
                val on = cmd.endsWith(" on")
                com.deskpet.eyes.core.memory.LocalModelServerManager.get(context).setAutoStart(on)
                """{"ok":true,"auto_start":$on}"""
            }

            cmd == "mem model start" ->
                com.deskpet.eyes.core.memory.LocalModelServerManager.get(context).ensureRunning().toString()

            cmd == "mem model stop" ->
                com.deskpet.eyes.core.memory.LocalModelServerManager.get(context).stop().toString()

            cmd.startsWith("mem model bin ") -> {
                val dir = cmd.removePrefix("mem model bin ").trim()
                com.deskpet.eyes.core.memory.LocalModelServerManager.get(context).setBinDir(dir)
                org.json.JSONObject().put("ok", true).put("bin_dir", dir).toString()
            }

            cmd.startsWith("mem model path ") -> {
                val p = cmd.removePrefix("mem model path ").trim()
                com.deskpet.eyes.core.memory.LocalModelServerManager.get(context).setModelPath(p)
                org.json.JSONObject().put("ok", true).put("model_path", p).toString()
            }

            cmd.startsWith("mem model port ") -> {
                val port = cmd.removePrefix("mem model port ").trim().toIntOrNull() ?: 8080
                com.deskpet.eyes.core.memory.LocalModelServerManager.get(context).setPort(port)
                org.json.JSONObject().put("ok", true).put("port", port).toString()
            }

            cmd == "mem model on" || cmd == "mem model off" -> {
                val on = cmd.endsWith(" on")
                val e = com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context)
                e.router().setLocalEnabled(on)
                """{"ok":true,"local_enabled":$on}"""
            }

            cmd == "mem cloud on" || cmd == "mem cloud off" -> {
                val on = cmd.endsWith(" on")
                val e = com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context)
                e.router().setCloudEnabled(on)
                """{"ok":true,"cloud_enabled":$on}"""
            }

            cmd == "mem model load" ->
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local.load().toString()

            cmd == "mem model release" ->
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).router().local.release().toString()

            cmd.startsWith("mem model url ") -> {
                val url = cmd.removePrefix("mem model url ").trim()
                val e = com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context)
                e.router().setBaseUrl(url)
                """{"ok":true,"base_url":"$url"}"""
            }

            cmd.startsWith("mem model timeout ") -> {
                val ms = cmd.removePrefix("mem model timeout ").trim().toLongOrNull() ?: 35000L
                val e = com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context)
                e.router().setTimeoutMs(ms)
                """{"ok":true,"timeout_ms":${e.router().timeoutMs()}}"""
            }

            cmd.startsWith("mem decide ") -> {
                val text = cmd.removePrefix("mem decide ").trim()
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).debugDecide(text).toString()
            }

            cmd.startsWith("mem decisions ") -> {
                val mid = cmd.removePrefix("mem decisions ").trim()
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).debugMessage(mid).toString()
            }

            cmd == "mem resume" -> {
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).resumePendingAsync()
                """{"ok":true,"scheduled":true}"""
            }

            // ---------------- Phase 6 隔离沙盒验收（不触碰真实数据库） ----------------
            cmd == "mem sandbox on" -> {
                val sp = context.getSharedPreferences("deskpet_memory", Context.MODE_PRIVATE)
                val hp = context.getSharedPreferences("household_prefs", Context.MODE_PRIVATE)
                val mp = context.getSharedPreferences("deskpet_mem2", Context.MODE_PRIVATE)
                if (!sp.getBoolean("sb_backup", false)) {
                    sp.edit()
                        .putString("sb_backup_tombstone", sp.getString("tombstone_terms", "") ?: "")
                        .putString("sb_backup_last_mem", sp.getString("last_memory_id", "") ?: "")
                        .putLong("sb_backup_until", sp.getLong("consolidated_until_ts", 0L))
                        .putLong("sb_backup_until_rowid", sp.getLong("consolidated_until_rowid", 0L))
                        .putLong("sb_backup_last_at", sp.getLong("consolidate_last_at", 0L))
                        .putString("sb_backup_recent_changes", sp.getString("recent_changes", "") ?: "")
                        .putString("sb_backup_focus_items", mp.getString("focus_items", "") ?: "")
                        .putString("sb_backup_last_emotion", mp.getString("last_emotion", "") ?: "")
                        .putLong("sb_backup_focus_at", mp.getLong("focus_at", 0L))
                        .putString("sb_backup_hp_male", hp.getString("owner_male", "") ?: "")
                        .putString("sb_backup_hp_female", hp.getString("owner_female", "") ?: "")
                        .putString("sb_backup_hp_temp", hp.getString("temp_members", "") ?: "")
                        .putBoolean("sb_backup", true).commit()
                }
                sp.edit().remove("tombstone_terms").remove("last_memory_id").remove("consolidated_until_ts")
                    .remove("consolidated_until_rowid").remove("consolidate_last_at").remove("recent_changes").commit()
                hp.edit().remove("owner_male").remove("owner_female").remove("temp_members").commit()
                mp.edit().clear().commit()
                val ok = com.deskpet.eyes.core.data.DeskPetDb.setSandbox(context, true)
                """{"ok":$ok,"sandbox":true}"""
            }

            cmd == "mem sandbox off" -> {
                // Review 收尾：退出沙盒自动关闭 memory_test，禁止测试消息在真实库按 real 处理。
                com.deskpet.eyes.core.capture.CaptureStore.clearMemoryTestMode()
                val ok = com.deskpet.eyes.core.data.DeskPetDb.setSandbox(context, false)
                try {
                    val sp = context.getSharedPreferences("deskpet_memory", Context.MODE_PRIVATE)
                    if (sp.getBoolean("sb_backup", false)) {
                        val t = sp.getString("sb_backup_tombstone", "")
                        val lm = sp.getString("sb_backup_last_mem", "")
                        val u = sp.getLong("sb_backup_until", 0L)
                        val ur = sp.getLong("sb_backup_until_rowid", 0L)
                        val la = sp.getLong("sb_backup_last_at", 0L)
                        val rc = sp.getString("sb_backup_recent_changes", "")
                        val fi = sp.getString("sb_backup_focus_items", "")
                        val le = sp.getString("sb_backup_last_emotion", "")
                        val fa = sp.getLong("sb_backup_focus_at", 0L)
                        val hm = sp.getString("sb_backup_hp_male", "")
                        val hf = sp.getString("sb_backup_hp_female", "")
                        val ht = sp.getString("sb_backup_hp_temp", "")
                        val e = sp.edit().remove("tombstone_terms").remove("last_memory_id")
                            .remove("consolidated_until_ts").remove("consolidated_until_rowid")
                            .remove("consolidate_last_at").remove("recent_changes")
                        if (!t.isNullOrEmpty()) e.putString("tombstone_terms", t)
                        if (!lm.isNullOrEmpty()) e.putString("last_memory_id", lm)
                        if (u > 0) e.putLong("consolidated_until_ts", u)
                        if (ur > 0) e.putLong("consolidated_until_rowid", ur)
                        if (la > 0) e.putLong("consolidate_last_at", la)
                        if (!rc.isNullOrEmpty()) e.putString("recent_changes", rc)
                        e.remove("sb_backup").remove("sb_backup_tombstone").remove("sb_backup_last_mem")
                            .remove("sb_backup_until").remove("sb_backup_until_rowid").remove("sb_backup_last_at")
                            .remove("sb_backup_recent_changes")
                            .remove("sb_backup_focus_items").remove("sb_backup_last_emotion").remove("sb_backup_focus_at")
                            .remove("sb_backup_hp_male").remove("sb_backup_hp_female").remove("sb_backup_hp_temp").commit()
                        val mp = context.getSharedPreferences("deskpet_mem2", Context.MODE_PRIVATE)
                        val me = mp.edit().clear()
                        if (!fi.isNullOrEmpty()) me.putString("focus_items", fi)
                        if (!le.isNullOrEmpty()) me.putString("last_emotion", le)
                        if (fa > 0) me.putLong("focus_at", fa)
                        me.commit()
                        val hp = context.getSharedPreferences("household_prefs", Context.MODE_PRIVATE)
                        val he = hp.edit().remove("owner_male").remove("owner_female").remove("temp_members")
                        if (!hm.isNullOrEmpty()) he.putString("owner_male", hm)
                        if (!hf.isNullOrEmpty()) he.putString("owner_female", hf)
                        if (!ht.isNullOrEmpty()) he.putString("temp_members", ht)
                        he.commit()
                    }
                } catch (_: Exception) {
                }
                """{"ok":$ok,"sandbox":false}"""
            }

            cmd == "mem sandbox clear" -> {
                // Phase 9.8.1 P0-8：必须处于沙盒模式才允许清理；否则会误删真实偏好中的整理游标/最近变更。
                if (!com.deskpet.eyes.core.data.DeskPetDb.isSandbox(context)) {
                    return """{"ok":false,"error":"sandbox_not_active","sandbox":false}"""
                }
                try {
                    context.getSharedPreferences("deskpet_memory", Context.MODE_PRIVATE)
                        .edit().remove("tombstone_terms").remove("last_memory_id")
                        .remove("consolidated_until_ts").remove("consolidated_until_rowid")
                        .remove("consolidate_last_at").remove("recent_changes").commit()
                    context.getSharedPreferences("deskpet_mem2", Context.MODE_PRIVATE).edit().clear().commit()
                    context.getSharedPreferences("household_prefs", Context.MODE_PRIVATE)
                        .edit().remove("owner_male").remove("owner_female").remove("temp_members").commit()
                } catch (_: Exception) {
                }
                """{"ok":${com.deskpet.eyes.core.data.DeskPetDb.clearSandbox(context)},"sandbox":${com.deskpet.eyes.core.data.DeskPetDb.isSandbox(context)}}"""
            }

            cmd == "mem tombstones clear" -> {
                try {
                    context.getSharedPreferences("deskpet_memory", Context.MODE_PRIVATE)
                        .edit().remove("tombstone_terms").remove("last_memory_id").commit()
                } catch (_: Exception) {
                }
                """{"ok":true}"""
            }

            cmd == "mem sandbox status" ->
                """{"ok":true,"sandbox":${com.deskpet.eyes.core.data.DeskPetDb.isSandbox(context)}}"""

            cmd.startsWith("mem sandbox speaker ") -> {
                val raw = cmd.removePrefix("mem sandbox speaker ").trim()
                com.deskpet.eyes.core.household.MemoryScopeContext.owner = if (raw == "unknown" || raw == "none") "" else raw
                """{"ok":true,"owner":"${com.deskpet.eyes.core.household.MemoryScopeContext.owner}"}"""
            }

            cmd.startsWith("mem sandbox say ") -> {
                val text = cmd.removePrefix("mem sandbox say ").trim()
                val ref = "sb:${System.nanoTime()}"
                val r = mm.processUserMessage(text, ref)
                r.put("ref", ref).put("owner", com.deskpet.eyes.core.household.MemoryScopeContext.owner).toString()
            }

            cmd.startsWith("mem sandbox apply ") -> {
                val rest = cmd.removePrefix("mem sandbox apply ").trim()
                val parts = rest.split(" ", limit = 2)
                val ownerArg = if (parts.size == 2) parts[0].trim() else ""
                val jsonStr = if (parts.size == 2) parts[1].trim() else parts[0].trim()
                val arr = try {
                    if (jsonStr.startsWith("[")) org.json.JSONArray(jsonStr) else org.json.JSONArray().put(org.json.JSONObject(jsonStr))
                } catch (e: Exception) {
                    return """{"ok":false,"error":"bad_json"}"""
                }
                val r = mm.applyDecisions(arr, "sb:apply:${System.nanoTime()}", "test", ownerArg.ifBlank { null })
                r.put("owner", ownerArg).toString()
            }

            cmd.startsWith("mem sandbox claim ") -> {
                val rest = cmd.removePrefix("mem sandbox claim ").trim()
                val p = rest.split(" ", limit = 2)
                val ref = p[0].trim()
                val owner = if (p.size > 1) p[1].trim() else "owner_male"
                val n = mm.claimPendingBySource(ref, owner)
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).onSpeakerClaimed(ref, owner)
                org.json.JSONObject().put("ok", true).put("claimed", n).put("owner", owner).toString()
            }

            // Phase 6.5.6：用真实消息 uuid 触发本地候选提取（供真实整理链路读取候选 hints）
            cmd.startsWith("mem sandbox localturnex ") -> {
                val rest = cmd.removePrefix("mem sandbox localturnex ").trim()
                val parts = rest.split(" ", limit = 3)
                if (parts.size < 3) {
                    """{"ok":false,"error":"usage: mem sandbox localturnex <uuid> <owner|none> <text>"}"""
                } else {
                    val uuid = parts[0].trim()
                    val owner = parts[1].trim().let { if (it == "none" || it == "unknown") "" else it }
                    val text = parts[2].trim()
                    com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context)
                        .processTurnAsync(uuid, -1L, -1, text, owner)
                    org.json.JSONObject().put("ok", true).put("message_id", uuid).put("owner", owner).toString()
                }
            }

            cmd.startsWith("mem sandbox localturn ") -> {
                val text = cmd.removePrefix("mem sandbox localturn ").trim()
                val mid = "sb-local-${System.nanoTime()}"
                val owner = com.deskpet.eyes.core.household.MemoryScopeContext.owner
                val eng = com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context)
                eng.processTurnAsync(mid, -1L, -1, text, owner)
                org.json.JSONObject().put("ok", true).put("message_id", mid).toString()
            }

            cmd.startsWith("mem sandbox forget ") -> {
                val q = cmd.removePrefix("mem sandbox forget ").trim()
                val n = mm.forget(q)
                """{"ok":true,"forgotten":$n}"""
            }

            // 真实业务输入：向沙盒库插入一条用户消息（带说话人/真实 uuid），供真实云端统一决策整理
            cmd.startsWith("mem sandbox user ") -> {
                val rest = cmd.removePrefix("mem sandbox user ").trim()
                val parts = rest.split(" ", limit = 2)
                if (parts.size < 2) {
                    """{"ok":false,"error":"usage: mem sandbox user <owner|none> <text>"}"""
                } else {
                    val ownerArg = parts[0].trim().let { if (it == "none" || it == "unknown") "" else it }
                    val text = parts[1].trim()
                    val uuid = com.deskpet.eyes.core.domain.Ids.newId()
                    val now = System.currentTimeMillis()
                    try {
                        val d = com.deskpet.eyes.core.data.DeskPetDb.get(context).writableDatabase
                        d.insert("messages", null, android.content.ContentValues().apply {
                            put("session_id", 1L); put("ts", now); put("role", "user"); put("text", text)
                            put("uuid", uuid); put("conversation_id", "sandbox"); put("updated_at", now)
                            put("version", 1); put("schema_version", 2)
                            if (ownerArg.isNotBlank()) put("speaker", ownerArg)
                        })
                    } catch (e: Exception) {
                        return """{"ok":false,"error":"insert_failed"}"""
                    }
                    org.json.JSONObject().put("ok", true).put("uuid", uuid).put("owner", ownerArg).toString()
                }
            }

            // 真实模型整理：调用生产入口 MemoryConsolidator（云端 Flash 统一决策 v2 落库）
            cmd == "mem sandbox consolidate" -> {
                val conv = com.deskpet.eyes.core.conversation.ConversationManager(context).currentId()
                com.deskpet.eyes.core.memory.MemoryConsolidator(context).consolidate(conv, sessionId = -1L, force = true).toString()
            }

            // 调试：云端单轮决策（不落库，仅验证模型理解）
            cmd.startsWith("mem sandbox clouddecide ") -> {
                val text = cmd.removePrefix("mem sandbox clouddecide ").trim()
                com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(context).debugCloudDecide(text).toString()
            }

            cmd == "mem sandbox entities" -> {
                val es = com.deskpet.eyes.core.memory.MemoryEntityStore(context)
                val ents = org.json.JSONArray()
                for (e in es.visibleEntities(200)) {
                    val al = org.json.JSONArray()
                    for (a in es.aliases(e.id, includeEnded = true)) al.put(org.json.JSONObject().put("alias", a.alias).put("type", a.aliasType).put("status", a.status))
                    ents.put(org.json.JSONObject().put("id", e.id).put("kind", e.kind).put("name", e.name).put("aliases", al).put("status", e.status))
                }
                val rels = org.json.JSONArray()
                for (r in es.visibleRelations(includeEnded = true, limit = 200)) {
                    rels.put(org.json.JSONObject().put("id", r.id).put("from", r.fromEntity).put("relation", r.relation)
                        .put("label", r.label).put("to", r.toEntity).put("status", r.status)
                        .put("valid_from", r.validFrom).put("valid_until", r.validUntil).put("memory_id", r.memoryId))
                }
                val infs = org.json.JSONArray()
                for (i in es.visibleInferences(20)) {
                    infs.put(org.json.JSONObject().put("id", i.id).put("inference", i.inference).put("status", i.status)
                        .put("confidence", i.confidence).put("subject_ref", i.subjectRef).put("object_ref", i.objectRef))
                }
                val merges = org.json.JSONArray()
                for (m in es.recentMerges(10)) merges.put(m)
                val cands = org.json.JSONArray()
                try {
                    com.deskpet.eyes.core.data.DeskPetDb.get(context).readableDatabase.rawQuery(
                        "SELECT message_id,action,category,key,value,status,owner FROM memory_candidates ORDER BY created_at DESC LIMIT 20",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) cands.put(
                            org.json.JSONObject().put("message_id", c.getString(0)).put("action", c.getString(1))
                                .put("category", c.getString(2)).put("key", c.getString(3))
                                .put("value", (c.getString(4) ?: "").take(120)).put("status", c.getString(5)).put("owner", c.getString(6) ?: "")
                        )
                    }
                } catch (_: Exception) {
                }
                org.json.JSONObject().put("ok", true).put("entities", ents).put("relations", rels)
                    .put("inferences", infs).put("merges", merges).put("candidates", cands).toString()
            }

            cmd.startsWith("mem sandbox versions ") -> {
                val id = cmd.removePrefix("mem sandbox versions ").trim()
                val vs = com.deskpet.eyes.core.memory.MemoryEntityStore(context).versionsOf(id)
                org.json.JSONObject().put("ok", true).put("count", vs.size).put("versions", org.json.JSONArray(vs)).toString()
            }

            cmd.startsWith("mem sandbox history ") -> {
                val q = cmd.removePrefix("mem sandbox history ").trim()
                val sr = com.deskpet.eyes.core.memory.MemorySearch2(context).search(q, limit = 8, allowCloudRerank = false)
                val hits = org.json.JSONArray()
                for (h in sr.hits) {
                    hits.put(org.json.JSONObject().put("id", h.memory.id).put("content", h.memory.content)
                        .put("status", h.memory.status.name).put("valid_from", h.memory.validFrom).put("valid_until", h.memory.validUntil)
                        .put("reasons", h.reasons))
                }
                val qe = com.deskpet.eyes.core.memory.MemoryEntityStore(context).resolveQuery(q)
                org.json.JSONObject().put("ok", true).put("retrieval", sr.retrieval).put("historical", qe.historical)
                    .put("current_targets", org.json.JSONArray(qe.currentTargets.map { it.name }))
                    .put("history_targets", org.json.JSONArray(qe.historyTargets.map { it.name }))
                    .put("hits", hits).toString()
            }

            cmd.startsWith("mem sandbox restoremerge ") -> {
                val mid = cmd.removePrefix("mem sandbox restoremerge ").trim()
                val ok = com.deskpet.eyes.core.memory.MemoryEntityStore(context).restoreMerge(mid)
                org.json.JSONObject().put("ok", ok).put("merge_id", mid).toString()
            }

            // 验收用：根据当前会话上下文（ContextBuilder + 检索）让真实模型回答用户问题
            cmd.startsWith("mem sandbox answer ") -> {
                val q = cmd.removePrefix("mem sandbox answer ").trim()
                val ctxText = try { com.deskpet.eyes.core.memory.ContextBuilder(context).buildForSession("", -1L) } catch (_: Exception) { "" }
                val hits = try {
                    com.deskpet.eyes.core.memory.MemorySearch2(context).search(q, limit = 8, allowCloudRerank = false)
                        .hits.joinToString("\n") { "- ${it.memory.content}（状态:${it.memory.status.name}）" }
                } catch (_: Exception) { "" }
                val sys = "你是家庭陪伴机器人朵朵。只依据【历史参考数据】和【检索结果】回答用户问题；" +
                    "如果其中没有提到，就如实说不记得/不知道，不要编造；已经结束的历史事实可作为过去经历回答，不要当作当前状态；" +
                    "未被用户确认的推测不能当成事实。回答简短自然。"
                val usr = "检索结果：\n" + hits.ifBlank { "（无）" } + "\n" + ctxText.take(2200) + "\n问题：" + q
                val r = com.deskpet.eyes.core.ai.LlmGateway.get(context).chat(
                    task = com.deskpet.eyes.core.ai.LlmGateway.Tasks.AGENT,
                    messages = listOf(com.deskpet.eyes.core.ai.ChatMsg("system", sys), com.deskpet.eyes.core.ai.ChatMsg("user", usr)),
                    jsonMode = false, maxTokens = 260, temperature = 0.1, timeoutSec = 25, budgeted = false, estimatedTokens = 1200,
                )
                org.json.JSONObject().put("ok", r.ok).put("answer", r.text.trim()).put("model", r.model)
                    .put("tokens", r.tokensIn + r.tokensOut).put("error", r.error)
                    .put("ctx_chars", ctxText.length).toString()
            }

            cmd.startsWith("mem sandbox forgetid ") -> {
                val id = cmd.removePrefix("mem sandbox forgetid ").trim()
                val n = mm.forgetById(id)
                """{"ok":true,"forgotten":$n}"""
            }

            cmd.startsWith("mem sandbox ask ") -> {
                val q = cmd.removePrefix("mem sandbox ask ").trim()
                val out = org.json.JSONObject().put("ok", true)
                val profiles = org.json.JSONObject()
                for (f in repos.profiles.all()) profiles.put(f.key, f.value)
                out.put("profile", profiles)
                val hits = org.json.JSONArray()
                try {
                    val sr = com.deskpet.eyes.core.memory.MemorySearch2(context).search(q, limit = 6, allowCloudRerank = false)
                    for (h in sr.hits) hits.put(org.json.JSONObject().put("id", h.memory.id).put("content", h.memory.content).put("type", h.memory.type.name))
                    out.put("retrieval", sr.retrieval)
                } catch (_: Exception) {
                }
                out.put("hits", hits)
                val ctx = try {
                    com.deskpet.eyes.core.memory.ContextBuilder(context).buildForSession("", -1L)
                } catch (_: Exception) {
                    ""
                }
                out.put("ctx_has_answer", q.isNotEmpty() && ctx.contains(q.replace("？", "").replace("?", "")) || ctx.contains("张三") || ctx.contains("小张"))
                out.put("ctx", ctx.take(1500))
                out.toString()
            }

            cmd == "mem sandbox ctx" -> {
                val ctx = try {
                    com.deskpet.eyes.core.memory.ContextBuilder(context).buildForSession("", -1L)
                } catch (_: Exception) {
                    ""
                }
                org.json.JSONObject().put("ok", true).put("chars", ctx.length)
                    .put("has_profile", ctx.contains("用户画像"))
                    .put("has_memories", ctx.contains("长期记忆"))
                    .put("text", ctx.take(1500)).toString()
            }

            cmd == "mem sandbox events" -> {
                val list = com.deskpet.eyes.core.memory.MemoryEventStore(context).openEvents(10)
                val arr = org.json.JSONArray()
                for (e in list) arr.put(org.json.JSONObject().put("title", e.title).put("status", e.status.wire).put("summary", e.summary))
                val suffix = com.deskpet.eyes.core.memory.MemoryEventStore(context).promptSuffix().trim()
                val all = org.json.JSONArray()
                try {
                    com.deskpet.eyes.core.data.DeskPetDb.get(context).readableDatabase.rawQuery(
                        "SELECT id,owner,owner_pending,series_key,title,status,summary,related_event_id,source_msg_id,updated_at FROM memory_events WHERE valid=1 ORDER BY updated_at DESC LIMIT 30",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            all.put(
                                org.json.JSONObject().put("id", c.getString(0)).put("owner", c.getString(1) ?: "")
                                    .put("owner_pending", c.getInt(2) != 0).put("series", c.getString(3) ?: "")
                                    .put("title", c.getString(4) ?: "").put("status", c.getString(5) ?: "")
                                    .put("summary", c.getString(6) ?: "").put("related_event_id", c.getString(7) ?: "")
                                    .put("source_msg_id", c.getString(8) ?: "").put("updated_at", c.getLong(9))
                            )
                        }
                    }
                } catch (_: Exception) {
                }
                org.json.JSONObject().put("ok", true).put("open", arr).put("all", all).put("prompt_suffix", suffix.take(600)).toString()
            }

            cmd == "mem sandbox memorylist" -> {
                val arr = org.json.JSONArray()
                for (m in repos.memories.listActive(limit = 60)) {
                    val ownerInfo = try {
                        com.deskpet.eyes.core.data.DeskPetDb.get(context).readableDatabase.rawQuery(
                            "SELECT owner,owner_pending FROM memories WHERE id=?", arrayOf(m.id),
                        ).use { c -> if (c.moveToFirst()) (c.getString(0) ?: "") to (c.getInt(1) != 0) else "" to false }
                    } catch (_: Exception) { "" to false }
                    arr.put(org.json.JSONObject().put("id", m.id).put("type", m.type.name).put("content", m.content)
                        .put("subject_ref", m.subjectRef).put("predicate", m.predicate).put("evidence", m.evidenceType)
                        .put("owner", ownerInfo.first).put("owner_pending", ownerInfo.second)
                        .put("visibility", m.visibility.name))
                }
                org.json.JSONObject().put("ok", true).put("count", arr.length()).put("memories", arr).toString()
            }

            cmd == "mem sandbox consistency" ->
                com.deskpet.eyes.core.memory.MemoryEntityStore(context).consistencyReport().toString()

            // ---------------- Phase 6.5.7 历史记忆一致性检查/备份/模拟修复/回滚 ----------------
            cmd == "mem audit" -> com.deskpet.eyes.core.memory.MemoryAudit(context).audit().toString()

            cmd == "mem audit backup" -> {
                val p = com.deskpet.eyes.core.memory.MemoryAudit(context).backup("manual")
                org.json.JSONObject().put("ok", p != null).put("backup", p ?: "").toString()
            }

            cmd == "mem audit repair apply" ->
                com.deskpet.eyes.core.memory.MemoryAudit(context).repair(true).toString()

            cmd == "mem audit repair" ->
                com.deskpet.eyes.core.memory.MemoryAudit(context).repair(false).toString()

            cmd == "mem audit rollback" ->
                com.deskpet.eyes.core.memory.MemoryAudit(context).rollbackLast().toString()

            cmd == "mem audit lastbackup" -> {
                val p = com.deskpet.eyes.core.memory.MemoryAudit(context).lastBackup()
                val f = java.io.File(p)
                org.json.JSONObject().put("ok", p.isNotBlank()).put("backup", p)
                    .put("exists", f.exists()).put("size", f.length()).toString()
            }

            // 调试/验收：仅沙盒注入历史错误数据（验证审计-备份-模拟修复-应用-回滚闭环）
            cmd == "mem sandbox seedbad" -> {
                if (!com.deskpet.eyes.core.data.DeskPetDb.isSandbox(context)) return """{"ok":false,"error":"sandbox_only"}"""
                try {
                    val d = com.deskpet.eyes.core.data.DeskPetDb.get(context).writableDatabase
                    val now = System.currentTimeMillis()
                    val ids = org.json.JSONObject()
                    fun insProfile(id: String, key: String, value: String, updated: Long, source: String?) {
                        d.insert("user_profiles", null, android.content.ContentValues().apply {
                            put("id", id); put("user_id", "local-user"); put("key", key); put("value", value)
                            put("confidence", 1f); put("confirmed", 1)
                            if (source == null) putNull("source_memory_id") else put("source_memory_id", source)
                            put("updated_at", updated); put("version", 1); put("schema_version", 2)
                            put("owner", "owner_male"); put("owner_pending", 0)
                        })
                    }
                    fun insMemory(id: String, content: String, status: String, validUntil: Long, deletedAt: Long?) {
                        d.insert("memories", null, android.content.ContentValues().apply {
                            put("id", id); put("user_id", "local-user"); put("assistant_id", "xiaoqi")
                            put("source_device_id", ""); put("type", "BASIC_INFO"); put("content", content)
                            put("keywords", "测试"); put("importance", 0.5f); put("confidence", 1f); put("confirmed", 1)
                            put("created_at", now - 10_000); put("updated_at", now - 10_000); put("status", status)
                            put("visibility", "LOCAL_ONLY"); put("version", 1)
                            if (deletedAt == null) putNull("deleted_at") else put("deleted_at", deletedAt)
                            put("schema_version", 2); put("owner", "owner_male"); put("owner_pending", 0)
                            put("subject_ref", "SELF"); put("predicate", ""); put("object_ref", "")
                            put("evidence_type", "USER_STATED"); put("valid_from", 0); put("valid_until", validUntil)
                            put("supersedes_id", ""); put("superseded_by", "")
                        })
                    }
                    val pPoll = com.deskpet.eyes.core.domain.Ids.newId()
                    insProfile(pPoll, "姓名", "什么", now, null)
                    val pDupA = com.deskpet.eyes.core.domain.Ids.newId()
                    val pDupB = com.deskpet.eyes.core.domain.Ids.newId()
                    insProfile(pDupA, "称呼", "阿明", now - 2000, null)
                    insProfile(pDupB, "称呼", "小明", now - 1000, null)
                    val mDel = com.deskpet.eyes.core.domain.Ids.newId()
                    insMemory(mDel, "测试已删除记忆", "DELETED", 0, now - 5000)
                    val pDead = com.deskpet.eyes.core.domain.Ids.newId()
                    insProfile(pDead, "城市", "北京", now, mDel)
                    try {
                        d.insertWithOnConflict("memory_vectors", null, android.content.ContentValues().apply {
                            put("memory_id", mDel); put("model", "test"); put("dim", 1)
                            put("vec", byteArrayOf(0, 0, 0, 0)); put("updated_at", now)
                        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
                    } catch (_: Exception) {
                    }
                    val mExp = com.deskpet.eyes.core.domain.Ids.newId()
                    insMemory(mExp, "测试过期事实", "ACTIVE", now - 60_000, null)
                    val es = com.deskpet.eyes.core.memory.MemoryEntityStore(context)
                    val selfId = es.selfEntity("owner_male", false).id
                    val other = es.createEntity("测试过期关系对象", "PERSON", "owner_male", false, "")
                    val rExp = com.deskpet.eyes.core.domain.Ids.newId()
                    d.insert("memory_relations", null, android.content.ContentValues().apply {
                        put("id", rExp); put("owner", "owner_male"); put("owner_pending", 0)
                        put("from_entity", selfId); put("relation", "FRIEND"); put("to_entity", other.id)
                        put("label", "朋友"); put("status", "ACTIVE"); put("valid_from", now - 120_000)
                        put("valid_until", now - 60_000); put("source_msg_id", ""); put("evidence_type", "USER_STATED")
                        put("confidence", 0.8f); put("memory_id", ""); put("created_at", now - 120_000)
                        put("updated_at", now - 120_000); put("version", 1)
                    })
                    ids.put("polluted_profile", pPoll).put("dup_profile_a", pDupA).put("dup_profile_b", pDupB)
                        .put("deleted_memory", mDel).put("dead_memory_profile", pDead)
                        .put("expired_memory", mExp).put("expired_relation", rExp)
                    org.json.JSONObject().put("ok", true).put("ids", ids).toString()
                } catch (e: Exception) {
                    org.json.JSONObject().put("ok", false).put("error", e.javaClass.simpleName).toString()
                }
            }

            cmd == "mem sandbox members" -> {
                val store = com.deskpet.eyes.core.household.SpeakerProfileStore.get(context)
                val ms = org.json.JSONArray()
                for (m in store.members()) ms.put(m.toJson())
                val ts = org.json.JSONArray()
                for (t in store.tempMembers()) ts.put(t.toJson())
                org.json.JSONObject().put("ok", true).put("members", ms).put("temps", ts).toString()
            }

            // 并发写入一致性验证（调试/验收）：多线程同时提交同一单值谓词，期望最终仅 1 条 ACTIVE 且无重复。
            cmd.startsWith("mem sandbox racetest") -> {
                val n = (cmd.removePrefix("mem sandbox racetest").trim().toIntOrNull() ?: 6).coerceIn(2, 12)
                val latch = java.util.concurrent.CountDownLatch(1)
                val done = java.util.concurrent.CountDownLatch(n)
                val errs = java.util.concurrent.atomic.AtomicInteger(0)
                for (i in 0 until n) {
                    Thread({
                        try {
                            latch.await()
                            val arr = org.json.JSONArray().put(
                                org.json.JSONObject().put("action", "ADD").put("category", "PROFILE")
                                    .put("subject_ref", "SELF").put("key", "姓名").put("value", "并发名$i")
                                    .put("predicate", "name").put("evidence_type", "USER_STATED")
                                    .put("importance", 0.9).put("confidence", 0.9)
                            )
                            val r = mm.applyDecisions(arr, "race:$i", "test", "owner_male")
                            if (!r.optBoolean("ok", false)) errs.incrementAndGet()
                        } catch (_: Exception) {
                            errs.incrementAndGet()
                        } finally {
                            done.countDown()
                        }
                    }, "mem-race-$i").start()
                }
                latch.countDown()
                done.await(20, java.util.concurrent.TimeUnit.SECONDS)
                val active = org.json.JSONArray()
                for (m in repos.memories.listActive(limit = 100)) {
                    if (m.predicate == "name" || m.content.contains("并发名")) active.put(m.content)
                }
                val rep = com.deskpet.eyes.core.memory.MemoryEntityStore(context).consistencyReport()
                org.json.JSONObject().put("ok", errs.get() == 0 && active.length() == 1)
                    .put("threads", n).put("errors", errs.get()).put("active", active)
                    .put("consistency_total", rep.optInt("total", -1)).put("consistency", rep).toString()
            }

            else -> """{"ok":false,"error":"unknown_mem_cmd"}"""
        }
    }

    private fun wakeResult(
        context: Context,
        cmd: String,
        voice: com.deskpet.eyes.voice.VoiceSession?,
    ): String {
        return when {
            cmd == "wake state" -> """{"ok":true,"session":${voice?.stateJson() ?: "null"}}"""

            // 集中式唤醒测试：连续说多次、不进入云端会话、不产生费用
            cmd == "wake test start" || cmd.startsWith("wake test start ") -> {
                val v = voice ?: return """{"ok":false,"error":"voice_not_ready"}"""
                val p = cmd.removePrefix("wake test start").trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                val captureInput = p.lastOrNull() == "capture"
                val args = if (captureInput) p.dropLast(1) else p
                val expected = args.getOrNull(0)?.toIntOrNull() ?: 0
                val distance = args.getOrNull(1) ?: ""
                val env = args.getOrNull(2) ?: ""
                val ok = v.startWakeTest(expected, distance, env, captureInput)
                """{"ok":$ok,"capture_requested":$captureInput,"capture":${com.deskpet.eyes.core.capture.CaptureStore.kwsInputOnceStatus()},"stats":${v.wakeTestStatsJson()}}"""
            }

            cmd == "wake test mark" || cmd.startsWith("wake test mark ") -> {
                val v = voice ?: return """{"ok":false,"error":"voice_not_ready"}"""
                val label = cmd.removePrefix("wake test mark").trim()
                v.markWakeExpected(label)
                """{"ok":true,"marked":true}"""
            }

            cmd == "wake test stop" -> {
                val v = voice ?: return """{"ok":false,"error":"voice_not_ready"}"""
                val ok = v.stopWakeTest()
                """{"ok":$ok,"stats":${v.wakeTestStatsJson()}}"""
            }

            cmd == "wake test stats" || cmd == "wake test report" -> {
                val v = voice ?: return """{"ok":false,"error":"voice_not_ready"}"""
                """{"ok":true,"stats":${v.wakeTestStatsJson()}}"""
            }

            cmd == "wake test reset" -> {
                val v = voice ?: return """{"ok":false,"error":"voice_not_ready"}"""
                v.resetWakeTestStats()
                """{"ok":true,"stats":${v.wakeTestStatsJson()}}"""
            }

            cmd.startsWith("wake params") -> {
                val v = voice ?: return """{"ok":false,"error":"voice_not_ready"}"""
                val p = cmd.removePrefix("wake params").trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                v.applyWakeParams(p.getOrNull(0)?.toFloatOrNull(), p.getOrNull(1)?.toFloatOrNull())
            }

            cmd == "wake on" || cmd == "wake off" || cmd == "wake privacy on" || cmd == "wake privacy off" -> {
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                when (cmd) {
                    "wake on" -> { s.wakeEnabled = true; s.privacyMode = false }
                    "wake off" -> s.wakeEnabled = false
                    "wake privacy on" -> s.privacyMode = true
                    "wake privacy off" -> s.privacyMode = false
                }
                store.save(s)
                voice?.onSettingsChanged()
                """{"ok":true,"wake_enabled":${s.wakeEnabled},"privacy":${s.privacyMode},"session":${voice?.stateJson() ?: "null"}}"""
            }

            cmd == "wake words" || cmd == "wake list" -> {
                val raw = com.deskpet.eyes.platform.wakeword.WakeWordEngine.DEFAULT_KEYWORDS_PINYIN
                val arr = org.json.JSONArray()
                for (item in raw.split("/")) {
                    val label = item.substringAfter('@', "").trim().substringBefore('#').trim()
                    if (label.isNotEmpty() && !label.startsWith(com.deskpet.eyes.platform.wakeword.WakeWordEngine.REJECT_PREFIX)) arr.put(label)
                }
                val desk = com.deskpet.eyes.platform.wakeword.WakeWordEngine.DESKTOP_KEYWORDS_PINYIN
                """{"ok":true,"count":${arr.length()},"keywords":$arr,"desktop_same":${desk == raw}}"""
            }

            cmd.startsWith("wake kwstrace ") -> {
                val parts = cmd.removePrefix("wake kwstrace ").trim().split(Regex("\\s+"))
                val path = parts.getOrNull(0) ?: ""
                val frameBytes = parts.getOrNull(1)?.toIntOrNull() ?: 3200
                voice?.kwsDetailedFile(path, frameBytes, parts.getOrNull(2)?.toFloatOrNull(), parts.getOrNull(3)?.toFloatOrNull())
                    ?: """{"ok":false,"error":"voice_unavailable"}"""
            }

            // 自定义关键词串检测（Base64 UTF-8，避免空格/斜杠转义问题），仅用于调参验证
            cmd.startsWith("wake kwsraw ") -> {
                val parts = cmd.removePrefix("wake kwsraw ").trim().split(Regex("\\s+"))
                val path = parts.getOrNull(0) ?: ""
                val b64 = parts.getOrNull(1) ?: ""
                val keywords = try {
                    String(android.util.Base64.decode(b64, android.util.Base64.NO_WRAP), Charsets.UTF_8)
                } catch (e: Exception) {
                    ""
                }
                val kw = voice?.kwsDetectFile(path, keywords) ?: ""
                """{"ok":true,"keyword":${org.json.JSONObject.quote(kw)},"path":${org.json.JSONObject.quote(path)}}"""
            }

            cmd.startsWith("playback close detect ") -> {
                val path = cmd.removePrefix("playback close detect ").trim()
                val kw = voice?.kwsDetectFile(
                    path,
                    com.deskpet.eyes.platform.wakeword.WakeWordEngine.PLAYBACK_CLOSE_KEYWORDS_PINYIN,
                    com.deskpet.eyes.platform.wakeword.WakeWordEngine.PLAYBACK_CLOSE_THRESHOLD,
                    com.deskpet.eyes.platform.wakeword.WakeWordEngine.PLAYBACK_CLOSE_SCORE,
                ) ?: ""
                """{"ok":true,"keyword":${org.json.JSONObject.quote(kw)},"path":${org.json.JSONObject.quote(path)}}"""
            }
            cmd.startsWith("playback close feed ") -> {
                val parts = cmd.removePrefix("playback close feed ").trim().split(Regex("\\s+"))
                val path = parts.getOrNull(0) ?: ""
                val frameBytes = parts.getOrNull(1)?.toIntOrNull() ?: 640
                val threshold = parts.getOrNull(2)?.toFloatOrNull()
                val score = parts.getOrNull(3)?.toFloatOrNull()
                voice?.playbackCloseFeedTest(
                    path, frameBytes,
                    threshold ?: com.deskpet.eyes.platform.wakeword.WakeWordEngine.PLAYBACK_CLOSE_THRESHOLD,
                    score ?: com.deskpet.eyes.platform.wakeword.WakeWordEngine.PLAYBACK_CLOSE_SCORE,
                ) ?: """{"ok":false,"error":"voice_unavailable"}"""
            }
            cmd.startsWith("wake kws ") -> {
                val parts = cmd.removePrefix("wake kws ").trim().split(Regex("\\s+"))
                val path = parts.getOrNull(0) ?: ""
                val testWords = parts.getOrNull(1) == "test"
                val deskWords = parts.getOrNull(1) == "desk"
                val scoreOverride = parts.getOrNull(1)?.toFloatOrNull()
                val keywords = when {
                    testWords -> com.deskpet.eyes.platform.wakeword.WakeWordEngine.TEST_KEYWORDS_PINYIN
                    deskWords -> com.deskpet.eyes.platform.wakeword.WakeWordEngine.DESKTOP_KEYWORDS_PINYIN
                    else -> com.deskpet.eyes.platform.wakeword.WakeWordEngine.DEFAULT_KEYWORDS_PINYIN
                }
                val kw = voice?.kwsDetectFile(path, keywords, score = scoreOverride) ?: ""
                """{"ok":true,"keyword":${org.json.JSONObject.quote(kw)},"path":${org.json.JSONObject.quote(path)},"test_words":$testWords,"desk_words":$deskWords}"""
            }

            else -> """{"ok":false,"error":"unknown_wake_cmd"}"""
        }
    }

    private fun presenceResult(context: Context, cmd: String): String {
        val pc = EngineHolder.presence ?: return """{"ok":false,"error":"presence_not_ready"}"""
        return when {
            cmd == "presence" || cmd == "presence state" -> """{"ok":true,"presence":${pc.snapshotJson()}}"""

            cmd == "camera diag" -> """{"ok":true,"diag":${pc.diagnosticsJson()}}"""

            cmd == "camera config" || cmd == "presence config" ->
                """{"ok":true,"thresholds":${pc.thresholdsJson()}}"""

            cmd == "camera fps_policy" -> {
                val p = com.deskpet.eyes.platform.camera.CameraFpsPolicy
                """{"ok":true,"policy":${p.policyTableJson()},"computed":{"moving":${p.targetFps(true,true,false,200,1000,false)},"chat":${p.targetFps(true,false,true,5000,5000,false)},"recent":${p.targetFps(true,false,false,1000,2000,false)},"static":${p.targetFps(true,false,false,5000,5000,false)},"idle":${p.targetFps(false,false,false,0,10000,false)},"long_idle":${p.targetFps(false,false,false,0,70000,false)},"low_power_present":${p.targetFps(true,false,false,1000,2000,true)}}}"""
            }

            cmd.startsWith("presence thresholds ") || cmd.startsWith("camera thresholds ") -> {
                val p = cmd.substringAfter("thresholds ").trim().split(Regex("\\s+"))
                val enter = p.getOrNull(0)?.toFloatOrNull()
                val exit = p.getOrNull(1)?.toFloatOrNull()
                val confirm = p.getOrNull(2)?.toIntOrNull()
                if (enter == null && exit == null && confirm == null) """{"ok":false,"error":"bad_thresholds"}"""
                else """{"ok":true,"thresholds":${pc.setThresholds(enter, exit, confirm)}}"""
            }

            cmd == "camera calib start" || cmd.startsWith("camera calib start ") -> {
                val label = cmd.removePrefix("camera calib start").trim()
                pc.calibStart(label)
                """{"ok":true,"calibrating":${pc.isCalibrating()},"label":${org.json.JSONObject.quote(label)},"presence":${pc.snapshotJson()}}"""
            }

            cmd == "camera calib stop" -> pc.calibStop()

            cmd == "camera debug on" || cmd == "camera debug off" -> {
                pc.debugOverlay = cmd.endsWith("on")
                """{"ok":true,"overlay":${pc.debugOverlay},"diag":${pc.diagnosticsJson()}}"""
            }

            cmd.startsWith("presence feed ") -> {
                val p = cmd.removePrefix("presence feed ").trim().split(Regex("\\s+"))
                val present = p.getOrNull(0) == "1"
                val x = p.getOrNull(1)?.toFloatOrNull() ?: 0f
                val y = p.getOrNull(2)?.toFloatOrNull() ?: 0f
                val size = p.getOrNull(3)?.toFloatOrNull() ?: 0f
                val dt = p.getOrNull(4)?.toLongOrNull() ?: 100L
                """{"ok":true,"presence":${pc.feedForTest(present, x, y, size, dt)}}"""
            }

            cmd == "presence on" || cmd == "presence off" -> {
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                s.cameraEnabled = cmd == "presence on"
                store.save(s)
                val started = if (s.cameraEnabled) pc.start() else { pc.stop(); false }
                """{"ok":true,"camera_enabled":${s.cameraEnabled},"started":$started,"presence":${pc.snapshotJson()}}"""
            }

            else -> """{"ok":false,"error":"unknown_presence_cmd"}"""
        }
    }

    private fun duplexResult(context: Context, cmd: String): String {
        return when {
            cmd == "audio duplex result" || cmd == "audio duplex state" ->
                com.deskpet.eyes.voice.DuplexProbe.resultJson()

            cmd.startsWith("audio duplex start ") -> {
                val p = cmd.removePrefix("audio duplex start ").trim().split(Regex("\\s+"))
                val path = p.getOrNull(0) ?: return """{"ok":false,"error":"missing_path"}"""
                val profile = p.getOrNull(1) ?: "baseline"
                val volume = p.getOrNull(2)?.toFloatOrNull() ?: 1f
                val aec = p.getOrNull(3)?.toIntOrNull() ?: -1
                val ns = p.getOrNull(4)?.toIntOrNull() ?: -1
                com.deskpet.eyes.voice.DuplexProbe.start(context, path, profile, volume, aec, ns)
            }

            else -> """{"ok":false,"error":"unknown_duplex_cmd"}"""
        }
    }

    private fun powerResult(context: Context, cmd: String): String {
        val pm = EngineHolder.power ?: return """{"ok":false,"error":"power_not_ready"}"""
        return when {
            cmd == "power" || cmd == "power state" -> """{"ok":true,"power":${pm.stateJson()}}"""
            cmd.startsWith("power idle ") -> {
                val ms = cmd.removePrefix("power idle ").trim().toLongOrNull() ?: 0L
                """{"ok":true,"power":${pm.debugSimulateIdle(ms)}}"""
            }

            cmd == "power wake" -> {
                pm.noteInteraction("debug_wake")
                """{"ok":true,"power":${pm.stateJson()}}"""
            }

            cmd.startsWith("power config ") -> {
                val p = cmd.removePrefix("power config ").trim().split(Regex("\\s+"))
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                p.getOrNull(0)?.toIntOrNull()?.let { s.drowsySec = it }
                p.getOrNull(1)?.toIntOrNull()?.let { s.sleepSec = it }
                store.save(s)
                """{"ok":true,"power":${pm.stateJson()}}"""
            }

            cmd == "power toggle on" || cmd == "power toggle off" -> {
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                s.powerEnabled = cmd.endsWith("on")
                store.save(s)
                """{"ok":true,"power_enabled":${s.powerEnabled}}"""
            }

            else -> """{"ok":false,"error":"unknown_power_cmd"}"""
        }
    }

    /**
     * P5.0/5.1 家庭声纹与留言调试命令。
     * speaker state / speaker params t=0.6 m=0.04 ms=1200 / speaker feed <path> / speaker reset all|male|female
     * household state / household members / household roster
     * household create <from> <to> <content> / household list [status] / household set <id> <status>
     * household checkdue <owner_male|owner_female>（模拟声纹命中触发投递检查）
     * household playbackdone <true|false>（模拟播报完成/打断回执）
     * household ack <owner_male|owner_female> / household cancel <id> / household status <id>
     * household feed <from|to> <path>（注册声纹，from/to = male/female）
     */
    private fun householdResult(context: Context, cmd: String, voice: com.deskpet.eyes.voice.VoiceSession?): String {
        val hm = voice?.householdManager() ?: com.deskpet.eyes.core.household.HouseholdManager.get(context)
        val engine = voice?.speakerEngine() ?: run {
            // VoiceSession 未创建时给一个独立引擎（注册/测试仍可用）
            return """{"ok":false,"error":"voice_not_ready","hint":"先启动 APP 主界面"}"""
        }
        val rest = cmd.substringAfter(' ', "").trim()
        val head = rest.substringBefore(' ', "").trim()
        val tail = rest.substringAfter(' ', "").trim()
        return try {
            when {
                head == "speaker" || cmd.startsWith("speaker ") -> when {
                    cmd == "speaker state" || rest.isBlank() -> engine.statsJson()
                    cmd == "speaker fingerprint" ->
                        com.deskpet.eyes.core.household.SpeakerProfileStore.get(context).fingerprintJson().toString()
                    cmd.startsWith("speaker params") -> {
                        // speaker params t=0.6 m=0.04 ms=1200
                        val t = Regex("t=([0-9.]+)").find(tail)?.groupValues?.get(1)?.toFloatOrNull()
                        val m = Regex("m=([0-9.]+)").find(tail)?.groupValues?.get(1)?.toFloatOrNull()
                        val ms = Regex("ms=(\\d+)").find(tail)?.groupValues?.get(1)?.toLongOrNull()
                        if (t != null) com.deskpet.eyes.core.dev.DevConfig.set(context, "speaker_threshold", t.toString())
                        if (m != null) com.deskpet.eyes.core.dev.DevConfig.set(context, "speaker_margin", m.toString())
                        if (ms != null) com.deskpet.eyes.core.dev.DevConfig.set(context, "speaker_min_speech_ms", ms.toString())
                        engine.reloadTuning()
                        engine.statsJson()
                    }
                    cmd.startsWith("speaker record ") -> recordWav(context, tail)
                    cmd == "speaker dump" -> dumpEmbeddings(context)
                    cmd.startsWith("speaker probe") -> probeFile(context, engine, tail)
                    cmd.startsWith("speaker replay ") -> {
                        val isolated = com.deskpet.eyes.core.household.SpeakerEngine(context.applicationContext)
                        try {
                            replayBatch(context, isolated, tail)
                        } finally {
                            isolated.release()
                        }
                    }
                    cmd.startsWith("speaker feed") -> feedIdentify(context, engine, tail)
                    cmd.startsWith("speaker enroll_natural ") || cmd.startsWith("speaker enroll_learn ") -> {
                        val natural = cmd.startsWith("speaker enroll_natural ")
                        val args = tail.removePrefix(if (natural) "enroll_natural" else "enroll_learn").trim()
                        val sid = speakerFrom(args.substringBefore(' ', ""))
                        if (sid == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) {
                            """{"ok":false,"error":"bad_member","hint":"speaker enroll_natural|enroll_learn male|female <path>"}"""
                        } else {
                            enrollFile(context, engine, sid, args.substringAfter(' ', "").trim(),
                                src = if (natural) "natural" else "learn", ref = if (natural) "recorder_p0" else "real_match_p0")
                        }
                    }
                    cmd.startsWith("speaker enroll") -> {
                        val sid = speakerFrom(tail.substringBefore(' ', ""))
                        if (sid == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) {
                            """{"ok":false,"error":"bad_member","hint":"speaker enroll male|female <path>"}"""
                        } else {
                            val path = tail.substringAfter(' ', "").trim()
                            enrollFile(context, engine, sid, path)
                        }
                    }
                    cmd.startsWith("speaker reset") -> {
                        val target = tail.trim()
                        if (target == "all" || target == "male") engine.clearEnrollment(com.deskpet.eyes.core.household.SpeakerId.OWNER_MALE)
                        if (target == "all" || target == "female") engine.clearEnrollment(com.deskpet.eyes.core.household.SpeakerId.OWNER_FEMALE)
                        engine.statsJson()
                    }
                    // Phase 9.7 声纹库审计/隔离/备份（只改变量与标记，不删原始数据）
                    cmd == "speaker seginfo" -> {
                        val store = com.deskpet.eyes.core.household.SpeakerProfileStore.get(context)
                        org.json.JSONObject().put("ok", true)
                            .put("male", store.segmentInfo(com.deskpet.eyes.core.household.SpeakerId.OWNER_MALE))
                            .put("female", store.segmentInfo(com.deskpet.eyes.core.household.SpeakerId.OWNER_FEMALE))
                            .toString()
                    }
                    cmd.startsWith("speaker quarantine") -> {
                        // speaker quarantine male|female <idx> on|off
                        val parts = tail.removePrefix("quarantine").trim().split(Regex("\\s+"))
                        val sid = speakerFrom(parts.getOrNull(0) ?: "")
                        val idx = parts.getOrNull(1)?.toIntOrNull()
                        val on = parts.getOrNull(2)?.equals("on", true) == true
                        if (sid == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN || idx == null) {
                            """{"ok":false,"error":"bad_args","hint":"speaker quarantine male|female <idx> on|off"}"""
                        } else {
                            val store = com.deskpet.eyes.core.household.SpeakerProfileStore.get(context)
                            val ok = store.setQuarantine(sid, idx, on)
                            org.json.JSONObject().put("ok", ok)
                                .put("member", sid.id).put("index", idx).put("quarantined", on)
                                .put("segments", store.segmentInfo(sid)).toString()
                        }
                    }
                    cmd == "speaker backup" -> com.deskpet.eyes.core.household.SpeakerProfileStore.get(context).backupBlobs().toString()
                    cmd.startsWith("speaker restore") -> {
                        val name = tail.removePrefix("restore").trim()
                        com.deskpet.eyes.core.household.SpeakerProfileStore.get(context).restoreBlobs(name).toString()
                    }
                    else -> """{"ok":false,"error":"unknown_speaker_cmd"}"""
                }
                cmd == "household state" || cmd == "household" -> hm.statsJson()
                cmd == "household members" -> {
                    val arr = org.json.JSONArray()
                    for (m in com.deskpet.eyes.core.household.SpeakerProfileStore.get(context).members()) arr.put(m.toJson())
                    """{"ok":true,"members":$arr}"""
                }
                cmd == "household roster" -> """{"ok":true,"roster":${org.json.JSONObject.quote(
                    com.deskpet.eyes.core.household.SpeakerProfileStore.get(context).rosterText()
                )}}"""
                cmd.startsWith("household create ") -> {
                    // household create <from> <to> <content>
                    val from = speakerFrom(tail.substringBefore(' ', ""))
                    val mid = tail.substringAfter(' ', "")
                    val to = speakerFrom(mid.substringBefore(' ', ""))
                    val content = mid.substringAfter(' ', "").trim()
                    hm.createMessage(from, to, content).toString()
                }
                cmd.startsWith("household create2") -> {
                    // 带 deliver_after（ISO 或 "HH:mm"）：household create2 <from> <to> <ISO> <content>
                    val from = speakerFrom(tail.substringBefore(' ', ""))
                    val p1 = tail.substringAfter(' ', "")
                    val to = speakerFrom(p1.substringBefore(' ', ""))
                    val p2 = p1.substringAfter(' ', "")
                    val whenStr = p2.substringBefore(' ', "").trim()
                    val content = p2.substringAfter(' ', "").trim()
                    val executor = com.deskpet.eyes.core.tools.ToolExecutor(context, EngineHolder.engine ?: return """{"ok":false,"error":"no_engine"}""")
                    val args = org.json.JSONObject()
                        .put("to", to.id)
                        .put("content", content)
                        .put("deliver_after", whenStr)
                    // 直接走 ToolExecutor 保证时间解析逻辑一致
                    val r = executor.execute("leave_message", args)
                    r.toString()
                }
                cmd.startsWith("household list") -> {
                    val status = tail.trim()
                    val arr = hm.allMessagesForUi(50)
                    val filtered = org.json.JSONArray()
                    for (i in 0 until arr.length()) {
                        val m = arr.getJSONObject(i)
                        if (status.isBlank() || m.optString("status") == status) filtered.put(m)
                    }
                    org.json.JSONObject().put("ok", true).put("messages", filtered).toString()
                }
                cmd.startsWith("household set") -> {
                    // household set <id> <status>（测试用：直接改状态行）
                    val id = tail.substringBefore(' ', "")
                    val st = tail.substringAfter(' ', "").trim()
                    if (hm.getMessage(id) == null) return """{"ok":false,"error":"message_not_found"}"""
                    val db = com.deskpet.eyes.core.data.DeskPetDb.get(context).writableDatabase
                    db.execSQL("UPDATE household_messages SET status=?, updated_at=? WHERE id=?",
                        arrayOf(st, System.currentTimeMillis(), id))
                    """{"ok":true,"id":$id,"status":"$st"}"""
                }
                cmd.startsWith("household checkdue") -> {
                    val raw = tail.trim()
                    val sid = speakerFrom(raw)
                    if (raw.equals("unknown", true)) {
                        // 模拟“未知声音”轮次：验证 UNKNOWN 不继承上一人身份
                        hm.onSpeakerTurn(
                            com.deskpet.eyes.core.household.SpeakerTurn(
                                turnId = 0, speakerId = com.deskpet.eyes.core.household.SpeakerId.UNKNOWN,
                                similarity = 0f, runnerUpSimilarity = 0f, margin = 0f,
                                speechMs = 1500, inferMs = 0,
                                startedAtWall = System.currentTimeMillis() - 1500,
                                stoppedAtWall = System.currentTimeMillis(), decision = "UNKNOWN_LOW",
                            )
                        )
                        """{"ok":true,"triggered":false,"speaker":"unknown","state":${hm.statsJson()}}"""
                    } else if (sid == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) {
                        """{"ok":false,"error":"bad_member","hint":"household checkdue male|female|unknown"}"""
                    } else {
                        hm.onSpeakerTurn(
                            com.deskpet.eyes.core.household.SpeakerTurn(
                                turnId = 0, speakerId = sid, similarity = 0.9f, runnerUpSimilarity = 0.1f,
                                margin = 0.8f, speechMs = 3000, inferMs = 0,
                                startedAtWall = System.currentTimeMillis() - 3000,
                                stoppedAtWall = System.currentTimeMillis(), decision = "MATCH",
                            )
                        )
                        """{"ok":true,"triggered":true,"speaker":"${sid.id}","state":${hm.statsJson()}}"""
                    }
                }
                cmd.startsWith("household playbackdone") -> {
                    // 可选第二参数为 messageId：只对该条留言生效，避免无差别批量标记成功
                    val parts = tail.trim().split(Regex("\\s+"))
                    val interrupted = parts.firstOrNull()?.equals("true", true) == true
                    val id = parts.getOrNull(1)?.trim().orEmpty()
                    hm.onDeliveryPlaybackDone(interrupted, if (id.isBlank()) null else listOf(id))
                    """{"ok":true,"interrupted":$interrupted,"id":"$id","state":${hm.statsJson()}}"""
                }
                cmd.startsWith("household deliver") -> {
                    // 测试入口：走生产状态机 READY→DELIVERING（不直接改数据库状态）
                    val id = tail.trim()
                    hm.debugBeginDelivery(id).toString()
                }
                cmd.startsWith("household sink") -> {
                    val on = tail.trim().equals("on", true)
                    if (on) hm.installDebugSink() else hm.removeDebugSink()
                    """{"ok":true,"sink":$on,"state":${hm.statsJson()}}"""
                }
                cmd.startsWith("household ack") -> {
                    hm.acknowledge(speakerFrom(tail.trim())).toString()
                }
                cmd.startsWith("household cancel") -> {
                    // household cancel <id> [male|female]：按指定身份撤回（默认 male）
                    val parts = tail.trim().split(Regex("\\s+"))
                    val id = parts.firstOrNull().orEmpty()
                    val actor = speakerFrom(parts.getOrNull(1) ?: "male").let {
                        if (it == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) {
                            com.deskpet.eyes.core.household.SpeakerId.OWNER_MALE
                        } else it
                    }
                    hm.cancelMessage(id, actor).toString()
                }
                cmd.startsWith("household status") -> {
                    // household status <id> [male|female]：默认取当前身份，未知时按 male（仅调试）
                    val parts = tail.trim().split(Regex("\\s+"))
                    val id = parts.firstOrNull().orEmpty()
                    val explicit = speakerFrom(parts.getOrNull(1) ?: "")
                    val actor = if (explicit != com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) explicit else {
                        hm.identityFresh().let {
                            if (it == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) {
                                com.deskpet.eyes.core.household.SpeakerId.OWNER_MALE
                            } else it
                        }
                    }
                    hm.getStatus(id, actor).toString()
                }
                else -> """{"ok":false,"error":"unknown_household_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}","msg":"${e.message ?: ""}"}"""
        }
    }

    private fun speakerFrom(raw: String): com.deskpet.eyes.core.household.SpeakerId = when (raw.trim().lowercase()) {
        "male", "owner_male" -> com.deskpet.eyes.core.household.SpeakerId.OWNER_MALE
        "female", "owner_female" -> com.deskpet.eyes.core.household.SpeakerId.OWNER_FEMALE
        else -> com.deskpet.eyes.core.household.SpeakerId.UNKNOWN
    }

    /**
     * 真人声纹采集辅助（仅 Debug）：用独立 AudioRecord 录制固定时长 16k 单声道 WAV 到应用外部 files/vp/。
     * 不做注册/识别，由 PC 侧脚本检测有效语音、裁静音、质量判定后再调用现有 speaker enroll / speaker feed。
     */
    private fun recordWav(context: Context, tail: String): String {
        // Phase 9.2：可选第三个参数指定 AudioSource（vr/vc/mic/unprocessed，默认 vr 行为不变）
        val args = tail.removePrefix("record").trim().split(Regex("\\s+"), limit = 3)
        val ms = (args.getOrNull(0)?.toIntOrNull() ?: 8000).coerceIn(1000, 15000)
        val rawName = args.getOrNull(1)?.trim().orEmpty().ifBlank { "rec_${System.currentTimeMillis()}.wav" }
        val sourceName = (args.getOrNull(2)?.trim() ?: "vr").lowercase()
        val audioSource = when (sourceName) {
            "vc", "voice_communication" -> android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
            "mic" -> android.media.MediaRecorder.AudioSource.MIC
            "unprocessed" -> android.media.MediaRecorder.AudioSource.UNPROCESSED
            else -> android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val name = rawName.replace(Regex("[^A-Za-z0-9_.-]"), "_").let { if (it.endsWith(".wav")) it else "$it.wav" }
        var rec: android.media.AudioRecord? = null
        return try {
            val dir = java.io.File(context.getExternalFilesDir(null), "vp").apply { mkdirs() }
            val f = java.io.File(dir, name)
            val sr = 16000
            val total = sr * ms / 1000
            val minBuf = android.media.AudioRecord.getMinBufferSize(
                sr, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT,
            )
            rec = android.media.AudioRecord(
                audioSource, sr,
                android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, 3200),
            )
            if (rec.state != android.media.AudioRecord.STATE_INITIALIZED) {
                return """{"ok":false,"error":"mic_unavailable","state":${rec.state}}"""
            }
            val pcm = ShortArray(total)
            var got = 0
            var readErrors = 0
            rec.startRecording()
            val buf = ShortArray(1600)
            val startAt = android.os.SystemClock.elapsedRealtime()
            while (got < total && android.os.SystemClock.elapsedRealtime() - startAt < ms + 3000L) {
                val n = rec.read(buf, 0, minOf(buf.size, total - got))
                if (n > 0) {
                    System.arraycopy(buf, 0, pcm, got, n)
                    got += n
                } else if (n < 0) {
                    readErrors++
                    break
                }
            }
            try { rec.stop() } catch (_: Exception) {
            }
            var peak = 0
            var clip = 0
            var sumSq = 0.0
            for (i in 0 until got) {
                val v = pcm[i].toInt()
                val a = kotlin.math.abs(v)
                if (a > peak) peak = a
                if (a >= 32767) clip++
                sumSq += v.toDouble() * v
            }
            val rms = if (got > 0) kotlin.math.sqrt(sumSq / got) else 0.0
            val dbfs = if (rms > 1e-9) 20.0 * kotlin.math.log10(rms / 32768.0) else -99.0
            // 写 16k 单声道 PCM16 WAV（小端）
            val dataLen = got * 2
            val out = java.io.ByteArrayOutputStream(44 + dataLen)
            fun le32(v: Int) {
                out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
                out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
            }
            fun le16(v: Int) {
                out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            }
            out.write("RIFF".toByteArray(Charsets.US_ASCII)); le32(36 + dataLen)
            out.write("WAVE".toByteArray(Charsets.US_ASCII))
            out.write("fmt ".toByteArray(Charsets.US_ASCII)); le32(16); le16(1); le16(1)
            le32(sr); le32(sr * 2); le16(2); le16(16)
            out.write("data".toByteArray(Charsets.US_ASCII)); le32(dataLen)
            for (i in 0 until got) le16(pcm[i].toInt() and 0xFFFF)
            f.writeBytes(out.toByteArray())
            org.json.JSONObject().put("ok", got > 0).put("path", f.absolutePath).put("name", name)
                .put("requested_ms", ms).put("samples", got).put("captured_ms", got / 16)
                .put("audio_source", sourceName)
                .put("peak", peak).put("rms", Math.round(rms * 100.0) / 100.0)
                .put("rms_dbfs", Math.round(dbfs * 10.0) / 10.0).put("clipping", clip)
                .put("read_errors", readErrors).put("bytes", f.length()).toString()
        } catch (e: Exception) {
            Log.w(TAG, "SPEAKER_RECORD_FAIL ${e.javaClass.simpleName}")
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        } finally {
            try { rec?.release() } catch (_: Exception) {
            }
        }
    }

    /**
     * 离线分析用（仅 Debug）：把现有两成员声纹段逐段解密导出为 JSON 到应用外部 files/vp/emb_dump.json。
     * 仅本机调试取回 PC 临时分析，不写日志、不入库、不改变原始数据。
     */
    private fun dumpEmbeddings(context: Context): String {
        val store = com.deskpet.eyes.core.household.SpeakerProfileStore.get(context)
        val root = org.json.JSONObject()
        var total = 0
        for (sid in listOf(
            com.deskpet.eyes.core.household.SpeakerId.OWNER_MALE,
            com.deskpet.eyes.core.household.SpeakerId.OWNER_FEMALE,
        )) {
            val arr = org.json.JSONArray()
            for (emb in store.loadEmbeddings(sid)) {
                val u = org.json.JSONArray()
                for (v in emb) u.put(v.toDouble())
                arr.put(u)
                total++
            }
            root.put(sid.id, arr)
        }
        val dir = java.io.File(context.getExternalFilesDir(null), "vp").apply { mkdirs() }
        val f = java.io.File(dir, "emb_dump.json")
        f.writeText(root.toString())
        return org.json.JSONObject().put("ok", true).put("path", f.absolutePath)
            .put("male", root.optJSONArray("owner_male")?.length() ?: 0)
            .put("female", root.optJSONArray("owner_female")?.length() ?: 0)
            .put("total", total).put("bytes", f.length()).toString()
    }

    /** 从设备/电脑推送的 WAV（16k 单声道 PCM16）提取声纹并识别。 */
    /** 离线排查：逐段相似度序列（只读，不改变注册数据）。 */
    private fun probeFile(context: Context, engine: com.deskpet.eyes.core.household.SpeakerEngine, path: String): String {
        val f = resolveFile(context, path)
        if (!f.exists() || !f.canRead()) return """{"ok":false,"error":"file_not_found","path":${org.json.JSONObject.quote(path)}}"""
        val bytes = com.deskpet.eyes.voice.PcmLoader.to16kMonoPcm16(f.readBytes())
            ?: return """{"ok":false,"error":"format_unsupported"}"""
        val pcm = bytesToShorts(bytes)
        return engine.probeSegments(pcm).put("samples", pcm.size).toString()
    }

    /** Phase 9.4：file-based 命令路径解析——绝对路径 > 内部 filesDir > 外部 files 目录。 */
    private fun resolveFile(context: Context, path: String): java.io.File {
        val f = java.io.File(path)
        if (f.isAbsolute) return f
        val inner = java.io.File(context.filesDir, path)
        if (inner.exists()) return inner
        return java.io.File(context.getExternalFilesDir(null), path)
    }

    /**
     * Phase 10.5 无副作用批量回放。spec 中可声明只读向量库、候选录音引用、参数及Top-K；
     * 唯一写入是本诊断结果JSON，不进入正式识别观察、自动学习、聊天或记忆链路。
     */
    private fun replayBatch(context: Context, engine: com.deskpet.eyes.core.household.SpeakerEngine, path: String): String {
        val specFile = resolveFile(context, path)
        if (!specFile.exists() || !specFile.canRead()) return """{"ok":false,"error":"spec_not_found"}"""
        val root = org.json.JSONObject(specFile.readText())
        val caseArray = root.optJSONArray("cases") ?: return """{"ok":false,"error":"cases_missing"}"""
        val cases = ArrayList<org.json.JSONObject>()
        for (i in 0 until caseArray.length()) caseArray.optJSONObject(i)?.let { cases.add(it) }
        val byId = cases.associateBy { it.optString("id") }
        fun pcmFor(case: org.json.JSONObject): ShortArray? {
            val f = resolveFile(context, case.optString("path"))
            if (!f.exists() || !f.canRead()) return null
            val bytes = com.deskpet.eyes.voice.PcmLoader.to16kMonoPcm16(f.readBytes()) ?: return null
            return bytesToShorts(bytes)
        }
        val embeddingCache = HashMap<String, FloatArray?>()
        fun caseEmbedding(id: String): FloatArray? {
            if (embeddingCache.containsKey(id)) return embeddingCache[id]
            val value = byId[id]?.let { c -> pcmFor(c)?.let { pcm -> engine.replayEmbedding(pcm) } }
            embeddingCache[id] = value
            return value
        }
        val libraries = HashMap<String, Map<com.deskpet.eyes.core.household.SpeakerId, List<com.deskpet.eyes.core.household.SpeakerEngine.ReplayReference>>>()
        val libraryErrors = ArrayList<String>()
        val libRoot = root.optJSONObject("libraries") ?: org.json.JSONObject()
        for (libName in libRoot.keys()) {
            val lib = libRoot.optJSONObject(libName) ?: continue
            if (lib.optBoolean("current", false)) {
                val current = HashMap<com.deskpet.eyes.core.household.SpeakerId, List<com.deskpet.eyes.core.household.SpeakerEngine.ReplayReference>>()
                val store = com.deskpet.eyes.core.household.SpeakerProfileStore.get(context)
                for (member in store.members().filter { it.registered }) {
                    val refs = store.loadEmbeddings(member.speakerId).map {
                        com.deskpet.eyes.core.household.SpeakerEngine.ReplayReference(it)
                    }
                    if (refs.isNotEmpty()) current[member.speakerId] = refs
                }
                libraries[libName] = current
                continue
            }
            val members = HashMap<com.deskpet.eyes.core.household.SpeakerId, List<com.deskpet.eyes.core.household.SpeakerEngine.ReplayReference>>()
            for (memberName in lib.keys()) {
                val sid = speakerFrom(memberName)
                if (sid == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) continue
                val def = lib.optJSONObject(memberName) ?: continue
                val refs = ArrayList<com.deskpet.eyes.core.household.SpeakerEngine.ReplayReference>()
                val vectors = def.optJSONArray("vectors") ?: org.json.JSONArray()
                for (i in 0 until vectors.length()) {
                    val entry = vectors.opt(i)
                    val arr = entry as? org.json.JSONArray ?: (entry as? org.json.JSONObject)?.optJSONArray("embedding")
                    if (arr == null || arr.length() == 0) continue
                    val vector = FloatArray(arr.length())
                    for (j in 0 until arr.length()) vector[j] = arr.optDouble(j, 0.0).toFloat()
                    val group = (entry as? org.json.JSONObject)?.optString("source_group", "") ?: ""
                    refs.add(com.deskpet.eyes.core.household.SpeakerEngine.ReplayReference(vector, group))
                }
                val caseIds = def.optJSONArray("case_ids") ?: org.json.JSONArray()
                for (i in 0 until caseIds.length()) {
                    val id = caseIds.optString(i)
                    val c = byId[id]
                    val emb = caseEmbedding(id)
                    if (c != null && emb != null) {
                        refs.add(com.deskpet.eyes.core.household.SpeakerEngine.ReplayReference(emb,
                            c.optString("group").ifBlank { id }))
                    } else libraryErrors.add("$libName:$id")
                }
                if (refs.isNotEmpty()) members[sid] = refs
            }
            libraries[libName] = members
        }
        val results = org.json.JSONArray()
        val experiments = root.optJSONArray("experiments") ?: org.json.JSONArray()
        for (ei in 0 until experiments.length()) {
            val exp = experiments.optJSONObject(ei) ?: continue
            val name = exp.optString("name", "experiment_$ei")
            val libName = exp.optString("library", "current")
            val refs = libraries[libName] ?: emptyMap()
            for (case in cases) {
                val caseSet = exp.optString("case_set", "")
                if (caseSet.isNotBlank() && case.optString("set", "default") != caseSet) continue
                val preprocess = exp.optString("preprocess", "original")
                if (case.optString("preprocess", "original") != preprocess) continue
                val id = case.optString("id")
                val row = org.json.JSONObject().put("experiment", name).put("library", libName).put("id", id)
                for (key in listOf("group", "set", "source", "session_id", "turn_id", "started_at", "kind",
                    "truth", "split", "preprocess", "base_case_id", "capture_speech_ms", "from_wake",
                    "first_audio_at", "audio_done_at", "segment_kind", "outcome", "chunk_index",
                    "chunk_start_ms", "chunk_end_ms")) {
                    if (case.has(key)) row.put(key, case.get(key))
                }
                val pcm = pcmFor(case)
                if (pcm == null) {
                    results.put(row.put("ok", false).put("error", "audio_read_failed"))
                    continue
                }
                val declaredSpeechMs = case.optLong("speech_ms", 0L)
                val speechMs = if (declaredSpeechMs > 0L) declaredSpeechMs else pcm.size / 16L
                val options = com.deskpet.eyes.core.household.SpeakerEngine.ReplayOptions(
                    threshold = exp.optDouble("threshold", engine.threshold.toDouble()).toFloat().coerceIn(0.3f, 0.95f),
                    margin = exp.optDouble("margin", engine.margin.toDouble()).toFloat().coerceIn(0f, 0.3f),
                    minSpeechMs = exp.optLong("min_speech_ms", engine.minSpeechMs).coerceIn(200L, 5000L),
                    references = refs,
                    excludeReferenceGroup = if (exp.optBoolean("exclude_same_group", true)) case.optString("group") else "",
                    topK = exp.optInt("top_k", 1).coerceIn(1, 8),
                )
                val identified = engine.replayIdentify(ei * 100000 + results.length(), pcm, speechMs,
                    case.optLong("started_at", 0L), case.optLong("stopped_at", 0L), options)
                for (key in identified.keys()) {
                    val outputKey = if (key == "turn_id") "replay_turn_id" else key
                    row.put(outputKey, identified.get(key))
                }
                results.put(row)
            }
        }
        val output = org.json.JSONObject().put("ok", true).put("offline", true)
            .put("cases", cases.size).put("experiments", experiments.length())
            .put("results", results).put("library_errors", org.json.JSONArray(libraryErrors))
            .put("side_effects", "diagnostic_result_only")
        val outName = specFile.nameWithoutExtension.replace(Regex("[^a-zA-Z0-9_\\-]"), "_") + "_result.json"
        val outFile = java.io.File(context.getExternalFilesDir(null), "vp/replay/results/$outName")
        outFile.parentFile?.mkdirs()
        outFile.writeText(output.toString(2))
        return org.json.JSONObject().put("ok", true).put("path", outFile.absolutePath)
            .put("cases", cases.size).put("experiments", experiments.length())
            .put("results", results.length()).put("library_errors", libraryErrors.size).toString()
    }

    private fun feedIdentify(context: Context, engine: com.deskpet.eyes.core.household.SpeakerEngine, path: String): String {
        val f = resolveFile(context, path)
        if (!f.exists() || !f.canRead()) return """{"ok":false,"error":"file_not_found","path":${org.json.JSONObject.quote(path)}}"""
        val bytes = com.deskpet.eyes.voice.PcmLoader.to16kMonoPcm16(f.readBytes())
            ?: return """{"ok":false,"error":"format_unsupported"}"""
        val pcm = bytesToShorts(bytes)
        val r = engine.testIdentify(pcm)
        return r.toJson().put("ok", true).toString()
    }

    private fun enrollFile(context: Context, engine: com.deskpet.eyes.core.household.SpeakerEngine, sid: com.deskpet.eyes.core.household.SpeakerId, path: String, src: String = "core", ref: String = ""): String {
        val f = java.io.File(path).let { if (it.isAbsolute) it else java.io.File(context.filesDir, path) }
        if (!f.exists() || !f.canRead()) return """{"ok":false,"error":"file_not_found","path":${org.json.JSONObject.quote(path)}}"""
        val bytes = com.deskpet.eyes.voice.PcmLoader.to16kMonoPcm16(f.readBytes())
            ?: return """{"ok":false,"error":"format_unsupported"}"""
        val segs = engine.enroll(sid, bytesToShorts(bytes), src = src, ref = ref)
        return org.json.JSONObject().put("ok", segs >= 0).put("member", sid.id).put("segments", segs)
            .put("src", src).put("ref", ref).toString()
    }

    private fun bytesToShorts(b: ByteArray): ShortArray {
        val out = ShortArray(b.size / 2)
        for (i in out.indices) {
            out[i] = ((b[i * 2].toInt() and 0xFF) or (b[i * 2 + 1].toInt() shl 8)).toShort()
        }
        return out
    }

    // ---------------- P5.3 ~ P5.6 新模块调试 ----------------

    private fun llmResult(context: Context, cmd: String): String {
        val gw = com.deskpet.eyes.core.ai.LlmGateway.get(context)
        val rest = cmd.removePrefix("llm").trim()
        return try {
            when {
                rest.isBlank() || rest == "state" -> gw.stateJson().toString()
                rest == "catalog" -> org.json.JSONObject()
                    .put("ok", true)
                    .put("models", com.deskpet.eyes.core.ai.LlmGateway.ModelCatalog.json())
                    .put("tasks", gw.taskCatalog())
                    .toString()
                rest == "budget" -> gw.budgetJson().toString()
                rest == "usage" -> gw.usageToday().toString()
                rest == "tokens" -> {
                    val cal = java.util.Calendar.getInstance()
                    cal.set(java.util.Calendar.HOUR_OF_DAY, 0); cal.set(java.util.Calendar.MINUTE, 0)
                    cal.set(java.util.Calendar.SECOND, 0); cal.set(java.util.Calendar.MILLISECOND, 0)
                    val start = cal.timeInMillis
                    val byModel = org.json.JSONObject()
                    var calls = 0; var tin = 0; var tout = 0
                    try {
                        val db = com.deskpet.eyes.core.data.DeskPetDb.get(context).readableDatabase
                        db.rawQuery(
                            "SELECT COALESCE(model,''),COUNT(*),COALESCE(SUM(input_tokens),0),COALESCE(SUM(output_tokens),0) " +
                                "FROM usage_records WHERE created_at>=? GROUP BY COALESCE(model,'')",
                            arrayOf(start.toString()),
                        ).use { c ->
                            while (c.moveToNext()) {
                                val n = c.getInt(1); val i = c.getInt(2); val o = c.getInt(3)
                                calls += n; tin += i; tout += o
                                byModel.put(c.getString(0), org.json.JSONObject().put("calls", n)
                                    .put("in", i).put("out", o))
                            }
                        }
                    } catch (_: Exception) {
                    }
                    org.json.JSONObject().put("ok", true).put("calls", calls)
                        .put("input_tokens", tin).put("output_tokens", tout).put("by_model", byModel).toString()
                }
                rest.startsWith("budget set ") -> {
                    val v = rest.removePrefix("budget set ").trim().toDoubleOrNull()
                    if (v == null) """{"ok":false,"error":"bad_value"}"""
                    else {
                        gw.setDailyBudget(v)
                        org.json.JSONObject().put("ok", true).put("budget", gw.budgetJson()).toString()
                    }
                }
                rest == "fail on" || rest == "fail off" -> {
                    gw.setForceFail(rest.endsWith("on"))
                    org.json.JSONObject().put("ok", true).put("force_fail", rest.endsWith("on")).toString()
                }
                rest == "budget on" || rest == "budget off" -> {
                    gw.setBudgetEnabled(rest.endsWith("on"))
                    org.json.JSONObject().put("ok", true).put("budget", gw.budgetJson()).toString()
                }
                rest.startsWith("model ") -> {
                    val parts = rest.removePrefix("model ").trim().split(Regex("\\s+"), limit = 2)
                    if (parts.size < 2) """{"ok":false,"error":"usage: llm model <task> <model>"}"""
                    else {
                        gw.setTaskModel(parts[0], parts[1])
                        org.json.JSONObject().put("ok", true).put("tasks", gw.taskCatalog()).toString()
                    }
                }
                rest.startsWith("probe ") -> {
                    // Phase 7.12：探测指定文本模型在当前账号/地域是否可用（极小请求）
                    val m = rest.removePrefix("probe ").trim().ifBlank { "qwen-flash" }
                    val r = gw.complete(
                        model = m,
                        messages = listOf(com.deskpet.eyes.core.ai.ChatMsg("user", "只回复：OK")),
                        maxTokens = 8, temperature = 0.0, timeoutSec = 20, budgeted = false, estimatedTokens = 20,
                    )
                    org.json.JSONObject().put("ok", r.ok).put("model", m).put("ms", r.ms)
                        .put("text", r.text.take(20)).put("error", r.error).toString()
                }
                rest.startsWith("chat ") -> {
                    // 真实一次最小调用（用于链路验证，费用极低；不用于批量评测）
                    val prompt = rest.removePrefix("chat ").trim().take(200)
                    val r = gw.chat(
                        task = com.deskpet.eyes.core.ai.LlmGateway.Tasks.AGENT,
                        messages = listOf(com.deskpet.eyes.core.ai.ChatMsg("user", prompt)),
                        jsonMode = false, maxTokens = 80, temperature = 0.2, timeoutSec = 20,
                        budgeted = false, estimatedTokens = 400,
                    )
                    r.toJson().put("text", r.text.take(120)).toString()
                }
                else -> """{"ok":false,"error":"unknown_llm_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    private fun agentResult(context: Context, cmd: String): String {
        val rt = com.deskpet.eyes.core.agent.AgentRuntime.get(context)
        val rest = cmd.removePrefix("agent").trim()
        return try {
            when {
                rest.isBlank() || rest == "state" -> rt.stateJson()
                rest == "tick" || rest == "think" -> rt.tick(force = true).toString()
                rest == "check" -> rt.tick(force = false).toString()
                rest == "on" -> {
                    rt.setEnabled(true)
                    org.json.JSONObject().put("ok", true).put("enabled", true).toString()
                }
                rest == "off" -> {
                    rt.setEnabled(false)
                    org.json.JSONObject().put("ok", true).put("enabled", false).toString()
                }
                rest == "config" -> rt.configJson().toString()
                rest.startsWith("config ") -> {
                    val m = Regex("(\\w+)=(-?\\d+)").findAll(rest.removePrefix("config ").trim())
                        .associate { it.groupValues[1] to it.groupValues[2].toInt() }
                    rt.setConfig(
                        thinkIntervalMin = m["think_interval_min"],
                        minGapMin = m["min_gap_min"],
                        maxPerHour = m["max_per_hour"],
                    ).toString()
                }
                rest == "goals" -> {
                    val store = com.deskpet.eyes.core.agent.AgentStore(context)
                    val arr = org.json.JSONArray()
                    for (g in store.activeGoals(20)) arr.put(g.toJson())
                    org.json.JSONObject().put("ok", true).put("goals", arr).toString()
                }
                rest.startsWith("goal add ") -> {
                    val title = rest.removePrefix("goal add ").trim().take(60)
                    val g = com.deskpet.eyes.core.agent.AgentStore(context).addGoal(
                        title = title,
                        kind = com.deskpet.eyes.core.agent.GoalKind.SELF,
                        nextCheckAt = com.deskpet.eyes.core.dev.DevClock.now() + 3_600_000L,
                    )
                    org.json.JSONObject().put("ok", g != null).put("goal", g?.toJson() ?: org.json.JSONObject()).toString()
                }
                rest.startsWith("goal done ") || rest.startsWith("goal cancel ") -> {
                    val done = rest.startsWith("goal done ")
                    val id = rest.substringAfter(' ').substringAfter(' ').trim()
                    val ok = com.deskpet.eyes.core.agent.AgentStore(context).finishGoal(
                        id,
                        if (done) com.deskpet.eyes.core.agent.GoalStatus.DONE
                        else com.deskpet.eyes.core.agent.GoalStatus.CANCELLED,
                    )
                    org.json.JSONObject().put("ok", ok).toString()
                }
                rest == "actions" -> {
                    val arr = org.json.JSONArray()
                    for (a in com.deskpet.eyes.core.agent.AgentStore(context).recentActions(10)) arr.put(a)
                    org.json.JSONObject().put("ok", true).put("actions", arr).toString()
                }
                rest == "world" -> com.deskpet.eyes.core.agent.WorldState(context).build().json.toString()
                rest == "reflect" -> com.deskpet.eyes.core.agent.ReflectionEngine(context).run(force = true).toString()
                else -> """{"ok":false,"error":"unknown_agent_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    private fun mem2Result(context: Context, cmd: String): String {
        val store = com.deskpet.eyes.core.memory.MemoryVectorStore(context)
        val rest = cmd.removePrefix("mem2").trim()
        return try {
            when {
                rest.isBlank() || rest == "status" -> org.json.JSONObject()
                    .put("ok", true)
                    .put("vectors", store.statsJson())
                    .put("index", com.deskpet.eyes.core.memory.MemoryIndexer.statusJson())
                    .toString()
                rest == "index" || rest.startsWith("index ") -> {
                    val batch = rest.removePrefix("index").trim().toIntOrNull() ?: 20
                    store.backfill(context, batch).toString()
                }
                rest.startsWith("search ") -> {
                    val q = rest.removePrefix("search ").trim()
                    com.deskpet.eyes.core.memory.MemorySearch2(context).json(q).put("ok", true).toString()
                }
                rest.startsWith("ctx ") -> {
                    val q = rest.removePrefix("ctx ").trim()
                    val block = com.deskpet.eyes.core.memory.MemorySearch2(context).contextBlock(q)
                    org.json.JSONObject().put("ok", true).put("chars", block.length)
                        .put("preview", block.take(300)).toString()
                }
                rest == "resetmodel" -> org.json.JSONObject()
                    .put("ok", true).put("deleted", store.migrateIfModelChanged()).toString()
                else -> """{"ok":false,"error":"unknown_mem2_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    private fun eventResult(context: Context, cmd: String): String {
        val store = com.deskpet.eyes.core.memory.MemoryEventStore(context)
        val rest = cmd.removePrefix("event").trim()
        return try {
            when {
                rest.isBlank() || rest == "list" -> store.json().put("ok", true).toString()
                rest == "open" -> {
                    val arr = org.json.JSONArray()
                    for (e in store.openEvents(10)) arr.put(e.toJson())
                    org.json.JSONObject().put("ok", true).put("events", arr).toString()
                }
                rest.startsWith("add ") -> {
                    // event add 标题|状态|摘要   （状态可为中文或 PLANNED/ACTIVE/DONE…）
                    val parts = rest.removePrefix("add ").split("|")
                    val title = parts.getOrNull(0)?.trim() ?: ""
                    val status = com.deskpet.eyes.core.memory.EventStatus.from(parts.getOrNull(1) ?: "")
                    val summary = parts.getOrNull(2)?.trim() ?: ""
                    if (title.length < 2) """{"ok":false,"error":"empty_title"}"""
                    else {
                        val id = store.append(title, status, summary)
                        org.json.JSONObject().put("ok", id != null).put("id", id ?: "").toString()
                    }
                }
                else -> """{"ok":false,"error":"unknown_event_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    private fun diaryResult(context: Context, cmd: String): String {
        val diary = com.deskpet.eyes.core.persona.DiaryStore(context)
        val rest = cmd.removePrefix("diary").trim()
        return try {
            when {
                rest.isBlank() || rest == "list" -> diary.json().put("ok", true).toString()
                rest == "today" -> {
                    val e = diary.today()
                    org.json.JSONObject().put("ok", true).put(
                        "entry",
                        if (e == null) org.json.JSONObject()
                        else org.json.JSONObject().put("day", e.day).put("content", e.content),
                    ).toString()
                }
                rest == "gen" -> {
                    val r = com.deskpet.eyes.core.agent.ReflectionEngine(context).run(force = true)
                    r.put("diary_count", diary.recent(5).size).toString()
                }
                else -> """{"ok":false,"error":"unknown_diary_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    private fun clockResult(context: Context, cmd: String): String {
        val rest = cmd.removePrefix("clock").trim()
        return try {
            when {
                rest.isBlank() || rest == "state" -> com.deskpet.eyes.core.dev.DevClock.json()
                rest.startsWith("set ") -> {
                    val ms = rest.removePrefix("set ").trim().toLongOrNull()
                    if (ms == null) """{"ok":false,"error":"bad_value"}"""
                    else {
                        com.deskpet.eyes.core.dev.DevClock.setOffset(context, ms)
                        com.deskpet.eyes.core.dev.DevClock.json()
                    }
                }
                rest.startsWith("add ") -> {
                    val min = rest.removePrefix("add ").trim().toLongOrNull()
                    if (min == null) """{"ok":false,"error":"bad_value"}"""
                    else {
                        com.deskpet.eyes.core.dev.DevClock.setOffset(
                            context,
                            com.deskpet.eyes.core.dev.DevClock.offset() + min * 60_000L,
                        )
                        com.deskpet.eyes.core.dev.DevClock.json()
                    }
                }
                rest.startsWith("day ") -> {
                    val days = rest.removePrefix("day ").trim().toIntOrNull() ?: 1
                    com.deskpet.eyes.core.dev.DevClock.setOffset(
                        context,
                        com.deskpet.eyes.core.dev.DevClock.offset() + days * 86_400_000L,
                    )
                    com.deskpet.eyes.core.dev.DevClock.json()
                }
                rest == "reset" -> {
                    com.deskpet.eyes.core.dev.DevClock.reset(context)
                    com.deskpet.eyes.core.dev.DevClock.json()
                }
                else -> """{"ok":false,"error":"unknown_clock_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    // ---------------- Phase 8 诊断 ----------------

    private fun p8Result(context: Context, cmd: String): String {
        return try {
            val rest = cmd.removePrefix("p8").trim()
            when {
                rest.startsWith("ctx") -> {
                    // p8 ctx <owner|-> <query> [expect]
                    val p = rest.removePrefix("ctx").trim().split(Regex("\\s+"), limit = 3)
                    val ownerRaw = p.getOrElse(0) { "-" }
                    val owner = if (ownerRaw == "-") "" else ownerRaw
                    val query = p.getOrElse(1) { "" }
                    val expect = p.getOrElse(2) { "" }
                    val conv = com.deskpet.eyes.core.conversation.ConversationManager(context).currentId()
                    val cb = com.deskpet.eyes.core.memory.ContextBuilder(context)
                    val text = com.deskpet.eyes.core.household.MemoryScopeContext.withScopedOwner(owner) {
                        cb.buildForSession(conv, -1L, 2200, query)
                    }
                    val ids = cb.takeLastRecallIds()
                    val arr = org.json.JSONArray()
                    for (id in ids.take(12)) arr.put(id)
                    val pendingIdx = text.indexOf("待归属线索")
                    val sharedPart = if (pendingIdx >= 0) text.substring(0, pendingIdx) else text
                    val pendingPart = if (pendingIdx >= 0) text.substring(pendingIdx) else ""
                    org.json.JSONObject()
                        .put("ok", true).put("owner", owner.ifBlank { "shared" })
                        .put("chars", text.length)
                        .put("has_history", text.contains("最近对话记录"))
                        .put("has_pending", text.contains("待整理"))
                        .put("has_other_topics", text.contains("其他终端最近聊到"))
                        .put("has_unknown_owner_block", pendingIdx >= 0)
                        .put("unknown_owner_lines", pendingPart.lines().count { it.contains("归属未知") })
                        .put("expect", expect)
                        .put("expect_found", expect.isNotBlank() && text.contains(expect))
                        .put("expect_in_shared", expect.isNotBlank() && sharedPart.contains(expect))
                        .put("expect_in_pending", expect.isNotBlank() && pendingPart.contains(expect))
                        .put("recalled_count", ids.size).put("recalled_ids", arr)
                        .put("history_line_count", text.lines().count { it.startsWith("用户：") || it.startsWith("朵朵：") })
                        .toString()
                }
                rest.startsWith("applydec ") -> {
                    // p8 applydec <target_id> <category> <value>：用合成决策验证 Writer 结构保护（不建事件）
                    val p = rest.removePrefix("applydec").trim().split(Regex("\\s+"), limit = 3)
                    val target = p.getOrElse(0) { "" }
                    val category = p.getOrElse(1) { "PLAN" }
                    val value = p.getOrElse(2) { "" }
                    if (target.isBlank() || value.isBlank()) return """{"ok":false,"error":"usage: p8 applydec <target_id> <category> <value>"}"""
                    val arr = org.json.JSONArray().put(
                        org.json.JSONObject().put("action", "SUPERSEDE").put("category", category)
                            .put("subject_ref", "SELF").put("subject", "SELF")
                            .put("predicate", "plan").put("key", "plan")
                            .put("value", value).put("target_memory_id", target)
                            .put("evidence_type", "USER_STATED").put("confidence", 0.95).put("importance", 0.8)
                    )
                    val mm = com.deskpet.eyes.core.memory.MemoryManager(context)
                    val r = com.deskpet.eyes.core.household.MemoryScopeContext.withScopedOwner("owner_male") {
                        mm.applyDecisions(arr, "p8:test", "test", "owner_male", null, autoEvents = false)
                    }
                    r.put("ok", r.optBoolean("ok", true)).toString()
                }
                rest.startsWith("llm ") -> {
                    // p8 llm <model> <question>：真实模型单轮对比（用于 Realtime 代理/增强文本评估）
                    val p = rest.removePrefix("llm").trim().split(Regex("\\s+"), limit = 2)
                    val model = p.getOrElse(0) { "qwen-flash" }
                    val q = p.getOrElse(1) { "" }
                    if (q.isBlank()) return """{"ok":false,"error":"usage: p8 llm <model> <question>"}"""
                    val gw = com.deskpet.eyes.core.ai.LlmGateway.get(context)
                    val settings = com.deskpet.eyes.voice.VoiceStore(context).load()
                    val sys = settings.systemPrompt
                    val msgs = org.json.JSONArray()
                        .put(org.json.JSONObject().put("role", "system").put("content", sys))
                        .put(org.json.JSONObject().put("role", "user").put("content", q))
                    val r = gw.compatibleChat("eval", model, msgs, null, 600, 0.5, 45, false)
                    val cost = com.deskpet.eyes.core.ai.LlmGateway.ModelCatalog.estimate(model, r.tokensIn, r.tokensOut)
                    org.json.JSONObject().put("ok", r.ok).put("model", model).put("ms", r.ms)
                        .put("tokens_in", r.tokensIn).put("tokens_out", r.tokensOut)
                        .put("cost_est_cny", Math.round(cost * 10000.0) / 10000.0)
                        .put("text", r.content).put("error", r.error).toString()
                }
                else -> """{"ok":false,"error":"usage: p8 ctx | p8 llm | p8 applydec"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    // ---------------- 小爱接入调试 ----------------

    private fun lanResult(context: Context, cmd: String): String {
        return try {
            val reg = com.deskpet.eyes.core.chat.TerminalRegistry.get(context)
            val srv = com.deskpet.eyes.core.chat.LocalOpenAiServer.get(context)
            val rest = cmd.removePrefix("lan").trim()
            when {
                rest == "" || rest == "state" -> {
                    val o = reg.stateJson()
                    o.put("server", srv.stateJson())
                    org.json.JSONObject().put("ok", true).put("state", o).toString()
                }
                rest == "on" -> {
                    reg.setEnabled(true); srv.applyConfig()
                    org.json.JSONObject().put("ok", true).put("enabled", true).toString()
                }
                rest == "off" -> {
                    reg.setEnabled(false); srv.applyConfig()
                    org.json.JSONObject().put("ok", true).put("enabled", false).toString()
                }
                rest == "start" -> org.json.JSONObject().put("ok", srv.start()).toString()
                rest == "stop" -> {
                    srv.stop(); org.json.JSONObject().put("ok", true).toString()
                }
                rest.startsWith("port ") -> {
                    val p = rest.removePrefix("port ").trim().toIntOrNull() ?: -1
                    val ok = reg.setPort(p)
                    if (ok) srv.applyConfig()
                    org.json.JSONObject().put("ok", ok).put("port", reg.port()).toString()
                }
                rest == "token" || rest == "tokens" -> {
                    val arr = org.json.JSONArray()
                    for (t in reg.terminals()) {
                        arr.put(org.json.JSONObject().put("id", t.id).put("type", t.type).put("name", t.name)
                            .put("shared", t.shared).put("token_tail", t.token.takeLast(4)))
                    }
                    org.json.JSONObject().put("ok", true).put("terminals", arr).toString()
                }
                rest.startsWith("token add ") -> {
                    val p = rest.removePrefix("token add ").trim().split(Regex("\\s+"))
                    if (p.isEmpty()) """{"ok":false,"error":"usage: lan token add <id> <type> <name...>"}"""
                    else {
                        val id = p.getOrElse(0) { "terminal" }
                        val type = p.getOrElse(1) { "text" }
                        val name = p.drop(2).joinToString(" ").ifBlank { id }
                        val t = reg.upsert(id, type, name)
                        org.json.JSONObject().put("ok", true).put("terminal",
                            org.json.JSONObject().put("id", t.id).put("type", t.type).put("name", t.name)
                                .put("token", t.token)).toString()
                    }
                }
                rest.startsWith("token remove ") -> {
                    val id = rest.removePrefix("token remove ").trim()
                    org.json.JSONObject().put("ok", reg.remove(id)).put("id", id).toString()
                }
                rest.startsWith("token reset ") -> {
                    val id = rest.removePrefix("token reset ").trim()
                    val t = reg.resetToken(id)
                    if (t == null) """{"ok":false,"error":"not_found"}"""
                    else org.json.JSONObject().put("ok", true).put("terminal",
                        org.json.JSONObject().put("id", t.id).put("token", t.token)).toString()
                }
                rest.startsWith("recall ") -> {
                    // 以指定成员身份（owner_male / owner_female / 空=家庭共享）检索长期记忆，验证跨终端共享
                    val p = rest.removePrefix("recall ").trim().split(Regex("\\s+"), limit = 2)
                    val owner = p.getOrElse(0) { "" }
                    val q = p.getOrElse(1) { "" }
                    val hits = com.deskpet.eyes.core.household.MemoryScopeContext.withScopedOwner(owner) {
                        com.deskpet.eyes.core.data.SqliteRepositories.get(context).memories.search(q, limit = 5)
                    }
                    val arr = org.json.JSONArray()
                    for (m in hits) arr.put(org.json.JSONObject().put("id", m.id).put("content", m.content.take(80)))
                    org.json.JSONObject().put("ok", true).put("owner", owner).put("query", q).put("hits", arr).toString()
                }
                rest.startsWith("model ") -> {
                    reg.setModel(rest.removePrefix("model ").trim())
                    org.json.JSONObject().put("ok", true).put("model", reg.model()).toString()
                }
                rest.startsWith("bridge ") -> {
                    reg.setTtsBridgeUrl(rest.removePrefix("bridge ").trim())
                    org.json.JSONObject().put("ok", true).put("bridge", reg.ttsBridgeUrl()).toString()
                }
                else -> """{"ok":false,"error":"unknown_lan_cmd"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    private fun terminalResult(context: Context, cmd: String): String {
        return try {
            val rest = cmd.removePrefix("terminal").trim()
            when {
                rest.startsWith("chat ") -> {
                    val p = rest.removePrefix("chat ").trim()
                    val sp = p.indexOf(' ')
                    if (sp <= 0) """{"ok":false,"error":"usage: terminal chat <terminalId> <text>"}"""
                    else {
                        val terminalId = p.substring(0, sp)
                        val text = p.substring(sp + 1).trim()
                        val r = com.deskpet.eyes.core.chat.UnifiedChatService.get(context).handle(
                            com.deskpet.eyes.core.chat.UnifiedChatRequest(
                                text = text, terminalId = terminalId, terminalType = "text",
                                requestId = "dbg-" + System.currentTimeMillis(),
                                dataClass = "debug",
                            )
                        )
                        org.json.JSONObject().put("ok", r.ok).put("reply", r.reply).put("model", r.model)
                            .put("tokens_in", r.tokensIn).put("tokens_out", r.tokensOut).put("ms", r.ms)
                            .put("tools", r.toolCalls).put("owner", r.owner).put("terminal", r.terminalId)
                            .put("error", r.error).toString()
                    }
                }
                rest.startsWith("history ") -> {
                    val id = rest.removePrefix("history ").trim()
                    val arr = com.deskpet.eyes.core.chat.UnifiedChatService.get(context).terminalHistoryJson(id)
                    org.json.JSONObject().put("ok", true).put("messages", arr).toString()
                }
                rest == "trace" -> {
                    val arr = com.deskpet.eyes.core.chat.UnifiedChatService.get(context).traceJson()
                    org.json.JSONObject().put("ok", true).put("trace", arr).toString()
                }
                rest.startsWith("clear ") -> {
                    // 仅清理某个文本终端的短期会话（测试/验收清理用；不影响语音会话与长期记忆）
                    val id = rest.removePrefix("clear ").trim()
                    val conv = "term:$id"
                    val w = com.deskpet.eyes.core.data.DeskPetDb.get(context).writableDatabase
                    val m = w.delete("messages", "conversation_id=?", arrayOf(conv))
                    val s = w.delete("sessions", "conversation_id=?", arrayOf(conv))
                    org.json.JSONObject().put("ok", true).put("terminal", id).put("messages", m).put("sessions", s).toString()
                }
                else -> """{"ok":false,"error":"usage: terminal chat <id> <text> | terminal history <id>"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    private fun xiaomiResult(context: Context, cmd: String): String {
        return try {
            val rest = cmd.removePrefix("xiaomi").trim()
            when {
                rest.startsWith("say ") -> {
                    val text = rest.removePrefix("say ").trim()
                    com.deskpet.eyes.core.tts.XiaomiSpeaker.say(
                        context, org.json.JSONObject().put("text", text)
                    ).toString()
                }
                rest == "state" -> com.deskpet.eyes.core.tts.XiaomiSpeaker.stateJson(context)
                    .put("ok", true).toString()
                else -> """{"ok":false,"error":"usage: xiaomi say <text> | xiaomi state"}"""
            }
        } catch (e: Exception) {
            """{"ok":false,"error":"${e.javaClass.simpleName}"}"""
        }
    }

    companion object {
        const val TAG = "DeskPetDebug"

        /** 慢命令串行锁（见 onReceive） */
        private val SLOW_LOCK = Any()
    }
}
