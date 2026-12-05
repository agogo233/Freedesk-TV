package com.freedesk.tv

import org.json.JSONObject

/** The stored key remains stable for history; the original key is the plugin ABI. Never grants execution. */
internal data class MergedSourceIdentity(val siteKey: String, val base: String, val flags: List<String>?) {
    companion object {
        fun read(site: JSONObject, base: String, storedKey: String): MergedSourceIdentity {
            val meta = site.optJSONObject("_freedesk") ?: return MergedSourceIdentity(storedKey, base, null)
            require(meta.optInt("schemaVersion") == 1) { "合并来源身份版本不支持" }
            val original = meta.getString("originalSiteKey")
            require(original.isNotBlank() && original.length <= 256 && original.none { it.isISOControl() }) { "原始站点身份无效" }
            val originalBase = CatalogParser.httpUrl(meta.getString("configBase"))
            return MergedSourceIdentity(original, originalBase, if (meta.has("flags")) playbackFlags(meta.opt("flags")) else null)
        }
    }
}
