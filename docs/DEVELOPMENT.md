# 构建、测试与发行

## 开发环境

参考环境为 JDK 21、Android SDK Platform 36、Build Tools 36.0.0 和较新的 Platform Tools。Gradle Wrapper 固定为 9.8.0，Android Gradle Plugin 为 9.4.1。设置 `JAVA_HOME` 和 `ANDROID_HOME`，或在本地 `local.properties` 中指定 SDK。首次构建需要访问 Gradle、Google Maven 和 Maven Central。

```powershell
.\build.ps1 :app:testQaUnitTest :app:assembleDebug
```

Windows 推荐 PowerShell 7。脚本将本机 Gradle 缓存和 Android 用户目录隔离到被 Git 忽略的 `.local`。也可在其他平台直接运行以下命令。

```sh
./gradlew :app:testQaUnitTest :app:assembleDebug :app:lintDebug
```

| 变体 | 应用 ID | 用途 |
| --- | --- | --- |
| debug | `cn.duoshelf.dev` | 手动开发和调试 |
| qa | `cn.duoshelf.qa` | 仅测试，不注册为桌面启动器 |
| release | `cn.duoshelf` | 稳定版，Gradle 产出未签名 APK |

自动更新调度只对非调试包启用。调试包和 QA 包与正式版分开安装，使用各自的存储、偏好和签名身份。

## 界面语言

- 英文资源位于 `app/src/main/res/values/strings.xml`，中文、德语、西班牙语、俄语和乌克兰语使用对应的 `values-zh`、`values-de`、`values-es`、`values-ru` 和 `values-uk` 目录。语言选择器和系统设置的语言列表分别在 `Languages.kt` 和 `res/xml/locales_config.xml` 中维护。新增文案应同时补全六种语言，并保持格式参数的序号和类型一致。
- 文件、协议和业务状态使用原始数据或固定标识。显示时用 Android 字符串资源插入参数。后台任务和枚举通过 `AppText` 按当前语言取值，不持有 Activity。添加主机测试时可继承 `LocalizedTest`，随测试加载与 APK 同源的资源。
- `LanguageTest` 检查资源键、格式参数、语言列表和反复切换。专用的 Android 10 及以上模拟器可用 PowerShell 命令 `.\qa\device-checks.ps1 -Install -Mode languages` 运行真实选择器测试。测试使用 QA 包内的临时目录，结束时恢复原来的应用语言。语言测试逐次验证首页、设置、协议、历史记录、传输状态、标签和 272 / 328 / 620 dp 三档按钮布局。API 33 及以上用系统的 LocaleManager 区分设备语言和应用语言。

## 回环集成测试

测试不会读写真实共享。下面的步骤在 Windows 上执行，使用 .NET Framework 4 编译器、Python 和 PowerShell 7。脚本下载指定提交的 [SMBLibrary 源码](https://github.com/TalAloni/SMBLibrary/tree/3c84fd86c0bad908265e84767a8b4921f188663d)，核对压缩包 SHA-256 后，用 PowerShell 内置 Roslyn 为 .NET Framework 编译库。仅在回环测试构建中，让异步通知的最终回复沿用原请求编号，并在关闭套接字时保留 Shutdown 和 Close，省去并发断开时可能出错的重复 Disconnect。SMB 的只读 sample 提供合成字节，scratch 共享仅在内存中接收文件。Python 回环服务器仅使用项目 .local 下独立的临时目录，用户凭据、主机密钥和测试证书均为临时生成。测试证书只用于隔离测试进程，不导入系统。

```powershell
.\qa\build-fixture.ps1
py -m venv .local\protocol-test
.\.local\protocol-test\Scripts\python.exe -m pip install -r qa\requirements.txt
.\build.ps1 :app:testQaUnitTest :app:assembleQa :app:assembleQaAndroidTest :app:lintDebug
```

未准备可选回环服务时，相应集成用例会标记为跳过。若先前运行过不带服务的测试，可加 `--rerun-tasks`。JUnit 报告在 `app/build/reports/tests/testQaUnitTest/index.html`。测试覆盖偏移乱序、短读、尾块、超过 4 GiB 的位置、暂停恢复、校验失败、远端变更、重试、路径边界、窗口状态、更新元数据、双向复制、剪切、文件夹、同名竞争、取消、目标损坏、源文件变化，以及两个独立服务器间的 SMB → WebDAV → SMB 转发。

## 指定 Android 测试设备

先通过 Android 的正常开发者授权连接专用测试设备。不要运行未指定目标的批量安装命令。下方脚本要求恰好一台匹配指定型号的已连接设备，再次核对系统属性后通过序列号定向执行。设备测试建议 Android 11 及以上。若已有其他 ADB 服务，请使用与其版本一致的客户端。

```powershell
$env:DUOSHELF_TEST_MODEL = '替换为专用测试设备的准确型号'
$env:DUOSHELF_ADB = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
.\qa\device-checks.ps1 -Install -Dialect 2
.\qa\device-checks.ps1 -Dialect 3
.\qa\device-checks.ps1 -Mode destination
.\qa\device-checks.ps1 -Mode large
.\qa\device-checks.ps1 -Mode paste
.\qa\device-checks.ps1 -Mode content
.\qa\device-checks.ps1 -Mode reader
.\qa\device-checks.ps1 -Mode playback
.\qa\device-checks.ps1 -Mode ui
.\qa\device-checks.ps1 -Mode tv
.\qa\network-checks.ps1
.\qa\device-checks.ps1 -Mode recover
```

- 文件操作、收藏和阅读器回归按当前应用语言查找控件。文件名、内容和服务器样本仍保留原始中文，可在不同语言界面下检查数据是否一致。语言测试本身可从任意一种支持的语言启动。
- 默认测试通过临时定向的 ADB reverse 连接仅监听回环的服务端，验证 SMB 共享枚举、中文目录、4 GiB 偏移、Android Keystore、只读文档提供程序、MediaStore 发布、同名保护、暂停续传和取消。
- 对于已核对的 Android 模拟器，`ui`、`tv`、`paste`、`content`、`reader`、`playback`、`large`、`destination` 和网络协议测试默认通过模拟器的 `10.0.2.2` 访问宿主机回环服务，避免大流量与 ADB 控制共用隧道。网络协议测试也支持 `-UseAdbReverse`。各协议分别使用独立的临时目录。
- `playback` 用两个名字访问同一份超过 4 GiB 的合成数据，分别走 SMB 普通文件和媒体读取路径。在同一偏移连续读 12 MiB，核对固定的 SHA-256，测试重开、尾部、4 GiB 边界、授权撤销、空闲 30 秒后读取和服务端返回 `STATUS_FILE_CLOSED` 后恢复。在模拟器上还会暂时阻塞一次读请求，保持同一授权的第一个描述符打开，再用第二个描述符打开文件并反复查询大小。第二次打开和查询必须在恢复第一次读取前完成，之后两个描述符均要读出正确内容。用于偏移测试的虚拟 MKV 只是确定性字节序列。测试计时仅覆盖 Android 文件接口读取，不代表视频解码或真实 NAS 吞吐。
- 在独立模拟器上可另用 `-Mode vlc` 或 `-Mode next`。先安装相应的官方播放器，电脑需有带 libx264 的 FFmpeg。脚本生成 122 秒的 H.264 / AAC 测试图，测试服务从标准输入接收内容。用参数 `-GeneratedClipSha256` 传入首次运行输出的摘要，可复用同一段合成视频。请观察实际播放、暂停超过 30 秒再继续、拖到后半段，核对进度是否前进。约 210 秒后自动结束测试授权。脚本成功只代表完成了授权和交接，不能据此判定播放器通过。不要在个人设备上运行这些模式。
- 用 `-Mode chooser` 走实际的「打开方式」菜单。在 Android TV 上分别选用 VLC 与 Next Player，检查是否只有一个活动的播放页、能读到片尾、返回后仍在双栖文件中。电视端的视频查看请求加上 `FLAG_ACTIVITY_NEW_TASK`，让播放器服务再次请求播放页时能复用任务。分享、音乐、文档和手机端均不加这个标志。
- `destination` 与 `large` 运行真实传输服务，将合成内容写入 QA 自己的测试目录并核对独立摘要。大样本为 402,653,221 字节。ADB 隧道吞吐不能用于评价 NAS 速度。
- `reader` 在 QA 私有目录和回环 SMB 共享中动态生成三页 PDF、带插图的 EPUB、MOBI 和 AZW3、带保护标志的 MOBI、Kotlin 源码和三种 Office 97–2003 文件。通过列表实际打开预览，检查隔离服务返回的页面像素、横竖页、缩放、跳页、损坏文件提示、章节顺序、筛选、字号、查找、插图、连续翻页、窗口重建后的页码和章节、源文件变化和退出后的远程缓存清理。另检查受保护电子书不显示正文、代码逐字未改、前景语法色与背景查找色可叠加、高亮开关保留查找位置。旧 Office 测试与单元测试共用 `src/sharedTest` 的合成样本，检查文档正文、日期和公式缓存、可见工作表、按保存记录解析的幻灯片，以及加密 DOC 拒读。电视模式还会测试方向键和焦点。
- `content` 使用 QA 私有目录和回环内存共享。测试两个目录和一个文件混选、核对清单、浏览输出位置、ZIP 密码压缩、清单、解压和历史，7z、TAR.GZ、TAR 读写，加密 RAR4 / RAR5 解压，SMB 图片缩略图、文本、Office 轻量预览及压缩包操作。在 Android TV 上还会检查多选后的右侧压缩入口和长文档的方向键翻页。两个带密码的 RAR 样本来自 Arcana 的公开回归集，测试口令只用于这些合成样本。
- `paste` 在专用测试设备前台打开 QA 应用，验证本机到 SMB 多选复制、剪切回本机、单文件并发粘贴及传输记录。目录限于 QA 私有目录和回环内存共享。
- `paste` 也使用同一个内存共享验证远端删除。以 `-Mode paste -Dialect 2` 和 `-Mode paste -Dialect 3` 分别运行，覆盖同名替换、取消、隐藏项、并发新增、收藏和剪贴板清理，以及遥控器右键再上键定位「删除」。确认按钮和取消按钮由真实系统对话框提供。
- `qa/network-checks.ps1` 在隔离的 SFTP、FTP、FTPS、HTTP / HTTPS WebDAV 服务上创建测试文件，检查删除选定文件、保留相邻文件、拒绝错误版本或弱 ETag 和 WebDAV 整目录删除。
- `ui` 和 `tv` 在测试应用拥有的虚拟显示和目录中绘制真实 View，验证文件操作、焦点移动、双栏和传输界面。它们不截取其他应用或设备桌面。`tv` 还在有 121 项的列表中检查中间行和末行的右键操作、上下移动、左键原位返回、网格换列、多选剪切、右键切换双栏、空目录和目标栏粘贴。测试不等同于各品牌实体电视适配认证。
- 网络测试覆盖 SFTP、FTP、显式 FTPS 和 HTTP / HTTPS WebDAV 的列表、定位读取、写入、目录、同名保护、双向剪切和内容摘要，并在 FTP / FTPS 上传中断后核对临时文件清理。模拟器 NAT 路径下的 FTP 测试服务会限制每次写入的字节数，主机和 ADB 反向隧道用例不限制。TLS 测试包含拒绝不受信任证书的分支。
- `paste` 还会让测试 APK 里的独立 Activity 接收正式打开流程使用的只读 Intent。测试 Activity 的 UID 与文件管理器不同，用 Android 的 PDF 渲染器和媒体提取器核对本机和 SMB 文件。验证 PDF 页面中央的颜色，检查媒体跳转到 1 秒后能否读取样本，并核对授权是否仅限指定文件。该测试 Activity 没有注册默认打开方式。测试 WAV、PDF 和示例图片在设备上生成，纯色 MP4 和正弦波 MP3、FLAC 只放在测试 APK。可用以下命令重建音视频样本。

```powershell
ffmpeg -f lavfi -i "color=c=0x187769:s=96x64:d=3:r=4" -an -pix_fmt yuv420p -c:v mpeg4 -threads 1 -g 4 -fflags +bitexact -flags:v +bitexact -map_metadata -1 app/src/androidTest/assets/seek-sample.mp4
ffmpeg -f lavfi -i "sine=frequency=440:sample_rate=16000:duration=2.5" -af "volume=0.1" -ac 1 -map_metadata -1 -fflags +bitexact -flags:a +bitexact -c:a libmp3lame -b:a 32k -id3v2_version 0 -write_id3v1 0 app/src/androidTest/assets/seek-tone.mp3
ffmpeg -f lavfi -i "sine=frequency=660:sample_rate=44100:duration=2.5" -af "volume=0.1" -ac 1 -map_metadata -1 -fflags +bitexact -flags:a +bitexact -c:a flac -compression_level 8 -sample_fmt s16 -metadata_header_padding 0 app/src/androidTest/assets/seek-tone.flac
```

- `ui` 和 `tv` 还会在回环 SMB 上建立第二条会话。内存共享的 `watch` 目录支持单次变更通知，每次订阅都会增加一个编号标记，用于区分订阅成功与偶然轮询命中。`quiet` 接受订阅但不回报变化，用于检查漏报恢复。其他目录会拒绝通知，测试定时重读路径。更新代码后先运行 `qa/build-fixture.ps1`。
- `recover` 仅清理本测试应用匹配的合成数据，供异常中断后使用。正式应用不含验证服务和测试数据。

### 小窗切换回归

在专用的 Android 37 手机模拟器上安装正式 APK，使用默认全屏桌面，打开双栖文件首页。推荐 1080 × 2400 的竖屏。按上面的方式设置测试型号后运行 `.\qa\window-checks.ps1 -Cycles 16`。脚本只允许模拟器，在同一任务中反复切换自由窗口、调整尺寸、回到全屏，记录应用和系统进程、页面创建与销毁次数及内存。模拟器必须支持自由窗口。应用重建事件来自系统事件缓冲区，长时间测试可能遇到旧记录滚出。另可执行 `-Mode window` 的设备测试，单独验证正在浏览 SMB、已选择文件并持有只读媒体描述符时的窗口切换。以上测试不能验证特定厂商的窗口管理器、GPU 或内核。

## 阅读器实现与边界

- PDF 使用系统 [PdfRenderer](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer)，服务声明为非导出、隔离进程。主进程先按只读方式打开文件，传递文件描述符。每个阅读窗口同时只有一个绘制请求，快速操作时只保留最后一个待绘制区域。按设备内存决定每次绘制的像素上限，最多 3,145,728 像素，单边不超过 4096 像素。Android 15 起可通过 [LoadParams](https://developer.android.com/reference/android/graphics/pdf/LoadParams.Builder) 传递打开密码。
- EPUB 只解析书中资源。按 [spine](https://www.w3.org/TR/epub-33/#sec-spine-elem) 的顺序阅读，导航文档或 NCX 提供章节名。一个阅读顺序条目视作一章，不把同一文件里的多个锚点拆成不同章节。最多 4096 个条目。单个 XML 或 XHTML 部件上限为 2 MiB，单章最多预览约 26 万个字符，长章分段显示。
- 仅解码当前页的插图，每页最多 4 张，每张的原始图片文件最多 4 MiB，合计最多 12 MiB。按屏幕尺寸采样，解码后的总像素量也受设备内存限制。无法显示的图片保留替代文字。使用原生文字控件，不加载网页、不执行脚本。
- MOBI 使用 [Palm 数据库记录和 PalmDOC 头](https://wiki.mobileread.com/wiki/MOBI)。支持无压缩、PalmDOC、HUFF/CDIC，包含 KF8 的混合文件优先使用新格式。按 [KF8 索引](https://fileformats.org/document/ebook/azw3/indexes/) 的字节位置插入分片，再按书内目录和正文标记分章。先拼接字节，之后用 UTF-8 或 Windows-1252 解码。仅处理正文主流。辅助流只提取部分 SVG 中的本书位图引用，不渲染 SVG。加密标记直接拒绝。单册解压总量上限 16 MiB，章节上限 4096，索引读取预算 8 MiB。
- 代码的语法颜色使用 Android 原生文本样式。按扩展名选择规则，在后台对已解码前缀扫描一次，普通代码上限 256 KiB，HTML 上限 2 MiB，按 UTF-16 下标把多行标记分配到各页。每页最多应用 1200 段颜色，超出时保留原文。查找只设置背景色。
- Office 97–2003 仅解析 [CFB](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-cfb/) 根存储里的指定流，容器不超过 256 MiB。[DOC](https://learn.microsoft.com/en-us/openspecs/office_file_formats/ms-doc/) 按当前片段表取正文，主流和表流分别上限 16 和 8 MiB。[XLS](https://learn.microsoft.com/en-us/openspecs/office_file_formats/ms-xls/) 取最多 16 MiB 的 BIFF8 工作簿流，读取可见工作表及公式缓存。[PPT](https://learn.microsoft.com/en-us/openspecs/office_file_formats/ms-ppt/) 取最多 24 MiB 的演示文稿流，按最新保存记录和幻灯片顺序取文字。均设有 128 Ki 字符预算，不调用外部转换服务。
- 远程 PDF、EPUB、AZW3 和 MOBI 由应用私有缓存提供随机访问。临时文件和连接信息不写进启动 Intent，关闭阅读窗口时释放资源。Android 重建窗口时在同一进程内保留当前页或章节。应用进程终止后需要从目录重新打开。

## 复测单文件速度

使用同一台服务器、同一个稳定且足够大的文件、相同网络和位置，暂停其他大流量任务。长按远端文件，在「高级传输选项」中点「开始测速」，查看每组并发数、实际请求大小与 MB/s。记录推荐值后点「按推荐设置复制」。单独记录复制阶段平均速度、校验用时和最终文件 SHA-256。必要时在服务器独立计算 SHA-256 并在复制前填入。分别记录只读测速和完整落盘结果，注意 Wi-Fi 波动、服务器缓存及手机温度。

## 生成正式包

维护者需安全保管签名密钥，不要将证书私钥、口令或签名配置提交到版本库。独立分支请先更换应用 ID 和 `Release.REPO`，使用自己的签名和发行地址，并对应调整脚本与测试中的包名校验。

1. 选择稳定版本 `x.y.z`，次版本和补丁为 0 至 99，`versionCode = x × 10000 + y × 100 + z`。保持包名与签名身份一致。
2. 运行 `.\build.ps1 :app:assembleRelease`。PowerShell 签名脚本读取环境变量 `DUOSHELF_KEYSTORE`、`DUOSHELF_ALIAS` 和 `DUOSHELF_STORE_PASS`。默认别名为 `duoshelf`，示例脚本假定密钥密码与密钥库密码相同。建议从凭据管理器注入，避免把口令写入命令历史。Windows 本机也支持被忽略的 `.local/signing` 目录下以当前用户 DPAPI 保护的口令。
3. 运行 `.\sign-release.ps1 -NotesFile 本地发行说明.md`。脚本校验包名、版本、非调试标志和 APK 对齐，签名并执行 apksigner 验证。发行说明最多 1500 个字符。
4. 安装 QA 包后运行 `.\qa\device-checks.ps1 -Mode artifact -ExpectedSigner 预期证书的64位十六进制摘要`，核对清单、包身份与签名。用模拟的已安装版本验证严格升级、拒绝降级和拒绝不同签名。Windows ADB 的标准输入可能改变 CRLF 字节，当前测试脚本以 Base64 流式传入测试包私有目录，在设备上还原并再次核对 SHA-256。
5. 在经过复核的提交上创建 GitHub 稳定版 `vx.y.z`，上传 `dist/DuoShelf-Android-x.y.z.apk`、对应的 `.apk.sha256`、`dist/cn.duoshelf.json` 和 `dist/duoshelf.json`。禁止上传本地签名环境、过渡包、设备信息或测试日志。更新客户端优先读 GitHub Releases API，失败时读同一仓库最新正式版附带的清单。
6. 发行后运行 `.\qa\device-checks.ps1 -Mode release -ExpectedSigner 预期证书的64位十六进制摘要`，由 Android 端读取公开发行页并回下载验证。该验证不会发起系统安装。

### 包名切换与更新兼容

1.2.0 起正式包名、源码命名空间和 Provider 授权域统一以 `cn.duoshelf` 开头。新版选择 `DuoShelf-Android-x.y.z.apk`，备用清单为 `cn.duoshelf.json`，要求包名匹配且版本号至少为 10200。下载后仍验证 APK 的实际包名、版本、摘要和签名。

旧版只匹配 `DuoShelf-x.y.z.apk`，找不到时会回退到 `duoshelf.json`。签名脚本将 `release/duoshelf.json` 复制到发行目录，固定指向 `cn.k90.smb` 的最后一个版本 1.1.15。请保留对应的旧版发行附件，避免用新 APK 覆盖或复用旧文件名。发版后用两个客户端核对 API 和备用清单，确保旧版不会下载新包名的安装包。

## 1.1.9 验证范围

- Windows 构建正式包、调试包及两份 QA 包。26 组共 173 项主机测试通过，未跳过。Android Lint 有 0 个错误、23 个警告。6 种语言各 986 条文案。签名包较 1.1.8 增加 60 KiB。没有新增正式版运行时依赖、原生库或权限。
- 主机调用正式预览入口验证 38 份合成及公开样本，35 份返回预览页面。Word 6、Word 95 和一本超过 4096 章的词典提示使用其他应用。样本来源包含 Apache POI、Project Gutenberg 和 libmobi。原件逐个核对 SHA-256。预览测试不保证样式、插图或所有字段与原软件一致。
- 手机（API 37）与 Android TV（API 36）模拟器分别运行 `reader`，本机和回环 SMB 上的 PDF、EPUB、AZW3、MOBI、DOC、XLS、PPT、Kotlin 预览通过。检查了受保护文档、源文件变化、窗口重建、查找、颜色切换、实际页面像素、缓存释放和按键焦点。手机模拟器第一次启动时系统界面的无响应弹窗占用了窗口焦点，等待恢复后重新运行整套测试通过。
- 两台模拟器均从 1.1.8 覆盖安装签名版 1.1.9。校验升级前后应用身份、首次安装时间、数据目录和新包摘要。`artifact` 模式拒绝同版本、降级、错误签名或包名。另用签名版打开 11 份手机测试文件，检查中文表格第二张工作表、幻灯片顺序、中文诗集、混合版 KF8、旧 Word 提示和 TypeScript 的长按入口。电视用遥控器在宽表格上滚到 T 列，再到工具栏和返回正文。未访问真实共享或使用真机。

## 1.1.8 验证范围

- 在 Windows 上构建正式包、调试包和两份 QA 包。20 组共 146 项主机测试通过，未跳过。Android Lint 有 0 个错误、23 个警告。对六套资源逐项核对键名和格式参数，检查混合中文、西里尔字母、百分号和格式占位符的文件名，验证多选复制、移动与压缩使用项目数量。英文为默认资源，其他语言由 Android 按语言标识加载。正式包内每种语言 980 条文案，较 1.1.7 增加约 416 KiB。没有新增运行时依赖或 Android 权限。
- 手机（API 30、37）和 Android TV（API 36）模拟器通过实际的设置弹窗依次选择简体中文、英语、德语、西班牙语、俄语、乌克兰语和跟随系统。核对选中项、首页、两个标签页、原目录、搜索词、历史记录、传输状态和协议说明。每种语言检查宽度 272、328 和 620 dp 的操作按钮。电视用方向键和确认键选择。Android 13 及以上另检查系统读取到的应用语言列表。旧系统在选择西班牙语后关闭进程再冷启动，设置仍为西班牙语。
- 中文和德语界面均使用中文文件名、压缩包密码和临时回环共享测试文件操作。若后台工具栏与前台确认按钮使用同一个词，测试只点击有焦点的窗口。检查文件内容、目标路径和删除后的实际状态。
- 验证签名和本地更新清单，匹配的旧版能升级，同版本、低版本、包名或签名不匹配均会被拒绝。模拟器的覆盖安装前后核对应用 ID、首次安装时间、数据目录和安装包摘要。在 API 30 上先用 1.1.7 开启显示隐藏文件，直接升级到 1.1.8，再切换语言，显示隐藏文件的偏好仍然有效。
- 所有设备操作仅限专用模拟器与合成数据，未接触真实共享。测试不代表厂商系统、多窗口或各语言排版在所有机型上均一致。

## 1.1.7 验证范围

- Windows 上构建正式包、调试包和两份 QA 包。19 组共 142 项测试通过，没有失败或跳过。Android Lint 有 0 个错误、36 个警告。正式包增加 40 KiB，未引入新的阅读器依赖。
- 手机模拟器（API 37）通过 `reader`、`content`、`ui`、`paste`、`window` 和 `artifact`。系统启动时曾出现系统界面无响应对话框，挡住第一个窗口焦点。提示消失后重测通过，在重新冷启动模拟器后再次运行阅读测试也通过了。6 轮自由窗口和全屏切换保持目录、选中项和媒体读取。
- 测试用本机和回环 SMB 上的横竖混排 PDF、带插图的 EPUB 3 和损坏的 PDF 检查内置预览。在远程文档的第 2 页和第 2 章分别重建阅读窗口，保留了页码与章节。连续请求第 3、2、1 页，最后的像素与第 1 页样本一致。退出阅读器后清除了临时文件。
- 在虚拟手机上将签名包从 1.1.6 覆盖升级至 1.1.7，检查 APK 摘要、版本、UID、数据目录标识和首次安装时间。另从公共 Download 目录打开独立制作的中文 PDF、加密 PDF 和 EPUB 2。密码错误时可重试，正确输入后可翻到末页，退出重开时重新询问。EPUB 的 NCX 目录、内嵌插图、软键盘筛选序号和选章均通过。用手机列表右侧星标收藏 PDF 和 EPUB 后，可以从「我的收藏」直接打开两种预览。
- Android TV 模拟器（API 36）通过阅读器与更新包检查，正式包从 1.1.6 覆盖升级至 1.1.7。在正式应用中打开独立样本后逐次发送遥控按键，核对每次操作后的实际焦点、页码和章名。PDF 8 次按键覆盖翻页、放大、平移、还原、选择页码和回到正文，EPUB 9 次按键覆盖翻章、进出目录工具、列表选章和回到正文。
- 两个系统上的更新包检查均接受正确的升级，并拒绝同版本、降级、错误签名或包名。测试只使用专用模拟器与临时样本，不代表真实 NAS 吞吐量、实体电视兼容性或厂商小窗系统稳定性。

## 1.1.6 验证范围

- 在 Android TV 36 模拟器上复现了文档页首次打开时系统把焦点交给左上角返回键的问题。现在默认焦点指向正文，在文档和窗口均可用后定位到正文或表格。不在每次窗口重新获取焦点时重置用户的选择。
- 同一模拟器上重新测试本机长文本、XLSX、PPTX 与 SMB 上的 GBK 文本、DOCX。打开后确认正文或工作表持有焦点。长文本测试依次右翻、左翻、按确认进入编码工具、按上回到正文，再右翻一次。混选文件和目录、加密 ZIP、RAR4 / RAR5 加密文件名、7z、TAR.GZ、TAR 以及外部存储重名保护也通过。
- Android TV 36 回环测试覆盖 SMB 2.1 / 3.0 与五种非 SMB 连接。SMB 两种方言均验证跨 4 GiB 偏移、SAF 只读挂载、暂停、8 路续传、同名保护和 SHA-256。播放路径验证暂停 30 秒后读取、撤销权限及服务器关闭文件句柄后的恢复。FTP、FTPS、SFTP、HTTP / HTTPS WebDAV 分别将同一目录里的子文件夹和文件压成加密 ZIP，再在本机解压核对。FTPS 和 HTTPS 拒绝未受信任的临时证书。
- 独立 UID 的测试应用分别打开本机和 SMB 的 WAV、MP3、FLAC、MP4 与 PDF，检查跳转读取与 PDF 像素，并确认没有写入权限或同级文件授权。另在测试显示窗口验证手机界面星标的 48 dp 触控区域、连按和滚动位置，以及电视长列表上的右侧操作栏。
- Windows 上重新运行全部 17 组、129 项单元与集成测试，未失败或跳过。1.1.5 和 1.1.6 使用相同的压缩与解压实现。超过 4 GiB 的混选加密归档和桌面互操作验证细节见下节。
- Android 37 虚拟手机通过手机界面、内容预览、压缩解压和外部查看器验证。小窗与全屏切换 6 轮，保持原 Activity、SMB 目录、选中项和已打开的媒体描述符可读。首次外部打开测试被模拟器的 System UI 无响应弹窗阻挡，小窗测试也中断，选择等待并恢复系统焦点后重跑两组通过，未改动测试超时或断言。
- 模拟器上用签名正式包从 1.1.4 直接覆盖更新 1.1.6，复检版本号、包摘要、UID、数据目录标识和首次安装时间，启动主界面。更新客户端的离线测试检查包名、签名和防回退。
- 同一虚拟手机上，在签名正式包中通过触控事件对文件和文件夹分别点亮及取消星标。进入 Download 中专门建立的测试目录，长按菜单进入多选，选中两个目录和两个文件，核对清单后按默认配置生成 ZIP，再点开解压。两份同名子文件、一个独立文件、一个空文件均与原件 SHA-256 相同，空文件夹保留，无临时输出。电脑上的 7-Zip 独立检查这个 APK 生成的 ZIP，识别出 3 个目录和 4 个文件。

## 1.1.5 验证范围

- Windows 上运行 17 组、共 129 项单元与集成测试，全部通过。归档和预览各有 17 项、6 项。ZIP、7z、TAR.GZ 和 TAR 分别验证纯文件夹、纯文件和混选三种情况，检查顶层清单、空目录、空文件、中文长名称、嵌套同名文件和内容。ZIP、7z 含密码往返及错误密码回滚。另测强制 ZIP64 头部、旧中文 ZIP、无效路径、大小上限、链接、同名冲突、截断、数据损坏、源目录变化和建立临时输出后取消。ZIP64 样例使用小数据验证元数据。
- SMB 2.1 / 3.0、SFTP、FTP、FTPS 和 HTTP / HTTPS WebDAV 的回环测试会从同一目录选中一个文件和一个子目录，生成加密 ZIP，再展开比对内容、空文件和远程清单。HTTPS 测试只让单独的测试客户端信任临时证书。WebDAV 测试服务按 128 KiB 流式收发并计算 ETag，避免把整个中转文件加载到内存。SMB → WebDAV → SMB 往返仍用原有超时、文件大小和 SHA-256 检查。
- 在桌面 JVM 上用正式构建的代码混选一个 4,294,967,342 字节的文件和一个带说明文件的目录，生成加密 ZIP64、解压到独立目录并逐文件比对 SHA-256。大文件开头 20 MiB 为伪随机内容，中间为零，尾部标记位于 4 GiB 之后。包大小 25,133,600 字节。该测试只验证大于 4 GiB 的输入文件。
- Windows 7-Zip、tar 与归档模块双向读写并比对内容，含 AES ZIP、中文密码的 7z、TAR.GZ、TAR。另将 [Arcana 的 10 个 RAR 样本](https://github.com/RealBurst/arcana/tree/v1.4.1/test/samples/rar) 展开后比对 45 个文件的 SHA-256，包含加密文件名、固实压缩和 Unicode 文件名。正式代码还读取了 python-docx、XlsxWriter、openpyxl 和 python-pptx 生成的 4 个文档。
- 文档测试包含 UTF-8 及 UTF-16 BOM、GB18030、切换编码、Unicode 分页边界、Word 文本片段和换行、Excel 稀疏列、共享字符串、公式缓存、PowerPoint 幻灯片顺序、外部引用和拒绝含实体声明的 XML。
- 体积对比使用相同签名阶段的未签名 release APK。加入轻量 Office 内容预览时从 7,579,709 字节增加至 7,590,325 字节，加入 RAR 后增至 7,674,185 字节。分别相差 10,616 和 83,860 字节。后续界面、校验和签名还会影响最终大小。
- Android TV 36 模拟器通过了签名覆盖升级、手机与电视两种布局、星标触控、遥控器多选和目录刷新验证。内容测试通过混选加密 ZIP、7z、TAR.GZ、TAR、RAR4 / RAR5 加密头及模拟共享卷重名保护，随后发现长文本首次打开时焦点在返回键，方向键翻页测试未通过。1.1.5 是手机试用版本，电视初始焦点已在 1.1.6 修正。

## 1.1.4 验证范围

- Windows 上运行 106 项单元与集成测试，无跳过或失败。测试覆盖 SMB 2.1 / 3.0、SFTP、FTP、FTPS、WebDAV HTTP / HTTPS。针对本机 HTTPS 测试服务器，先验证常规客户端拒绝临时证书，随后用只信任这张证书的独立客户端执行读写。
- 单项和批量删除均先只读列举，确认后另开连接，再次核对清单。内存测试模拟同名替换、时间戳变化、连接身份变化、目录被替换、遇到链接、确认期间新增文件、中途拒绝、用户停止、5,000,000,000 字节的文件大小以及 64 层和 65 层的边界。WebDAV 测试服务器返回 HTTP 503 和 `Retry-After: 0` 时只收到一次 DELETE 请求。
- 远程文件描述符使用已知列表大小或注册前获取的长度。[Android 的文件代理回调](https://developer.android.com/reference/android/os/ProxyFileDescriptorCallback#onGetSize())只返回固定长度。首次读取时核对实际大小。这样可以避免 [系统存储服务打开代理文件](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/StorageManagerService.java#3722) 期间由大小回调发起登录、远程查询或等待播放会话的读锁。读取仍可能受网络状况影响。
- 电视和手机两种界面在 Android TV 36 模拟器通过 SMB 2.1 / 3.0 测试。手机上先取消单项删除，再模拟同名同大小替换。多选测试包含隐藏文件和确认期间新增文件，检查整批停止和再次确认后的清理。电视在文件列表依次按右、上、确认，核对焦点默认在「取消」，完成后检查相邻文件与收藏。
- 另一个测试应用通过只读授权访问本机和 SMB 文件。WAV、MP3、FLAC 和 MP4 随机定位后可读，PDF 渲染结果符合预期，写入与访问相邻文件的请求被拒绝。
- 在 Android TV 36 和 Android 17（API 37）虚拟设备上，SFTP、FTP、FTPS、WebDAV 的 HTTP / HTTPS 版本均通过隔离文件的双向传输与删除复核，检查了同目录未选项。SFTP、FTP、FTPS 和 HTTP WebDAV 另测了代理描述符的大小查询与长度变化。HTTPS 测试使用独立客户端，不改变常规客户端的信任配置。
- Android TV 36 模拟器上，VLC 3.7.2 与 Next Player 0.14.1 各播放一次同一份 122 秒的 SMB 合成视频。暂停超过 36 秒再继续，确认进度与画面变化，两者均回到双栖文件，解码器各收到 2,928 帧。两者在模拟器上均有丢帧记录，没有发现文件读取错误。本次视频约 2.41 Mbit/s，不能用来判断高码率片源的流畅度。
- Android 17（API 37）虚拟手机上，正式包连续切换自由窗口和全屏 16 轮，包括调整小窗尺寸。应用和系统服务的进程号保持不变，主页面没有重建。测试包在打开 SMB 目录、保持文件选择和读取媒体的情况下另外切换 6 轮，目录、选中项和读取结果符合预期。标准模拟器无法验证特定厂商的系统重启。
- Android 17 虚拟手机的共享播放会话读取故意停在连接阶段。第二次打开同一文件并查询 6 次大小耗时合计 3 毫秒，在恢复原读取前完成，之后两个描述符各自在不同位置读出正确内容。用例验证两次操作的先后顺序，挂起请求有 8 秒退出保护。
- 另在 Android 17 虚拟手机上分别从测试应用调起 VLC 和 Next Player。暂停超过 36 秒并恢复后，VLC 从 17.151 秒连续快进至 87.151 秒，Next Player 从 17.721 秒至 92.729 秒。两者恢复后画面均继续变化，随后返回双栖文件。VLC 日志记录了文件尾，Next Player 最后一次采样为 113.798 秒，未取得独立的文件尾日志。
- 删除受 50,000 个项目、所选目录以下 64 层和累计路径长度限制。SMB 使用服务端 GUID、文件标识和时间戳核对对象，在同一个句柄上检查与提交删除。FTP 和 SFTP 的检查与删除分为两个请求，无法排除请求间的竞争条件。WebDAV 要求强 ETag，禁止删除集合。停止或断线后需要刷新并检查实际结果。

## 1.1.3 验证范围

- Windows 上运行 91 项单元与集成测试，无跳过或失败。Android Lint 检出 34 条警告，无错误。正式安装包使用原签名，在 Android 37 虚拟手机上从 1.1.2 覆盖升级，UID 和数据目录标识不变。
- 旧版在 Android 36 测试机上打开回环 SMB 文件，空闲 30 秒后读取未缓存位置可复现 EIO。新版本在 Android TV 36 和 Android 37 通过回环测试，后者分别验证 SMB2 和 SMB3。测试包含跨 4 GiB 的随机读取、固定摘要、非整块尾部、服务器强制关闭文件句柄和长暂停后的恢复。重连前核对整份文件标识，拒绝来源变更。
- Android 37 上用独立的官方 VLC 3.7.2 和 Next Player 0.14.1 打开合成 MP4。旧版在长暂停后恢复时，VLC 记录两次 I/O 读取错误，随即提前返回。修复版暂停约 48 秒后恢复，跳转至约 89 秒并播至片尾。Next Player 在旧版未重现相同的提前结束，修复版也通过暂停、恢复和向后跳转测试。
- Android 37 的自由窗口和全屏交替 16 轮，正式版主页面重建次数从 32 次降为 0 次。另在测试版中打开 SMB、保持选择和媒体描述符，同时调整窗口 6 轮，页面、选择和读取均保持正常。以上为标准 Android 模拟器结果，不能据此认定已解决某个设备的系统重启。
- Android TV 36 上，原打开方式可复现 VLC 3.7.2 启动两个不同任务的播放页、随后两个页面都返回。调整任务标志后，VLC 只创建一个播放页，122 秒的合成视频可播到片尾。用遥控器在系统「打开方式」中分别选择 VLC 与 Next Player 0.14.1，两者都能播完 18 秒、平均约 25.9 Mbit/s 的 H.264 视频并回到双栖文件。另一次 Next Player 首播曾短暂重新缓冲，VLC 也记录过画面显示偏晚。相关场景可参考 [VLC 3.7.2 的电视播放逻辑](https://github.com/videolan/vlc-android/blob/3.7.2/application/vlc-android/src/org/videolan/vlc/media/PlaylistManager.kt#L520-L530)与 [Android 任务栈说明](https://developer.android.com/guide/components/activities/tasks-and-back-stack)。
- 退出登录后阻止新打开和已开描述符的新区间读取。单独验证了 Android 在不进入应用回调时可返回此前已交付的页面。应用内预读缓存仍受授权检查。
- 以上使用合成文件和虚拟设备，未将模拟器回环吞吐作为手机或电视的无线网络性能数据。

## 1.1.2 验证范围

- Windows 上 76 项单元与集成测试通过，未跳过。Android Lint 有 34 条警告，未发现错误。
- Android TV 36 模拟器分别以手机、电视布局打开本机和 SMB 文件、目录与共享，测试收藏、取消、批量处理、重命名后定位、退出后重新登录和移除连接。无本机存储权限时也能打开远端收藏。签名正式包从 1.1.1 覆盖升级后，仍能看到用旧版收藏的目录和文件。
- 在 96 项列表中插入、删除、改名，核对焦点和屏幕坐标，测试原文件消失、手动刷新、开关自动刷新、筛选、网格和双栏。打开电视操作栏时暂缓应用更新。模拟相同名称、长度和时间的另一份文件，确认旧操作不会作用于新的本机文件。
- 在正式包上复现了先触控进入图片、再用方向键和返回键退出时，双文件目录偶发的无效行号。改用 `GridView.setSelection` 定位，再按实际行顶端的偏移对齐。新增用例覆盖触控模式首帧、触控切到方向键和数据集更新。相关系统实现可查阅 [GridView](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/master/core/java/android/widget/GridView.java) 与 [AbsListView](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android16-release/core/java/android/widget/AbsListView.java)。
- 升级后的签名正式包中，交替触控两张测试图片共四次，遥控返回后第一次按右键都打开了对应文件的操作栏。全选两张图片再批量收藏、取消后，星标数为 2 和 0。另一进程在目录前方插入两个文件，原有条目数从 33 增至 35，选中文件、横纵坐标保持一致。第二次插入发生在操作栏打开期间，关闭后更新。
- 第二个 SMB 客户端修改隔离测试目录，验证通知、重新订阅、服务器接受订阅却未上报和明确拒绝订阅四种情况。同时测试独立本机窗口。SFTP、FTP、FTPS、WebDAV 测试用第二个会话新增和移除文件，再用原读取会话检查目录。
- FTP 和显式 FTPS 的测试服务器报告文件为 64,123 字节，故意在第一次读取时只发送 16,007 字节。Android 用例检查重新连接标记、完整内容、进度计数和 SHA-256。另有单元测试覆盖前缀不符、元数据变化、连续中断、取消和重试上限。只在传输校验读到意外文件尾时尝试一次，不能绕过登录、证书或权限错误。
- 看图测试包含本机 EXIF 旋转、切换到 SMB 图片、缩放、收藏、电视工具栏自动收起和重新进入。独立测试 APK 用不同应用身份打开本机与 SMB 的 WAV、MP3、FLAC、MP4 和 PDF。Android 媒体提取器可以跳转，PDF 渲染器绘制的页面颜色与原始样本一致，写入与访问相邻文件的尝试均被拒绝。
- 以上网络和媒体测试均用合成文件及隔离服务器。它们不代表特定 NAS、路由器、第三方播放器或阅读器的兼容性与实测速度。

## 1.1.1 验证范围

- 在 Android 14 实体电视盒子上复现了两项列表中快速按右、下、下时焦点偶尔跳到「上一级」的问题。修复后在同一目录连续验证五次，均选中「多选」。交替按左键或返回键都回到原文件，连按右、下、下、确认可以直接勾选该文件。
- 在 121 项目录的第 69 项上打开操作栏，关闭后核对焦点、可见行和屏幕坐标，三项都保持不变。长按确认键打开菜单时，松手不会直接执行复制。新增回归用例在首次布局完成前连续发送按键，并尝试让底层列表抢占焦点。
- Windows 上 53 项单元与集成测试通过，未跳过。Android Lint 有 32 条警告，未发现错误。
- 手机和 Android 14 电视盒子均从 1.1.0 覆盖升级。安装后检查两端 APK 的 SHA-256、应用 ID、首次安装时间和数据目录标识，电视盒子保留已授予的文件访问权限。
- Android TV 36 模拟器通过手机和电视两种布局测试。覆盖快速连按、长按松开、网格换列、多选、空目录粘贴、双栏目标操作和 SMB 共享导航。

## 1.1.0 验证范围

- Windows 上 53 项单元与集成测试通过，未跳过。Android Lint 有 32 条警告，未发现错误。
- Android TV 36 模拟器通过手机和电视布局测试。121 项列表的中间行和末行都能从右侧操作栏原位返回，实际验证了上下选择、左键及返回键、复制、剪切、多选、重命名入口、网格换列、双栏切换及空目录粘贴。
- SMB 2.1 / 3.0 的独立测试覆盖读写、同名保护、共享内移动、单文件并发粘贴、断点恢复、4 GiB 以上偏移与只读文档提供程序。402,653,221 字节合成文件按 8 路落盘后回读一致。模拟器和回环隧道的速度不能代表真实 NAS 吞吐。
- SFTP、FTP、显式 FTPS 和两种 WebDAV 在模拟器直连回环及 ADB 反向隧道上均通过双向测试。FTPS 验证正常传输、取消后释放并清理临时文件，并拒绝本次测试进程未信任的证书。所有写入和移除仅针对独立测试数据。
- 正式包已在 Android 手机及电视模拟器从 1.0.0 原地升级到 1.1.0，检查了安装包摘要、应用 ID、首次安装时间和数据目录标识。电视模拟器从桌面启动成功并已注册每日检查更新任务。在 Android 14 实体电视盒子上使用临时目录实测多选复制、剪切、双栏切换和空目录粘贴，逐文件回读核对 SHA-256。

## 初版验证范围

- 在 Android TV 36 x86_64 的隔离模拟器中，桌面应用列表能显示中文横幅。用方向键和确认键启动正式版后，主界面进入前台。系统已注册 24 小时间隔的更新任务。用遥控器菜单打开「新系统窗口」后，Android 同时保留两个应用任务，分别处于前台和后台。
- 保留早期开发版安装时，先用仅供原设备使用的本机签名轮换包，再安装从 GitHub 下载的公开版。模拟器的应用 ID、首次安装时间和数据目录 inode 保持一致。新用户只需公开版。
- 正式 APK 的本地清单与 GitHub 回下载验证均通过。模拟旧版签名匹配时验证放行，同版本、低版本、包名和证书不符时验证拒绝。系统安装确认仍由用户完成。
- 电视界面回归测试覆盖方向键焦点、双栏文件操作、SMB 主机共享枚举、从子目录返回共享、重新进入子目录，以及单文件下载设置。SMB 3.0、SFTP、FTP、FTPS 和两种 WebDAV 在 Android TV 36 中均通过回环读取测试。

## 系统打开和接收文件

[跨应用收件测试](../qa/incoming/README.md)使用独立签名的合成文件提供方，验证系统解析、临时授权、预览及单选与多选保存。发送方与应用的 UID 必须不同。模板只用于隔离的测试设备，不会随双栖文件发布。接收页可在正常的应用和 QA 包里验证，QA 包的桌面入口不导出。

用独立测试目录核对文件数量、重名保护和 SHA-256。预览后返回、拒绝授权、无效文件名、声明长度不符、取消和中途更换内容的用例都应保持原目录不变。将两个本机目录、同名的不同网络目录与最近文件设为不同顺序，强制结束后重开，核对菜单和实际排列。已有 paste 模式还会向本机合成服务器的内存共享保存两份同名文件，独立回读对照摘要。

## 目录排序、Markdown 和 HTML 预览

- 只有用户选排序菜单时才写入偏好。不同连接、共享和路径分别保存排序。工作区快照 v3 仍保存当前窗口的可见顺序，兼容读取 v1 和 v2。旧版普通目录全局设置不套用到新目录，「最近文件」沿用原来的专用设置。
- Markdown 复用 256 KiB 文本前缀，在后台使用 [commonmark-java](https://github.com/commonmark/commonmark-java/tree/commonmark-parent-0.33.0) 和表格、删除线、任务列表扩展。将原始 HTML 转为可阅读的文本，用行内标记显示链接文字和图片说明，勾选框用字符表示。已知语言且不超过 32 Ki 个 UTF-16 代码单元的围栏代码块复用源码着色器。块和行内嵌套上限各为 32，表格扩展限制 12000 个单元格。换行超过 24000、语法树超过 32000 个节点或无法渲染时保留可分页、查找、切换编码的原文。
- HTML 的两个视图共用同一份字节前缀。源码按普通文本分页，内嵌的 style 和 script 区域分别复用 CSS 和 JavaScript 的着色规则。长单行文件分页时只在当前页后半段寻找换行。网页使用 [Android 本地内容加载接口](https://developer.android.com/develop/ui/views/layout/webapps/load-local-content) 在内存中渲染。固定使用保留域名作为虚拟基址，不把路径或 URI 拼入页面。仅打开源码时不创建 WebView。
- 参照 [Android 文件访问说明](https://developer.android.com/privacy-and-security/risks/webview-unsafe-file-inclusion)、[WebSettings](https://developer.android.com/reference/android/webkit/WebSettings) 和 [WebViewClient](https://developer.android.com/reference/android/webkit/WebViewClient) 关闭脚本、文件和内容访问、网络加载。渲染副本在用户内容之前带有限制性内容安全策略。禁止导航和非内嵌资源请求，默认隐藏被拦截的内嵌页面，并按实际滚动范围启用翻页按钮。切换视图复用当前页面，重建窗口时只保留阅读状态和内容，销毁旧 WebView。
- reader 模式用测试包私有目录和回环 SMB 检查独立排序、网页标题、内嵌图片样本、缩放、滚动、切换视图、源码着色及搜索。Markdown 另测离线排版、代码入口、原文不变及缩放保持。用 [跨应用样本](../qa/incoming/README.md) 核对单次读取和只提供 MIME 的 XHTML。
