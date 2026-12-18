package io.winping.android.config

import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/** 仅允许显式局域网端点；ws/wss 同样受限，IPv6 按实际字节判定而非文本前缀。 */
internal object EndpointPolicy {

    enum class Check { OK, BLANK, LOOPBACK, NOT_PRIVATE, UNSUPPORTED }

    fun check(endpoint: String): Check {
        if (endpoint.isBlank()) return Check.BLANK
        val uri = parse(endpoint) ?: return Check.UNSUPPORTED
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return Check.UNSUPPORTED
        if (isLoopbackHost(host)) return Check.LOOPBACK
        return if (localTargetAllowed(uri)) Check.OK else Check.NOT_PRIVATE
    }

    /** 供传输适配器复用；域名必须解析后全为局域网地址，不能只凭后缀放行。 */
    fun localTargetAllowed(
        endpoint: String,
        resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    ): Boolean {
        val uri = parse(endpoint) ?: return false
        return localTargetAllowed(uri, resolve)
    }

    fun isLoopbackHost(host: String): Boolean {
        val normalized = host.removePrefix("[").removeSuffix("]").substringBefore('%')
        if (normalized.equals("localhost", ignoreCase = true)) return true
        val address = literalAddress(normalized) ?: return false
        return address.isLoopbackAddress
    }

    private fun localTargetAllowed(uri: URI): Boolean = localTargetAllowed(uri) {
        InetAddress.getAllByName(it).toList()
    }

    private fun localTargetAllowed(uri: URI, resolve: (String) -> List<InetAddress>): Boolean {
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return false
        val zone = host.substringAfter('%', "").takeIf { it.isNotBlank() }
        val normalized = host.removePrefix("[").removeSuffix("]").substringBefore('%')
        literalAddress(normalized)?.let { address ->
            return isLocalAddress(address) && (address !is Inet6Address || !address.isLinkLocalAddress || zone != null)
        }
        if (!host.endsWith(".local", ignoreCase = true)) return false
        val asciiHost = runCatching { IDN.toASCII(host) }.getOrNull() ?: return false
        val addresses = runCatching { resolve(asciiHost) }.getOrNull() ?: return false
        return addresses.isNotEmpty() && addresses.all(::isLocalAddress)
    }

    private fun parse(endpoint: String): URI? {
        val uri = runCatching { URI(endpoint) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("ws", "wss") || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
        if (uri.port < -1 || uri.port == 0 || (uri.port == -1 && endpoint.substringAfter(uri.scheme + "://").endsWith(":"))) return null
        return uri
    }

    private fun literalAddress(host: String): InetAddress? {
        if (!host.contains(':') && host.any { !it.isDigit() && it != '.' }) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }

    internal fun isLocalInetAddress(address: InetAddress): Boolean = isLocalAddress(address)

    private fun isLocalAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isMulticastAddress) return false
        val bytes = address.address
        if (address is Inet6Address) {
            if (address.isIPv4CompatibleAddress || isIpv4Mapped(bytes)) {
                return isPrivateIpv4(bytes.copyOfRange(12, 16))
            }
            // ULA fc00::/7 与链路本地 fe80::/10；链路本地必须带接口 Zone ID。
            return (bytes[0].toInt() and 0xfe) == 0xfc || address.isLinkLocalAddress
        }
        return isPrivateIpv4(bytes)
    }

    private fun isIpv4Mapped(bytes: ByteArray): Boolean =
        bytes.copyOfRange(0, 10).all { it == 0.toByte() } && bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()

    private fun isPrivateIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val a = bytes[0].toInt() and 0xff
        val b = bytes[1].toInt() and 0xff
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }
}
