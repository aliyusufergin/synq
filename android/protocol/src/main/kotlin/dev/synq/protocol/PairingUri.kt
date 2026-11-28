package dev.synq.protocol

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** The pairing URI shown as a QR code, PROTOCOL.md section 6. */
data class PairingUri(
    val fingerprint: String,
    val token: String,
    val port: Int,
    val hosts: List<String>,
    val name: String?,
) {
    class ParseException(val kind: Kind) : Exception(kind.name) {
        enum class Kind { INVALID, UNSUPPORTED }
    }

    override fun toString(): String = buildString {
        append("synq://pair?v=1&fp=").append(fingerprint).append("&t=").append(token)
        append("&p=").append(port).append("&h=").append(hosts.joinToString(",") { enc(it) })
        if (name != null) append("&n=").append(enc(name))
    }

    companion object {
        private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

        fun parse(s: String): PairingUri {
            fun invalid(): Nothing = throw ParseException(ParseException.Kind.INVALID)
            val uri = try { URI(s) } catch (e: Exception) { invalid() }
            if (uri.scheme != "synq" || uri.host != "pair") invalid()
            if (!(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")) invalid()
            val raw = uri.rawQuery ?: invalid()
            val q = LinkedHashMap<String, String>()
            for (part in raw.split("&")) {
                if (part.isEmpty()) continue
                val i = part.indexOf('=')
                val k = if (i < 0) part else part.substring(0, i)
                val v = if (i < 0) "" else part.substring(i + 1)
                val dk = try { URLDecoder.decode(k, Charsets.UTF_8) } catch (e: Exception) { invalid() }
                // URLDecoder turns '+' into ' '; the URI uses %20 for spaces, and '+' is invalid in fp/token anyway.
                val dv = try { URLDecoder.decode(v.replace("+", "%2B"), Charsets.UTF_8) } catch (e: Exception) { invalid() }
                q.putIfAbsent(dk, dv)
            }
            val v = q["v"] ?: invalid()
            val vi = v.toIntOrNull()?.takeIf { it.toString() == v } ?: invalid()
            if (vi != 1) throw ParseException(ParseException.Kind.UNSUPPORTED)
            val fp = q["fp"]?.takeIf { it.length == 43 && Base64Url.decode(it)?.size == 32 } ?: invalid()
            val t = q["t"]?.takeIf { it.length == 22 && Base64Url.decode(it)?.size == 16 } ?: invalid()
            val p = q["p"]?.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toIntOrNull()
                ?.takeIf { it in 1..65535 } ?: invalid()
            val hosts = (q["h"] ?: invalid()).split(",")
            if (hosts.any { it.isEmpty() }) invalid()
            return PairingUri(fp, t, p, hosts, q["n"])
        }
    }
}
