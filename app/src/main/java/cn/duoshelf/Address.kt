package cn.duoshelf

import java.net.URI
import java.net.IDN

/** Accept a host, host:port, aligned URL or UNC address. Never accept credentials in a URL. */
internal data class Address(val server: Server, val start: String) {
    companion object {
        fun parse(input: String, protocol: Protocol, portField: String, start: String = ""): Address {
            val text = input.trim()
            require(text.isNotEmpty() && text.none { it < ' ' || it == '\u007f' }) { msg(R.string.invalid_address) }
            val scheme = text.substringBefore("://", "").lowercase()
            val supported = when (protocol) {
                Protocol.SMB -> setOf("smb","cifs")
                Protocol.DAVS -> setOf("https","davs","webdavs")
                Protocol.DAV -> setOf("http","dav","webdav")
                Protocol.FTP -> setOf("ftp")
                Protocol.FTPS -> setOf("ftps")
                Protocol.SFTP -> setOf("sftp")
            }
            require(scheme.isEmpty() || scheme in supported) { msg(R.string.protocol_mismatch) }
            val body = text.substringAfter("://").replace('\\','/').trimStart('/')
            val authority = body.substringBefore('/')
            require('@' !in authority) { msg(R.string.credentials_in_address) }
            require('?' !in body && '#' !in body) { msg(R.string.address_query) }
            val ipv6 = authority.startsWith('[')
            val hostText = if (ipv6) authority.substringAfter('[').substringBefore(']')
                else if (authority.count { it == ':' } > 1) authority else authority.substringBefore(':')
            val tail = if (ipv6) authority.substringAfter(']',"") else authority.removePrefix(hostText)
            require(tail.isEmpty() || tail.startsWith(':')) { msg(R.string.check_ipv6) }
            val host = if (hostText.contains(':')) {
                require(!ipv6 || ']' in authority) { msg(R.string.ipv6_bracket) }
                require(runCatching { URI("smb://[" + hostText + "]").host != null }.getOrDefault(false)) { msg(R.string.invalid_ipv6) }
                hostText
            } else {
                require(!ipv6 && hostText.isNotBlank() && hostText.none { it.isWhitespace() || it in "[]%" }) { msg(R.string.invalid_host) }
                runCatching { IDN.toASCII(hostText) }.getOrNull() ?: throw IllegalArgumentException(msg(R.string.invalid_host))
            }
            val port = (if (tail.isNotEmpty()) tail.drop(1) else portField.trim().ifEmpty { protocol.port.toString() })
                .toIntOrNull() ?: throw IllegalArgumentException(msg(R.string.invalid_port))
            val path = body.substringAfter('/',"").trim('/')
            val folder = if (scheme.isEmpty() || path.isEmpty()) path else {
                val parsed = runCatching { URI("/" + path.replace(" ", "%20")).path }.getOrNull()
                require(parsed != null && !parsed.contains('\uFFFD') && !Regex("(?i)%2F|%5C").containsMatchIn(path)) { msg(R.string.invalid_path_encoding) }
                parsed.removePrefix("/")
            }
            val manual = start.trim().replace('\\','/').trim('/')
            require(folder.isEmpty() || manual.isEmpty() || folder == manual) { msg(R.string.conflicting_path) }
            val result = folder.ifEmpty { manual }
            require(result.isEmpty() || result.split('/').all(::validName)) { msg(R.string.invalid_start_folder) }
            return Address(Server(host, port, protocol),result.replace('/', '\\'))
        }
    }
}
