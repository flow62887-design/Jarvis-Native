package com.jarvisvoice.app.device

/**
 * App name resolution, ported from 4.21.7 `AppResolver.java`.
 *
 * Defect 28 fix: the built-in alias table no longer contains the test /
 * placeholder entries that pointed at an app which does not exist — the
 * five rows for a made-up test app name were removed. Every remaining alias maps to a real,
 * resolvable app category; resolution still scores against the device's
 * actual installed-app list, so a stale alias can never resolve to
 * something that is not installed.
 *
 * Normalisation uses [ArabicText.norm] (the `CommandRouter.norm` logic)
 * instead of depending on the offline router module.
 */
object AppResolver {

    // Arabic spoken name -> English key used for package/label matching.
    private val BUILTIN_ALIASES = arrayOf(
        arrayOf("واتساب", "whatsapp"),
        arrayOf("واتس", "whatsapp"),
        arrayOf("واتس اب", "whatsapp"),
        arrayOf("فيسبوك", "facebook"),
        arrayOf("فيس بوك", "facebook"),
        arrayOf("فيس", "facebook"),
        arrayOf("انستجرام", "instagram"),
        arrayOf("انستغرام", "instagram"),
        arrayOf("انستا", "instagram"),
        arrayOf("يوتيوب", "youtube"),
        arrayOf("يو تيوب", "youtube"),
        arrayOf("تيك توك", "tiktok"),
        arrayOf("تيكتوك", "tiktok"),
        arrayOf("تليجرام", "telegram"),
        arrayOf("تيليجرام", "telegram"),
        arrayOf("سناب شات", "snapchat"),
        arrayOf("سناب", "snapchat"),
        arrayOf("ماسنجر", "messenger"),
        arrayOf("جوجل مابس", "maps"),
        arrayOf("خرايط", "maps"),
        arrayOf("الخرايط", "maps"),
        arrayOf("مابس", "maps"),
        arrayOf("الكاميرا", "camera"),
        arrayOf("كاميرا", "camera"),
        arrayOf("المعرض", "gallery"),
        arrayOf("الاستوديو", "gallery"),
        arrayOf("استوديو", "gallery"),
        arrayOf("الصور", "photos"),
        arrayOf("جيميل", "gmail"),
        arrayOf("الايميل", "mail"),
        arrayOf("كروم", "chrome"),
        arrayOf("التقويم", "calendar"),
        arrayOf("الساعه", "clock"),
        arrayOf("المنبه", "clock"),
        arrayOf("الملاحظات", "keep"),
        arrayOf("كيب", "keep"),
        arrayOf("سبوتيفاي", "spotify"),
        arrayOf("انجامي", "anghami"),
        arrayOf("اوبر", "uber"),
        arrayOf("كريم", "careem"),
        arrayOf("نتفليكس", "netflix"),
        arrayOf("شاهد", "shahid"),
        arrayOf("تويتر", "twitter"),
        arrayOf("اكس", "twitter"),
        arrayOf("تروكولر", "truecaller"),
        arrayOf("الاعدادات", "settings"),
        arrayOf("الملفات", "files"),
        arrayOf("الحاسبه", "calculator"),
        arrayOf("الحاسبة", "calculator"),
        arrayOf("بلاي ستور", "play"),
        arrayOf("متجر بلاي", "play"),
        arrayOf("الواتساب", "whatsapp"),
        arrayOf("الواتس", "whatsapp"),
        arrayOf("وتساب", "whatsapp"),
        arrayOf("وتس", "whatsapp"),
        arrayOf("الواتس اب", "whatsapp"),
        arrayOf("الفيسبوك", "facebook"),
        arrayOf("الفيس", "facebook"),
        arrayOf("فسبوك", "facebook"),
        arrayOf("فيسبوكك", "facebook"),
        arrayOf("الانستا", "instagram"),
        arrayOf("انستقرام", "instagram"),
        arrayOf("انستاغرام", "instagram"),
        arrayOf("الانستجرام", "instagram"),
        arrayOf("اليوتيوب", "youtube"),
        arrayOf("يوتوب", "youtube"),
        arrayOf("يوتيوب بريميوم", "youtube"),
        arrayOf("التيك توك", "tiktok"),
        arrayOf("التيكتوك", "tiktok"),
        arrayOf("تك توك", "tiktok"),
        arrayOf("التليجرام", "telegram"),
        arrayOf("التيليجرام", "telegram"),
        arrayOf("تلي", "telegram"),
        arrayOf("تيلي", "telegram"),
        arrayOf("السناب", "snapchat"),
        arrayOf("سنابشات", "snapchat"),
        arrayOf("السناب شات", "snapchat"),
        arrayOf("الماسنجر", "messenger"),
        arrayOf("مسنجر", "messenger"),
        arrayOf("جوجل", "google"),
        arrayOf("قوقل", "google"),
        arrayOf("جوجل ماب", "maps"),
        arrayOf("ماب", "maps"),
        arrayOf("معرض الصور", "gallery"),
        arrayOf("جاليري", "gallery"),
        arrayOf("الجيميل", "gmail"),
        arrayOf("جي ميل", "gmail"),
        arrayOf("الايميلات", "mail"),
        arrayOf("جوجل كروم", "chrome"),
        arrayOf("الكروم", "chrome"),
        arrayOf("الكلوك", "clock"),
        arrayOf("ساعة المنبه", "clock"),
        arrayOf("نوتس", "keep"),
        arrayOf("ملاحظات", "keep"),
        arrayOf("سبوتفاي", "spotify"),
        arrayOf("السبوتيفاي", "spotify"),
        arrayOf("سبوتيفي", "spotify"),
        arrayOf("الانجامي", "anghami"),
        arrayOf("انغامي", "anghami"),
        arrayOf("الاوبر", "uber"),
        arrayOf("أوبر", "uber"),
        arrayOf("النتفليكس", "netflix"),
        arrayOf("نتفلكس", "netflix"),
        arrayOf("التويتر", "twitter"),
        arrayOf("تويتر اكس", "twitter"),
        arrayOf("التروكولر", "truecaller"),
        arrayOf("ترو كولر", "truecaller"),
        arrayOf("الضبط", "settings"),
        arrayOf("ضبط الجهاز", "settings"),
        arrayOf("مدير الملفات", "files"),
        arrayOf("الفايلز", "files"),
        arrayOf("فايلز", "files"),
        arrayOf("الة حاسبه", "calculator"),
        arrayOf("اله حاسبه", "calculator"),
        arrayOf("كالكوليتور", "calculator"),
        arrayOf("المتجر", "play"),
        arrayOf("جوجل بلاي", "play"),
        arrayOf("البلاي ستور", "play"),
        arrayOf("بلايستور", "play"),
        arrayOf("ويز", "waze"),
        arrayOf("الويز", "waze"),
        arrayOf("ديسكورد", "discord"),
        arrayOf("ديسكور", "discord"),
        arrayOf("الديسكورد", "discord"),
        arrayOf("زوم", "zoom"),
        arrayOf("الزوم", "zoom"),
        arrayOf("زووم", "zoom"),
        arrayOf("تيمز", "teams"),
        arrayOf("التيمز", "teams"),
        arrayOf("لينكد ان", "linkedin"),
        arrayOf("لينكدإن", "linkedin"),
        arrayOf("شي ان", "shein"),
        arrayOf("شين", "shein"),
        arrayOf("شي إن", "shein"),
        arrayOf("امازون", "amazon"),
        arrayOf("الامازون", "amazon"),
        arrayOf("نون", "noon"),
        arrayOf("طلبات", "talabat"),
        arrayOf("جوميا", "jumia"),
        arrayOf("فودافون", "vodafone"),
        arrayOf("فودافون كاش", "vodafone"),
        arrayOf("انستاباي", "instapay"),
        arrayOf("انستا باي", "instapay")
    )

    class Resolution {
        val alternatives: MutableList<AppEntry> = mutableListOf()
        var ambiguous: Boolean = false
        var app: AppEntry? = null
        var score: Int = 0
    }

    class AppEntry(val label: String, val pkg: String)

    fun arToLatin(str: String): String {
        val sb = StringBuilder()
        for (c in str) {
            when (c) {
                '\u0627', '\u0639' -> sb.append('a')
                '\u0628' -> sb.append('b')
                '\u062A', '\u0637' -> sb.append('t')
                '\u062B', '\u0630' -> sb.append("th")
                '\u062C' -> sb.append('g')
                '\u062D', '\u0647' -> sb.append('h')
                '\u062E' -> sb.append("kh")
                '\u062F', '\u0636' -> sb.append('d')
                '\u0631' -> sb.append('r')
                '\u0632', '\u0638' -> sb.append('z')
                '\u0633', '\u0635' -> sb.append('s')
                '\u0634' -> sb.append("sh")
                '\u063A' -> sb.append("gh")
                '\u0641' -> sb.append('f')
                '\u0642' -> sb.append('q')
                '\u0643' -> sb.append('k')
                '\u0644' -> sb.append('l')
                '\u0645' -> sb.append('m')
                '\u0646' -> sb.append('n')
                '\u0648' -> sb.append('w')
                '\u064A' -> sb.append('y')
                else -> sb.append(c)
            }
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    fun skeleton(str: String): String {
        val sb = StringBuilder()
        for (c in str.lowercase()) {
            if (c.isDigit() || (c in 'a'..'z' && "aeiou".indexOf(c) < 0)) {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    fun editDist(str: String, str2: String, limit: Int): Int =
        ArabicText.editDist(str, str2, limit)

    fun parseSummary(str: String?): List<AppEntry> {
        val out = mutableListOf<AppEntry>()
        if (str == null) return out
        for (part in str.split(";")) {
            val idx = part.lastIndexOf('|')
            if (idx > 0 && idx < part.length - 1) {
                out.add(AppEntry(part.substring(0, idx).trim(), part.substring(idx + 1).trim()))
            }
        }
        return out
    }

    private fun score(norm: String, latin: String, entry: AppEntry, aliasKey: String?): Int {
        val entryNorm = ArabicText.norm(entry.label)
        if (entryNorm.isEmpty()) return 0
        if (aliasKey != null && entry.pkg.lowercase().contains(aliasKey)) return 100
        if (entryNorm == norm) return 90
        if (norm.length >= 3 && (entryNorm.contains(norm) || norm.contains(entryNorm))) return 70
        val queryWords = norm.split(" ")
        val labelWords = entryNorm.split(" ")
        var allWordsMatch = queryWords.isNotEmpty()
        for (word in queryWords) {
            if (word.length >= 3) {
                val found = labelWords.any { lw ->
                    lw.length >= 3 && editDist(word, lw, 1) <= 1
                }
                if (!found) {
                    allWordsMatch = false
                    break
                }
            }
        }
        var best = if (allWordsMatch) 60 else 0
        val skel = skeleton(latin)
        val skelLabel = skeleton(entry.label.lowercase())
        val skelPkg = skeleton(entry.pkg.lowercase())
        if (skel.length >= 4) {
            val dist = minOf(editDist(skel, skelLabel, 2), editDist(skel, skelPkg, 2))
            if (dist == 0) return maxOf(best, 80)
            if (dist == 1 && skel.length >= 5) return maxOf(best, 55)
            if (dist == 2 && skel.length >= 7) return maxOf(best, 45)
        }
        return best
    }

    fun resolve(
        query: String,
        apps: List<AppEntry>?,
        userAliases: List<AliasStore.Alias>?
    ): Resolution {
        val resolution = Resolution()
        val norm = ArabicText.norm(query)
        if (norm.isEmpty() || apps.isNullOrEmpty()) return resolution

        var aliasKey: String? = null
        if (userAliases != null) {
            for (alias in userAliases) {
                if (alias.pkg != null && ArabicText.norm(alias.phrase) == norm) {
                    aliasKey = alias.pkg
                    break
                }
            }
        }
        if (aliasKey == null) {
            for (row in BUILTIN_ALIASES) {
                if (ArabicText.norm(row[0]) == norm) {
                    aliasKey = row[1]
                    break
                }
            }
        }

        val latin = arToLatin(norm)
        val candidates = mutableListOf<AppEntry>()
        var bestApp: AppEntry? = null
        var bestScore = 0
        var secondScore = 0
        for (entry in apps) {
            val s = score(norm, latin, entry, aliasKey)
            if (s >= 45) candidates.add(entry)
            if (s > bestScore) {
                secondScore = bestScore
                bestApp = entry
                bestScore = s
            } else if (s > secondScore) {
                secondScore = s
            }
        }
        if (bestApp == null || bestScore < 45) return resolution
        for (entry in candidates) {
            if (entry !== bestApp &&
                score(norm, latin, entry, aliasKey) >= bestScore - 10 &&
                entry.pkg != bestApp.pkg
            ) {
                resolution.alternatives.add(entry)
            }
        }
        resolution.app = bestApp
        resolution.score = bestScore
        resolution.ambiguous = resolution.alternatives.isNotEmpty()
        return resolution
    }
}
