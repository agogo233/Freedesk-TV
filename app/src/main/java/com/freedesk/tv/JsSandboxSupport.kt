package com.freedesk.tv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * drpy2 / cat.js (ESM) 沙箱运行时增强支持（纯 Kotlin，API 21+ 兼容，双工程共享）。
 *
 * 1. [JsModulePreprocessor]：将 ES Module `import`/`export` 轻量安全转译为受控 CommonJS；
 * 2. [JsScopedStorage]：按 sourceId 隔离的持久化 `localStorage`（单源 256 KiB 上限）；
 * 3. [JsCryptoBridge]：原生 JVM 密码学与编码桥接（MD5/SHA1/SHA256/AES/Base64/GBK）；
 * 4. [JsBootstrapV2]：内置白名单 `require()`、`CryptoJS`、`cheerio`（桥接宿主 Jsoup）、`fetch`、`jsp`、`request`。
 */
internal object JsModulePreprocessor {
    private val IMPORT_STAR = Regex("""(?m)^\s*import\s+\*\s+as\s+([A-Za-z_$][\w$]*)\s+from\s+['"]([^'"]+)['"]\s*;?""")
    private val IMPORT_DEFAULT = Regex("""(?m)^\s*import\s+([A-Za-z_$][\w$]*)\s+from\s+['"]([^'"]+)['"]\s*;?""")
    private val IMPORT_NAMED = Regex("""(?m)^\s*import\s+\{([^}]+)\}\s+from\s+['"]([^'"]+)['"]\s*;?""")
    private val EXPORT_DEFAULT_FN = Regex("""(?m)^\s*export\s+default\s+""")
    private val EXPORT_NAMED_FN = Regex("""(?m)^\s*export\s+(async\s+)?function\s+([A-Za-z_$][\w$]*)""")
    private val EXPORT_NAMED_VAR = Regex("""(?m)^\s*export\s+(?:const|let|var)\s+([A-Za-z_$][\w$]*)""")

    fun preprocess(rawScript: String): String {
        var s = rawScript.removePrefix("\uFEFF")
        var hadExport = false

        s = IMPORT_STAR.replace(s) { m ->
            "var ${m.groupValues[1]} = require(${quoteJs(m.groupValues[2])});"
        }
        s = IMPORT_DEFAULT.replace(s) { m ->
            "var ${m.groupValues[1]} = require(${quoteJs(m.groupValues[2])});"
        }
        s = IMPORT_NAMED.replace(s) { m ->
            val bindings = m.groupValues[1].split(',').mapNotNull { part ->
                val clean = part.trim()
                if (clean.isEmpty()) null
                else if (" as " in clean) {
                    val left = clean.substringBefore(" as ").trim()
                    val right = clean.substringAfter(" as ").trim()
                    "$left: $right"
                } else clean
            }.joinToString(", ")
            "var { $bindings } = require(${quoteJs(m.groupValues[2])});"
        }

        if (EXPORT_DEFAULT_FN.containsMatchIn(s)) {
            hadExport = true
            s = EXPORT_DEFAULT_FN.replace(s, "module.exports = ")
        }

        val exportedNames = mutableListOf<String>()
        s = EXPORT_NAMED_FN.replace(s) { m ->
            hadExport = true
            val asyncPrefix = m.groupValues[1]
            val name = m.groupValues[2]
            exportedNames += name
            "${asyncPrefix}function $name"
        }
        s = EXPORT_NAMED_VAR.replace(s) { m ->
            hadExport = true
            val name = m.groupValues[1]
            exportedNames += name
            "var $name"
        }

        if (exportedNames.isNotEmpty() || (hadExport && s.contains("__jsEvalReturn"))) {
            val tail = StringBuilder("\n")
            exportedNames.distinct().forEach { name ->
                tail.append("exports.").append(name).append(" = ").append(name).append(";\n")
            }
            if (s.contains("__jsEvalReturn")) {
                tail.append("if (typeof __jsEvalReturn === 'function' && (!module.exports || typeof module.exports.home !== 'function')) { module.exports = __jsEvalReturn(); }\n")
            }
            s += tail.toString()
        }
        return s
    }

    private fun quoteJs(value: String): String =
        JSONObject().put("v", value).toString().let { it.substring(it.indexOf(':') + 1, it.length - 1) }
}

internal class JsScopedStorage(
    private val storageFile: File?,
) {
    private val map = linkedMapOf<String, String>()
    private var loaded = false

    companion object {
        private const val MAX_BYTES = 256 * 1024
        private const val MAX_KEYS = 256

        fun forSource(context: Context?, sourceTag: String): JsScopedStorage {
            if (context == null) return JsScopedStorage(null)
            val digest = stableId("js-storage", sourceTag)
            val dir = File(context.applicationContext.filesDir, "js-storage")
            return JsScopedStorage(File(dir, "$digest.json"))
        }
    }

    fun handle(rawJson: String): String {
        ensureLoaded()
        val req = runCatching { JSONObject(rawJson) }.getOrNull() ?: return ""
        val op = req.optString("op")
        val key = req.optString("key")
        return when (op) {
            "get" -> if (key in map) JSONObject().put("found", true).put("value", map[key]).toString()
            else JSONObject().put("found", false).toString()
            "set" -> {
                val value = req.optString("value")
                if (key.isNotEmpty() && key.length <= 256 && value.length <= 64 * 1024 && (key in map || map.size < MAX_KEYS)) {
                    map[key] = value
                    if (serializedSize() > MAX_BYTES) map.remove(key) else persist()
                }
                "ok"
            }
            "remove" -> {
                if (map.remove(key) != null) persist()
                "ok"
            }
            "clear" -> {
                if (map.isNotEmpty()) { map.clear(); persist() }
                "ok"
            }
            "keys" -> JSONArray(map.keys.toList()).toString()
            else -> ""
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val file = storageFile ?: return
        if (!file.isFile) return
        runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val keys = obj.keys()
            while (keys.hasNext() && map.size < MAX_KEYS) {
                val k = keys.next()
                map[k] = obj.optString(k)
            }
        }
    }

    private fun serializedSize(): Int = JSONObject(map as Map<*, *>).toString().toByteArray(Charsets.UTF_8).size

    private fun persist() {
        val file = storageFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val payload = JSONObject(map as Map<*, *>).toString()
            if (payload.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}

internal object JsCryptoBridge {
    private val HEX = "0123456789abcdef".toCharArray()

    fun handle(rawJson: String): String {
        val req = runCatching { JSONObject(rawJson) }.getOrNull() ?: return ""
        return when (req.optString("op").lowercase()) {
            "md5" -> digestHex("MD5", req.optString("data"))
            "sha1" -> digestHex("SHA-1", req.optString("data"))
            "sha256" -> digestHex("SHA-256", req.optString("data"))
            "b64enc" -> encodeBase64(req.optString("data").toByteArray(Charsets.UTF_8))
            "b64dec" -> decodeBase64(req.optString("data"))?.toString(Charsets.UTF_8).orEmpty()
            "hex2utf8" -> hexToBytes(req.optString("data"))?.toString(Charsets.UTF_8).orEmpty()
            "utf82hex" -> bytesToHex(req.optString("data").toByteArray(Charsets.UTF_8))
            "gbkdec" -> {
                val bytes = decodeBase64(req.optString("data")) ?: hexToBytes(req.optString("data"))
                if (bytes != null) runCatching { String(bytes, Charset.forName("GBK")) }.getOrDefault("") else ""
            }
            "aesenc" -> aesTransform(
                encrypt = true,
                input = req.optString("data"),
                keyText = req.optString("key"),
                ivText = req.optString("iv"),
                mode = req.optString("mode", "CBC"),
                padding = req.optString("padding", "PKCS5Padding"),
                outEncoding = req.optString("encoding", "base64"),
            )
            "aesdec" -> aesTransform(
                encrypt = false,
                input = req.optString("data"),
                keyText = req.optString("key"),
                ivText = req.optString("iv"),
                mode = req.optString("mode", "CBC"),
                padding = req.optString("padding", "PKCS5Padding"),
                outEncoding = req.optString("encoding", "base64"),
            )
            else -> ""
        }
    }

    private fun digestHex(alg: String, text: String): String =
        bytesToHex(MessageDigest.getInstance(alg).digest(text.toByteArray(Charsets.UTF_8)))

    private fun aesTransform(
        encrypt: Boolean,
        input: String,
        keyText: String,
        ivText: String,
        mode: String,
        padding: String,
        outEncoding: String,
    ): String = runCatching {
        val m = if (mode.equals("ECB", true)) "ECB" else "CBC"
        val p = when {
            padding.equals("NoPadding", true) -> "NoPadding"
            else -> "PKCS5Padding"
        }
        val keyBytes = normalizeAesKey(keyText.toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/$m/$p")
        val secretKey = SecretKeySpec(keyBytes, "AES")
        if (m == "ECB") {
            cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, secretKey)
        } else {
            val ivRaw = ivText.toByteArray(Charsets.UTF_8)
            val iv16 = ByteArray(16)
            System.arraycopy(ivRaw, 0, iv16, 0, minOf(ivRaw.size, 16))
            cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(iv16))
        }
        if (encrypt) {
            val out = cipher.doFinal(input.toByteArray(Charsets.UTF_8))
            if (outEncoding.equals("hex", true)) bytesToHex(out) else encodeBase64(out)
        } else {
            val cipherBytes = if (outEncoding.equals("hex", true)) {
                hexToBytes(input) ?: return ""
            } else {
                decodeBase64(input) ?: hexToBytes(input) ?: return ""
            }
            cipher.doFinal(cipherBytes).toString(Charsets.UTF_8)
        }
    }.getOrDefault("")

    private fun normalizeAesKey(raw: ByteArray): ByteArray {
        val size = when {
            raw.size <= 16 -> 16
            raw.size <= 24 -> 24
            else -> 32
        }
        val out = ByteArray(size)
        System.arraycopy(raw, 0, out, 0, minOf(raw.size, size))
        return out
    }

    internal fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(out)
    }

    internal fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.filterNot { it.isWhitespace() }
        if (clean.length % 2 != 0 || clean.isEmpty()) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    internal fun encodeBase64(bytes: ByteArray): String {
        val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            out.append(table[b0 ushr 2])
            out.append(table[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            out.append(if (i + 1 < bytes.size) table[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            out.append(if (i + 2 < bytes.size) table[b2 and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    internal fun decodeBase64(raw: String): ByteArray? {
        val decoded = ConfigEnvelopeDecoder.decodeBase64Text(raw)
        if (decoded != null) {
            // 对纯 UTF-8 文本快速返回；若含任意二进制字节（如 AES 密文），走字节级解码器
        }
        val clean = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch.isWhitespace() -> Unit
                ch == '-' -> clean.append('+')
                ch == '_' -> clean.append('/')
                (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '+' || ch == '/' || ch == '=' -> clean.append(ch)
                else -> return null
            }
        }
        val len = clean.length
        if (len < 4) return null
        val mod = len % 4
        if (mod == 1) return null
        if (mod > 0) repeat(4 - mod) { clean.append('=') }
        val out = java.io.ByteArrayOutputStream((clean.length * 3) / 4)
        var i = 0
        while (i < clean.length) {
            val c0 = b64Idx(clean[i])
            val c1 = b64Idx(clean[i + 1])
            val c2c = clean[i + 2]
            val c3c = clean[i + 3]
            if (c0 < 0 || c1 < 0) return null
            out.write((c0 shl 2) or (c1 ushr 4))
            if (c2c != '=') {
                val c2 = b64Idx(c2c)
                if (c2 < 0) return null
                out.write(((c1 and 0x0F) shl 4) or (c2 ushr 2))
                if (c3c != '=') {
                    val c3 = b64Idx(c3c)
                    if (c3 < 0) return null
                    out.write(((c2 and 0x03) shl 6) or c3)
                }
            }
            i += 4
        }
        return out.toByteArray()
    }

    private fun b64Idx(c: Char): Int = when (c) {
        in 'A'..'Z' -> c.code - 'A'.code
        in 'a'..'z' -> c.code - 'a'.code + 26
        in '0'..'9' -> c.code - '0'.code + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }
}

/** 叠加在 JsSpider 原有 BOOTSTRAP 之上的 Profile v2（drpy2 / cat.js ESM 垫片）。 */
internal object JsBootstrapV2 {
    val SCRIPT: String = """
        // === Freedesk JS Profile v2 (drpy2 / cat.js ESM 兼容层) ===
        globalThis.jsp = { pdfa: globalThis.pdfa, pdfh: globalThis.pdfh, pd: globalThis.pd };
        globalThis.atob = function(s) { return __crypto(JSON.stringify({ op: 'b64dec', data: String(s == null ? '' : s) })); };
        globalThis.btoa = function(s) { return __crypto(JSON.stringify({ op: 'b64enc', data: String(s == null ? '' : s) })); };
        globalThis.base64Encode = globalThis.btoa;
        globalThis.base64Decode = globalThis.atob;
        globalThis.md5X = function(s) { return __crypto(JSON.stringify({ op: 'md5', data: String(s == null ? '' : s) })); };
        globalThis.request = function(url, options) {
            var r = globalThis.req(url, options || {});
            return r && typeof r.content === 'string' ? r.content : '';
        };
        globalThis.post = function(url, options) {
            var o = Object.assign({}, options || {}, { method: 'POST' });
            return globalThis.request(url, o);
        };
        globalThis.getCode = globalThis.request;
        globalThis.fetch = function(url, options) {
            try {
                var r = globalThis.req(url, options || {});
                var body = r && typeof r.content === 'string' ? r.content : '';
                var code = r && typeof r.code === 'number' ? r.code : 200;
                return Promise.resolve({
                    ok: code >= 200 && code < 300,
                    status: code,
                    headers: (r && r.headers) || {},
                    text: function() { return Promise.resolve(body); },
                    json: function() { return Promise.resolve(JSON.parse(body || '{}')); }
                });
            } catch (e) {
                return Promise.reject(e);
            }
        };
        globalThis.localStorage = {
            getItem: function(k) {
                var res = JSON.parse(__storage(JSON.stringify({ op: 'get', key: String(k) })) || '{"found":false}');
                return res.found ? res.value : null;
            },
            setItem: function(k, v) { __storage(JSON.stringify({ op: 'set', key: String(k), value: String(v) })); },
            removeItem: function(k) { __storage(JSON.stringify({ op: 'remove', key: String(k) })); },
            clear: function() { __storage(JSON.stringify({ op: 'clear' })); }
        };
        // 原生 CryptoJS 兼容垫片
        var __CryptoJS = (function() {
            function WordWrap(str, enc) { this.str = String(str == null ? '' : str); this.enc = enc || 'utf8'; }
            WordWrap.prototype.toString = function(encoder) {
                if (encoder && encoder._type === 'base64') return this.enc === 'base64' ? this.str : globalThis.btoa(this.str);
                if (encoder && encoder._type === 'hex') return this.enc === 'hex' ? this.str : __crypto(JSON.stringify({ op: 'utf82hex', data: this.str }));
                return this.str;
            };
            var enc = {
                Utf8: { _type: 'utf8', parse: function(s) { return new WordWrap(s, 'utf8'); }, stringify: function(w) { return w ? w.str : ''; } },
                Base64: { _type: 'base64', parse: function(s) { return new WordWrap(globalThis.atob(s), 'utf8'); }, stringify: function(w) { return w ? globalThis.btoa(w.str) : ''; } },
                Hex: { _type: 'hex', parse: function(s) { return new WordWrap(__crypto(JSON.stringify({ op: 'hex2utf8', data: String(s) })), 'utf8'); }, stringify: function(w) { return w ? __crypto(JSON.stringify({ op: 'utf82hex', data: w.str })) : ''; } },
                Latin1: { _type: 'utf8', parse: function(s) { return new WordWrap(s, 'utf8'); }, stringify: function(w) { return w ? w.str : ''; } }
            };
            return {
                enc: enc,
                mode: { CBC: 'CBC', ECB: 'ECB' },
                pad: { Pkcs7: 'PKCS5Padding', NoPadding: 'NoPadding' },
                MD5: function(s) { return new WordWrap(__crypto(JSON.stringify({ op: 'md5', data: typeof s === 'string' ? s : (s && s.str || '') })), 'hex'); },
                SHA1: function(s) { return new WordWrap(__crypto(JSON.stringify({ op: 'sha1', data: typeof s === 'string' ? s : (s && s.str || '') })), 'hex'); },
                SHA256: function(s) { return new WordWrap(__crypto(JSON.stringify({ op: 'sha256', data: typeof s === 'string' ? s : (s && s.str || '') })), 'hex'); },
                AES: {
                    encrypt: function(data, key, cfg) {
                        var c = cfg || {};
                        var raw = __crypto(JSON.stringify({
                            op: 'aesenc',
                            data: typeof data === 'string' ? data : (data && data.str || ''),
                            key: typeof key === 'string' ? key : (key && key.str || ''),
                            iv: c.iv ? (typeof c.iv === 'string' ? c.iv : (c.iv.str || '')) : '',
                            mode: c.mode || 'CBC',
                            padding: c.padding || 'PKCS5Padding',
                            encoding: 'base64'
                        }));
                        return new WordWrap(raw, 'base64');
                    },
                    decrypt: function(data, key, cfg) {
                        var c = cfg || {};
                        var raw = __crypto(JSON.stringify({
                            op: 'aesdec',
                            data: typeof data === 'string' ? data : (data && data.str || ''),
                            key: typeof key === 'string' ? key : (key && key.str || ''),
                            iv: c.iv ? (typeof c.iv === 'string' ? c.iv : (c.iv.str || '')) : '',
                            mode: c.mode || 'CBC',
                            padding: c.padding || 'PKCS5Padding',
                            encoding: 'base64'
                        }));
                        return new WordWrap(raw, 'utf8');
                    }
                }
            };
        })();
        globalThis.CryptoJS = __CryptoJS;
        // 轻量 cheerio 兼容层（委托宿主原生 Jsoup pdfa/pdfh/pd）
        var __cheerio = {
            load: function(html) {
                var doc = String(html == null ? '' : html);
                function wrap(items) {
                    return {
                        length: items.length,
                        get: function(i) { return items[i]; },
                        eq: function(i) { return wrap(items[i] != null ? [items[i]] : []); },
                        first: function() { return wrap(items.length ? [items[0]] : []); },
                        each: function(cb) { for (var i = 0; i < items.length; i++) cb(i, items[i]); return this; },
                        map: function(cb) { var out = []; for (var i = 0; i < items.length; i++) out.push(cb(i, items[i])); return { get: function() { return out; } }; },
                        text: function() { return items.length ? globalThis.pdfh(items[0], 'body&&Text') : ''; },
                        html: function() { return items.length ? items[0] : ''; },
                        attr: function(name) { return items.length ? globalThis.pdfh(items[0], '*&&' + name) : ''; },
                        find: function(sel) { return items.length ? wrap(globalThis.pdfa(items[0], sel)) : wrap([]); }
                    };
                }
                var $ = function(sel) {
                    if (typeof sel === 'string' && sel.trim().startsWith('<')) return wrap([sel]);
                    return wrap(globalThis.pdfa(doc, String(sel || '')));
                };
                $.html = function() { return doc; };
                return $;
            }
        };
        var __catShim = {
            _: {
                isEmpty: function(v) { return v == null || v === '' || (Array.isArray(v) && v.length === 0) || (typeof v === 'object' && Object.keys(v).length === 0); },
                each: function(col, fn) { if (Array.isArray(col)) col.forEach(fn); else if (col && typeof col === 'object') Object.keys(col).forEach(function(k) { fn(col[k], k); }); },
                map: function(col, fn) { return Array.isArray(col) ? col.map(fn) : []; }
            },
            load: __cheerio.load,
            Crypto: __CryptoJS,
            default: { load: __cheerio.load, Crypto: __CryptoJS }
        };
        globalThis.require = function(name) {
            var k = String(name || '').trim().toLowerCase();
            if (k.indexOf('crypto') >= 0) return __CryptoJS;
            if (k.indexOf('cheerio') >= 0 || k.indexOf('htmlparser') >= 0) return __cheerio;
            if (k.indexOf('cat.js') >= 0 || k.indexOf('catvod') >= 0 || k.indexOf('lodash') >= 0) return __catShim;
            if (k.indexOf('json5') >= 0) return { parse: function(t) { return JSON.parse(t); }, stringify: JSON.stringify };
            if (k.indexOf('gbk') >= 0) return { decode: function(b64) { return __crypto(JSON.stringify({ op: 'gbkdec', data: String(b64 || '') })); } };
            throw new Error('模块未在安全白名单中: ' + name);
        };
    """.trimIndent()
}
