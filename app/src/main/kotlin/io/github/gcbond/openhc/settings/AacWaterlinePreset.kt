package io.github.gcbond.openhc.settings

/**
 * AAC/无线投屏时的双水位预设。界面只暴露三档，具体毫秒数固定，避免车主陷入参数细节。
 *
 * 低延迟适合 5GHz 很干净、视频码率低的场景；均衡是默认；抗卡顿给断流多、宁愿晚一点的场景。
 */
enum class AacWaterlinePreset(
    val key: String,
    val normalStartMillis: Int,
    val normalTargetMillis: Int,
    val normalMaxMillis: Int,
    val guardStartMillis: Int,
    val guardTargetMillis: Int,
    val guardMaxMillis: Int,
    val trackMillis: Int,
) {
    LOW("low", 400, 400, 700, 700, 700, 1_000, 120),
    BALANCED("balanced", 600, 600, 1_000, 800, 800, 1_200, 150),
    ANTI_STALL("anti_stall", 700, 700, 1_000, 900, 900, 1_300, 150),
    ;

    companion object {
        val DEFAULT = BALANCED
        fun parse(text: String?): AacWaterlinePreset = entries.firstOrNull { it.key == text } ?: DEFAULT
    }
}
