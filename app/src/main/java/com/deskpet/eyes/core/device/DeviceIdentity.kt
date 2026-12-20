package com.deskpet.eyes.core.device

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.domain.DeviceInfo
import com.deskpet.eyes.core.domain.DeviceRole
import org.json.JSONObject
import java.util.UUID

/**
 * 设备身份与能力发现。
 *
 * - device_id 使用首次启动生成的随机 UUID 并持久化，不采集 IMEI / MAC / 序列号等敏感硬件标识。
 * - 能力集合用 JSON 描述，供未来 NAS / 多设备协议做能力发现。
 */
object DeviceIdentity {

    private const val TAG = "DeskPetVoice"
    private const val PREF = "deskpet_device"
    private const val KEY_ID = "device_id"

    fun deviceId(ctx: Context): String {
        val prefs = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        prefs.getString(KEY_ID, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_ID, id).apply()
        Log.i(TAG, "DEVICE_ID_CREATED id=$id")
        return id
    }

    fun role(): DeviceRole = DeviceRole.DESKTOP_PET

    /** 当前设备能力快照（静态能力 + 运行时可用性判断）。 */
    fun capabilities(ctx: Context): JSONObject {
        val pm = ctx.packageManager
        val mic = pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) ||
            ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val speaker = pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_OUTPUT)
        val camera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) ||
            pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)
        return JSONObject()
            .put("microphone", mic)
            .put("speaker", speaker)
            .put("camera", camera)
            .put("display", true)
            .put("expression", true)
            .put("touch", pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN))
            .put("motion", pm.hasSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER))
            .put("local_wakeup", true)
            .put("local_inference", false)
            .put("notification", true)
    }

    /** 启动时调用：把本机设备写入 devices 表（幂等）。 */
    fun ensureRegistered(ctx: Context): DeviceInfo {
        val id = deviceId(ctx)
        val caps = capabilities(ctx).toString()
        val now = System.currentTimeMillis()
        val info = DeviceInfo(id = id, role = role(), name = "${Build.MANUFACTURER} ${Build.MODEL}".trim(), capabilitiesJson = caps)
        try {
            val db = DeskPetDb.get(ctx).writableDatabase
            val cv = ContentValues().apply {
                put("id", id)
                put("role", info.role.wire)
                put("name", info.name)
                put("capabilities", caps)
                put("created_at", now)
                put("updated_at", now)
                put("version", 1)
                put("schema_version", 2)
            }
            val updated = db.update("devices", cv, "id=?", arrayOf(id))
            if (updated == 0) db.insert("devices", null, cv)
        } catch (e: Exception) {
            Log.w(TAG, "DEVICE_REGISTER_FAIL ${e.javaClass.simpleName}")
        }
        return info
    }
}
