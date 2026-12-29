# 第三方组件与许可

双栖文件源码采用 [Apache License 2.0](LICENSE)。构建版本以 [Gradle 配置](app/build.gradle.kts) 和最终解析的运行时依赖为准。[安装包内附的声明](app/src/main/assets/open-source/)可在「设置 → 版本与更新 → 开源许可」中离线查看。

## 应用运行时

| 组件或项目 | 解析版本 | 许可与附加声明 |
| --- | --- | --- |
| [Kotlin 标准库](https://github.com/JetBrains/kotlin) 和 JDK 兼容包 | 2.2.10、1.9.10 | Apache 2.0 |
| [JetBrains Annotations](https://github.com/JetBrains/java-annotations) | 13.0 | Apache 2.0 |
| [SMBJ](https://github.com/hierynomus/smbj) 与 [ASN One](https://github.com/hierynomus/asn-one) | 0.15.0、0.6.0 | Apache 2.0 |
| [commonmark-java](https://github.com/commonmark/commonmark-java) 与表格、删除线、任务列表扩展 | 0.33.0 | [BSD 2-Clause](app/src/main/assets/open-source/commonmark.txt) |
| [Rapid7 SMBJ-RPC](https://github.com/rapid7/smbj-rpc) | 0.12.13 | [BSD 3-Clause](app/src/main/assets/open-source/smbj-rpc.txt) |
| [MBassador](https://github.com/bennidi/mbassador) | 1.3.2 | [MIT](app/src/main/assets/open-source/mbassador.txt) |
| [Bouncy Castle](https://www.bouncycastle.org/) | 1.85.2 | [Bouncy Castle Licence](app/src/main/assets/open-source/bcprov-jdk18on.txt) |
| [SLF4J API 与 NOP](https://www.slf4j.org/) | 2.0.18 | [MIT](app/src/main/assets/open-source/slf4j-api.txt) |
| [JSch](https://github.com/mwiede/jsch) 及其附带的 JZlib、jBCrypt | 2.28.10 | [Revised BSD、ISC](app/src/main/assets/open-source/jsch.txt) |
| [Unrar5j](https://github.com/RealBurst/unrar5j/tree/v3.0.1) | v3.0.1 | Apache 2.0，含 libarchive 的 BSD 2-Clause 部分 · [附加声明](app/src/main/assets/open-source/unrar5j.txt) |
| [Zip4j](https://github.com/srikanth-lingala/zip4j) | 2.12.0 | Apache 2.0 |
| [Apache Commons Compress](https://commons.apache.org/proper/commons-compress/) | 1.28.0 | Apache 2.0 · [NOTICE](app/src/main/assets/open-source/commons-compress.txt) |
| [Apache Commons Codec](https://commons.apache.org/proper/commons-codec/) | 1.19.0 | Apache 2.0 · [NOTICE](app/src/main/assets/open-source/commons-codec.txt) |
| [XZ for Java](https://tukaani.org/xz/java.html) | 1.13 | [0BSD](https://github.com/tukaani-project/xz-java/blob/master/LICENSE) |
| [Apache Commons Net](https://commons.apache.org/proper/commons-net/) | 3.13.0 | Apache 2.0 · [NOTICE](app/src/main/assets/open-source/commons-net.txt) |
| [Apache Commons IO](https://commons.apache.org/proper/commons-io/) | 2.21.0 | Apache 2.0 · [NOTICE](app/src/main/assets/open-source/commons-io.txt) |
| [Apache Commons Lang](https://commons.apache.org/proper/commons-lang/) | 3.19.0 | Apache 2.0 · [NOTICE](app/src/main/assets/open-source/commons-lang3.txt) |
| [OkHttp](https://github.com/square/okhttp) 与 [Okio](https://github.com/square/okio) | 4.12.0、3.6.0 | Apache 2.0 |
| [Public Suffix List](https://publicsuffix.org/list/public_suffix_list.dat) 数据 | 随 OkHttp 分发 | [MPL 2.0](https://mozilla.org/MPL/2.0/) · [NOTICE](app/src/main/assets/open-source/okhttp.txt) |
| [Guava](https://github.com/google/guava) 和 FailureAccess | 33.4.8-android、1.0.3 | Apache 2.0 |
| [JSpecify](https://github.com/jspecify/jspecify)、[Error Prone 注解](https://github.com/google/error-prone)、[J2ObjC 注解](https://github.com/google/j2objc) | 1.0.0、2.36.0、3.0.0 | Apache 2.0 |

## 仅开发和测试

Android 测试包内两个 RAR 样本来自 [Arcana v1.4.1 的回归集](https://github.com/RealBurst/arcana/tree/v1.4.1/test/samples/rar)，保留[上游声明](app/src/androidTest/assets/rar/NOTICE.txt)，遵循 Apache License 2.0。样本不随正式 APK 分发。

项目包含 [Gradle Wrapper](https://github.com/gradle/gradle) 启动脚本和 JAR，采用 Apache 2.0。测试使用 JUnit。可选 SMB 测试服务器在开发机上单独下载 [SMBLibrary](https://github.com/TalAloni/SMBLibrary)（LGPL-3.0-or-later），通知与连接关闭的测试构建调整见 `qa/build-fixture.ps1`。其他协议的测试脚本使用 Paramiko、pyftpdlib、pyOpenSSL 和 cryptography。这些服务端测试依赖不随正式 APK 分发。
