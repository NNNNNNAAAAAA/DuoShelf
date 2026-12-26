package cn.k90.smb

import java.net.URI
import java.net.IDN

/** Accept a host, host:port, aligned URL or UNC address. Never accept credentials in a URL. */
internal data class Address(val server: Server, val start: String) {
    companion object {
        fun parse(input: String, protocol: Protocol, portField: String, start: String = ""): Address {
            val text = input.trim()
            require(text.isNotEmpty() && text.none { it < ' ' || it == '\u007f' }) { "请输入有效的服务器地址" }
            val scheme = text.substringBefore("://", "").lowercase()
            val supported = when (protocol) {
                Protocol.SMB -> setOf("smb","cifs")
                Protocol.DAVS -> setOf("https","davs","webdavs")
                Protocol.DAV -> setOf("http","dav","webdav")
                Protocol.FTP -> setOf("ftp")
                Protocol.FTPS -> setOf("ftps")
                Protocol.SFTP -> setOf("sftp")
            }
            require(scheme.isEmpty() || scheme in supported) { "地址和所选协议不一致，请核对连接方式" }
            val body = text.substringAfter("://").replace('\\','/').trimStart('/')
            val authority = body.substringBefore('/')
            require('@' !in authority) { "请单独填写用户名和密码，地址中不能包含登录信息" }
            require('?' !in body && '#' !in body) { "服务器地址不支持查询参数或片段" }
            val ipv6 = authority.startsWith('[')
            val hostText = if (ipv6) authority.substringAfter('[').substringBefore(']')
                else if (authority.count { it == ':' } > 1) authority else authority.substringBefore(':')
            val tail = if (ipv6) authority.substringAfter(']',"") else authority.removePrefix(hostText)
            require(tail.isEmpty() || tail.startsWith(':')) { "地址格式有误，请检查 IPv6 地址" }
            val host = if (hostText.contains(':')) {
                require(!ipv6 || ']' in authority) { "IPv6 地址缺少右方括号" }
                require(runCatching { URI("smb://[" + hostText + "]").host != null }.getOrDefault(false)) { "IPv6 地址无效" }
                hostText
            } else {
                require(!ipv6 && hostText.isNotBlank() && hostText.none { it.isWhitespace() || it in "[]%" }) { "主机名无效" }
                runCatching { IDN.toASCII(hostText) }.getOrNull() ?: throw IllegalArgumentException("主机名无效")
            }
            val port = (if (tail.isNotEmpty()) tail.drop(1) else portField.trim().ifEmpty { protocol.port.toString() })
                .toIntOrNull() ?: throw IllegalArgumentException("请输入有效的端口")
            val path = body.substringAfter('/',"").trim('/')
            val folder = if (scheme.isEmpty() || path.isEmpty()) path else {
                val parsed = runCatching { URI("/" + path.replace(" ", "%20")).path }.getOrNull()
                require(parsed != null && !parsed.contains('\uFFFD') && !Regex("(?i)%2F|%5C").containsMatchIn(path)) { "地址中的目录编码无效" }
                parsed.removePrefix("/")
            }
            val manual = start.trim().replace('\\','/').trim('/')
            require(folder.isEmpty() || manual.isEmpty() || folder == manual) { "地址和起始路径包含不同的目录，请保留一处" }
            val result = folder.ifEmpty { manual }
            require(result.isEmpty() || result.split('/').all(::validName)) { "起始目录无效" }
            return Address(Server(host, port, protocol),result.replace('/', '\\'))
        }
    }
}
