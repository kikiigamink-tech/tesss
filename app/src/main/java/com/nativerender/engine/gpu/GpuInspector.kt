package com.nativerender.engine.gpu

import com.nativerender.engine.model.GpuInfo
import com.nativerender.engine.model.HardwareAccelType
import org.json.JSONObject

object GpuInspector {

    private val SOFTWARE_TOKENS = listOf(
        "swiftshader",
        "llvmpipe",
        "softpipe",
        "software",
        "mesa offscreen",
        "subzero",
        "warp"
    )

    fun parseFromJs(rawJson: String): GpuInfo {
        val cleaned = rawJson.trim()
            .removeSurrounding(""")
            .replace("\\"", """)
            .replace("\\\\", "\\")

        return runCatching {
            val o = JSONObject(cleaned)
            val webgl2 = o.optBoolean("webgl2Supported", false)
            val vendor = o.optString("vendor", "Unknown")
            val renderer = o.optString("renderer", "Unknown")
            val maxTex = o.optInt("maxTextureSize", 0)
            val maxRb = o.optInt("maxRenderbufferSize", 0)
            val rawDetails = o.optString("rawDetails", "")

            val combined = "$vendor $renderer".lowercase()
            val accel = when {
                !webgl2 -> HardwareAccelType.SOFTWARE_RENDERER
                SOFTWARE_TOKENS.any { combined.contains(it) } -> HardwareAccelType.SOFTWARE_RENDERER
                renderer.equals("Unknown", ignoreCase = true) -> HardwareAccelType.UNKNOWN
                else -> HardwareAccelType.HARDWARE_GPU
            }

            GpuInfo(
                webgl2Supported = webgl2,
                vendor = vendor,
                renderer = renderer,
                maxTextureSize = maxTex,
                maxRenderbufferSize = maxRb,
                accelType = accel,
                rawDetails = rawDetails
            )
        }.getOrElse {
            GpuInfo(
                webgl2Supported = false,
                vendor = "Parse Error",
                renderer = "Unknown",
                accelType = HardwareAccelType.UNKNOWN,
                rawDetails = it.message.orEmpty()
            )
        }
    }
}
