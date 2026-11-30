package com.jarvisvoice.app.device

import com.jarvisvoice.app.util.JarvisLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

private const val TAG = "AliasStore"

/**
 * User-taught app aliases and phrase replacements, ported unchanged from
 * 4.21.7 `AliasStore.java` (same JSON file format, same lookup semantics).
 *
 * The only change vs the original: the two silently swallowed exceptions in
 * `load`/`save` are now logged via [JarvisLog] instead of disappearing.
 * Normalisation uses [ArabicText.norm] (the `CommandRouter.norm` logic)
 * instead of depending on the offline router module.
 */
class AliasStore {

    private val map = LinkedHashMap<String, Alias>()

    class Alias {
        var label: String? = null
        var phrase: String = ""
        var pkg: String? = null
        var replacement: String? = null
    }

    fun save(file: File) {
        try {
            val array = JSONArray()
            for (alias in map.values) {
                val obj = JSONObject()
                obj.put("phrase", alias.phrase)
                if (alias.pkg != null) obj.put("pkg", alias.pkg)
                if (alias.label != null) obj.put("label", alias.label)
                if (alias.replacement != null) obj.put("replacement", alias.replacement)
                array.put(obj)
            }
            file.outputStream().use { out ->
                out.write(array.toString(2).toByteArray(StandardCharsets.UTF_8))
            }
        } catch (e: Exception) {
            JarvisLog.e(TAG, "save failed for ${file.path}", e)
        }
    }

    fun putAppAlias(phrase: String, pkg: String, label: String) {
        val alias = Alias()
        alias.phrase = ArabicText.norm(phrase)
        alias.pkg = pkg
        alias.label = label
        map[alias.phrase] = alias
    }

    fun putReplacement(phrase: String, replacement: String) {
        val alias = Alias()
        alias.phrase = ArabicText.norm(phrase)
        alias.replacement = replacement
        map[alias.phrase] = alias
    }

    fun remove(phrase: String): Boolean = map.remove(ArabicText.norm(phrase)) != null

    fun all(): List<Alias> = ArrayList(map.values)

    fun size(): Int = map.size

    fun lookup(phrase: String?): Alias? {
        if (phrase.isNullOrEmpty()) return null
        map[phrase]?.let { return it }
        if (phrase.length < 5) return null
        var best: Alias? = null
        var bestDist = Int.MAX_VALUE
        var tied = false
        for (alias in map.values) {
            val dist = phraseDistance(phrase, alias.phrase)
            if (dist < bestDist) {
                tied = false
                best = alias
                bestDist = dist
            } else if (dist == bestDist) {
                tied = true
            }
        }
        if (bestDist > 1 || tied) return null
        return best
    }

    private fun phraseDistance(a: String, b: String): Int {
        val wordsA = a.split(" ")
        val wordsB = b.split(" ")
        if (wordsA.isEmpty() || wordsB.isEmpty()) return 99
        var worst = 0
        for (wordA in wordsA) {
            var bestForWord = 99
            for (wordB in wordsB) {
                bestForWord = minOf(bestForWord, AppResolver.editDist(wordA, wordB, 2))
            }
            worst = maxOf(worst, bestForWord)
        }
        return worst
    }

    companion object {
        fun load(file: File?): AliasStore {
            val store = AliasStore()
            if (file != null) {
                try {
                    if (file.exists()) {
                        val bytes = file.readBytes()
                        val array = JSONArray(String(bytes, StandardCharsets.UTF_8))
                        for (i in 0 until array.length()) {
                            val obj = array.getJSONObject(i)
                            val alias = Alias()
                            alias.phrase = obj.optString("phrase", "")
                            alias.pkg = obj.optString("pkg", null)
                            alias.label = obj.optString("label", null)
                            alias.replacement = obj.optString("replacement", null)
                            if (alias.phrase.isNotEmpty()) {
                                store.map[alias.phrase] = alias
                            }
                        }
                        return store
                    }
                } catch (e: Exception) {
                    JarvisLog.e(TAG, "load failed for ${file.path}", e)
                }
            }
            return store
        }
    }
}
