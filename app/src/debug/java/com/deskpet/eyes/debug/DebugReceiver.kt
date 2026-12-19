package com.deskpet.eyes.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.deskpet.eyes.EngineHolder

/**
 * Debug 专用控制入口：adb 广播一条命令，实时改变眼睛形态 / 表情 / 行为，无需重新编译安装。
 *
 * 用法（电脑端由 tools/eyes.py 封装）：
 *   adb shell am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd "emotion happy 0.8 3000"
 * 结果写入 logcat（tag: DeskPetDebug，前缀 DBG）。
 */
class DebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")
        if (cmd.isNullOrBlank()) return
        val engine = EngineHolder.engine
        val result = if (engine == null) {
            "{\"ok\":false,\"error\":\"engine_not_ready\"}"
        } else {
            DebugCommands.handle(engine, cmd)
        }
        // 命令可能把动画从停帧状态唤醒
        EngineHolder.view?.ensureRunning()
        Log.i(TAG, "DBG $result")
    }

    companion object {
        const val TAG = "DeskPetDebug"
    }
}
