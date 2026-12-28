package com.birdalarm.bird_alarm

import android.content.Context

object BirdAlarmAssets {
    /**
     * Flutter 版把 asset 打在 APK 的 flutter_assets/assets/ 下，原生 prefs 里存的是带这个前缀的路径。
     * 覆盖安装后、第一次打开 App 重新下发音库之前，响铃可能还拿着旧路径，播放和取鸟名时都先去掉它。
     */
    const val LEGACY_PREFIX = "flutter_assets/assets/"

    private const val SA = "https://creativecommons.org/licenses/by-nc-sa/4.0/"
    private const val ND = "https://creativecommons.org/licenses/by-nc-nd/4.0/"

    /** 按 xeno-canto 各录音页上的署名和授权登记。 */
    val starters = listOf(
        starter("cuculus_micropterus", "四声杜鹃", "Indian Cuckoo", "Cuculus micropterus", "1101770", "Bo Shunqi 薄顺奇", SA),
        starter("cuculus_canorus", "大杜鹃", "Common Cuckoo", "Cuculus canorus", "1102893", "brickegickel", SA),
        starter("spilornis_cheela", "蛇雕", "Crested Serpent Eagle", "Spilornis cheela", "1094944", "Bo Shunqi 薄顺奇", SA),
        starter("francolinus_pintadeanus", "中华鹧鸪", "Chinese Francolin", "Francolinus pintadeanus", "1034127", "Ding Li Yong", ND),
        starter("horornis_fortipes", "强脚树莺", "Brown-flanked Bush Warbler", "Horornis fortipes", "1088414", "wu555", SA),
        starter("horornis_canturians", "远东树莺", "Manchurian Bush Warbler", "Horornis canturians", "1041519", "Lim Ying Hien 林勇贤", ND),
        starter("parus_cinereus", "大山雀", "Cinereous Tit", "Parus cinereus", "1093376", "Ashwini Bhatia", SA),
        starter("dacelo_novaeguineae", "笑翠鸟", "Laughing Kookaburra", "Dacelo novaeguineae", "1086676", "Marc Anderson", ND),
        starter("psophodes_olivaceus", "绿啸冠鸫", "Eastern Whipbird", "Psophodes olivaceus", "1088985", "Marc Anderson", ND),
        starter("eudynamys_scolopaceus", "噪鹃", "Asian Koel", "Eudynamys scolopaceus", "1101779", "Bo Shunqi 薄顺奇", SA),
    )

    private fun starter(file: String, cn: String, en: String, sci: String, xc: String, recordist: String, license: String) = BirdSound(
        id = "starter-" + file.replace('_', '-'),
        cnName = cn, enName = en, sciName = sci,
        source = "内置鸟鸣 · xeno-canto #$xc",
        assetPath = "sounds/$file.m4a",
        credit = RecordingCredit(recordist, "https://xeno-canto.org/$xc", license),
    )

    val sounds: List<String> get() = starters.mapNotNull { it.assetPath }

    /** 响铃通知里的鸟名：先查 App 下发的「路径 → 中文名」（下载的鸟鸣在这里），再按文件名查内置表。 */
    fun cnNameFor(context: Context, assetPath: String?): String {
        if (assetPath.isNullOrEmpty()) return "鸟鸣"
        try {
            val raw = nativePrefs(context).getString("sound_names", null)
            if (!raw.isNullOrEmpty()) {
                val name = org.json.JSONObject(raw).optString(assetPath)
                if (name.isNotEmpty()) return name
            }
        } catch (_: Exception) {
        }
        val fileName = assetPath.substringAfterLast('/')
        return starters.firstOrNull { it.assetPath?.substringAfterLast('/') == fileName }?.cnName ?: "鸟鸣"
    }
}
