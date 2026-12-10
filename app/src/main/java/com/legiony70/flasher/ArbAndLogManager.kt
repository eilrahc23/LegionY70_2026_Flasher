package com.legiony70.flasher

import android.content.Context
import android.os.Environment
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RomVersionMeta(
    val tag: String,
    val major: Int,
    val nums: List<Int>
)

data class ArbInfo(
    val index: Int,
    val label: String
)

data class FlashStep(
    val operation: String,
    val partition: String,
    val filename: String,
    val md5: String,
    val varCmd: String
)

data class ParsedFlashXml(
    val model: String,
    val softwareVersion: String,
    val cidValue: String,
    val steps: List<FlashStep>
)

data class DeviceArbRecord(
    val serial: String,
    val maxSeenArb: Int,
    val maxSeenLabel: String,
    val maxLockedArb: Int,
    val maxLockedLabel: String
)

object ArbAndLogManager {

    fun getLogsDir(@Suppress("UNUSED_PARAMETER") context: Context): File {
        val dir = File(FirmwareDownloadAndZipManager.getToolkitRootDir(), "Logs")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun getHistoryFile(context: Context): File {
        return File(getLogsDir(context), "device_arb_history.json")
    }

    fun getBuildArbInfo(text: String?): ArbInfo {
        if (text.isNullOrBlank() || text == "UNKNOWN") return ArbInfo(-1, "UNKNOWN")
        return when {
            Regex("A171WWH|42-35-16|15-43|_17_|/17/|user\\s+17", RegexOption.IGNORE_CASE).containsMatchIn(text) ->
                ArbInfo(5, "ARB 5 (Android 17)")
            Regex("65-48|65-64").containsMatchIn(text) ->
                ArbInfo(2, "ARB 2 (A16 65-48 / 65-64)")
            Regex("65-25").containsMatchIn(text) ->
                ArbInfo(1, "ARB 1 (A16 65-25)")
            Regex("65-11").containsMatchIn(text) ->
                ArbInfo(0, "ARB 0 (A16 65-11)")
            else -> ArbInfo(-1, "UNKNOWN")
        }
    }

    fun getRomVersionMeta(versionStr: String, modelOrCid: String, carrier: String): RomVersionMeta {
        val major = when {
            Regex("A17|_17_|user\\s+17|/17/|W4|V4", RegexOption.IGNORE_CASE).containsMatchIn(versionStr) -> 17
            Regex("A16|_16_|user\\s+16|/16/|W3WW", RegexOption.IGNORE_CASE).containsMatchIn(versionStr) -> 16
            else -> 0
        }
        val andTag = if (major > 0) "A$major" else "ROM"
        val isCn = Regex("avr_cn|0x000B", RegexOption.IGNORE_CASE).containsMatchIn(modelOrCid) ||
            Regex("retcn|avr_cn", RegexOption.IGNORE_CASE).containsMatchIn(versionStr) ||
            carrier.equals("retcn", ignoreCase = true)
        val regTag = if (isCn) "cn" else "g"

        val nums = mutableListOf<Int>()
        val m = Regex("(\\d+)\\.(\\d+)-(\\d+)(?:-(\\d+))?(?:-(\\d+))?").find(versionStr)
        if (m != null) {
            for (i in 1..5) {
                val g = m.groups[i]?.value
                if (!g.isNullOrBlank()) nums.add(g.toInt())
            }
        }
        return RomVersionMeta("$andTag$regTag", major, nums)
    }

    fun getTransitionType(from: RomVersionMeta, to: RomVersionMeta): String {
        if (from.major > 0 && to.major > 0 && from.major != to.major) {
            return if (to.major > from.major) "Upgrade" else "Downgrade"
        }
        if (from.nums.isNotEmpty() && to.nums.isNotEmpty()) {
            val maxLen = maxOf(from.nums.size, to.nums.size)
            for (i in 0 until maxLen) {
                val fVal = if (i < from.nums.size) from.nums[i] else 0
                val tVal = if (i < to.nums.size) to.nums[i] else 0
                if (tVal > fVal) return "Upgrade"
                if (tVal < fVal) return "Downgrade"
            }
            return "Equal"
        }
        return "Equal"
    }

    fun createFlashLogFile(context: Context, actionType: String, fromTag: String, toTag: String): File {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val rawLabel = "${actionType}_${fromTag}_to_${toTag}".replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        val f = File(getLogsDir(context), "${rawLabel}_${stamp}.txt")
        f.writeText("=== FLASH LOG: $rawLabel ($stamp) ===\n")
        return f
    }

    fun getDeviceArbRecord(context: Context, serial: String): DeviceArbRecord? {
        if (serial.isBlank() || serial == "UNKNOWN") return null
        val f = getHistoryFile(context)
        if (!f.exists()) return null
        return try {
            val root = JSONObject(f.readText())
            if (!root.has(serial)) return null
            val o = root.getJSONObject(serial)
            DeviceArbRecord(
                serial = serial,
                maxSeenArb = o.optInt("MaxSeenArb", -1),
                maxSeenLabel = o.optString("MaxSeenLabel", "NONE"),
                maxLockedArb = o.optInt("MaxLockedArb", -1),
                maxLockedLabel = o.optString("MaxLockedLabel", "NONE")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun updateDeviceArbHistory(
        context: Context,
        serial: String,
        arbIndex: Int,
        arbLabel: String,
        isBootloaderLocked: Boolean,
        buildInfo: String
    ) {
        if (serial.isBlank() || serial == "UNKNOWN" || arbIndex < 0) return
        try {
            val f = getHistoryFile(context)
            val root = if (f.exists()) JSONObject(f.readText()) else JSONObject()
            val prev = if (root.has(serial)) root.getJSONObject(serial) else JSONObject()

            var maxSeen = prev.optInt("MaxSeenArb", -1)
            var maxSeenLabel = prev.optString("MaxSeenLabel", "NONE")
            var maxLocked = prev.optInt("MaxLockedArb", -1)
            var maxLockedLabel = prev.optString("MaxLockedLabel", "NONE")

            if (arbIndex > maxSeen) {
                maxSeen = arbIndex
                maxSeenLabel = arbLabel
            }
            if (isBootloaderLocked && arbIndex > maxLocked) {
                maxLocked = arbIndex
                maxLockedLabel = arbLabel
            }

            val updated = JSONObject().apply {
                put("Serial", serial)
                put("MaxSeenArb", maxSeen)
                put("MaxSeenLabel", maxSeenLabel)
                put("MaxLockedArb", maxLocked)
                put("MaxLockedLabel", maxLockedLabel)
                put("LastBuild", buildInfo)
                put("LastUpdated", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            }
            root.put(serial, updated)
            f.writeText(root.toString(2))
        } catch (_: Exception) {}
    }

    fun parseFlashXml(inputStream: InputStream): ParsedFlashXml {
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(inputStream, "UTF-8")

        var model = "UNKNOWN"
        var swVer = "UNKNOWN"
        var cidVal = "N/A"
        val steps = mutableListOf<FlashStep>()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "phone_model" -> model = parser.getAttributeValue(null, "model") ?: "UNKNOWN"
                    "software_version" -> swVer = parser.getAttributeValue(null, "version") ?: "UNKNOWN"
                    "cid_value" -> cidVal = parser.getAttributeValue(null, "value") ?: "N/A"
                    "step" -> {
                        steps.add(
                            FlashStep(
                                operation = parser.getAttributeValue(null, "operation") ?: "",
                                partition = parser.getAttributeValue(null, "partition") ?: "",
                                filename = parser.getAttributeValue(null, "filename") ?: "",
                                md5 = parser.getAttributeValue(null, "md5") ?: "",
                                varCmd = parser.getAttributeValue(null, "var") ?: ""
                            )
                        )
                    }
                }
            }
            event = parser.next()
        }
        return ParsedFlashXml(model, swVer, cidVal, steps)
    }

    fun computeMd5(inputStream: InputStream): String {
        val md = MessageDigest.getInstance("MD5")
        val buf = ByteArray(65536)
        while (true) {
            val read = inputStream.read(buf)
            if (read <= 0) break
            md.update(buf, 0, read)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
