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
| debug | `cn.k90.smb.dev` | 手动开发和调试 |
| qa | `cn.k90.smb.qa` | 仅测试，不注册为桌面启动器 |
| release | `cn.k90.smb` | 稳定版，Gradle 产出未签名 APK |

自动更新调度只对非调试包启用。调试包和 QA 包与正式版分开安装，使用各自的存储、偏好和签名身份。

## 回环集成测试

测试不会读写真实共享。下面的步骤在 Windows 上执行，使用 .NET Framework 4 编译器、Python 和 PowerShell 7。SMB 测试服务器从 NuGet 获取固定版本的 SMBLibrary 并核对 SHA-256。Python 测试服务器的数据、用户凭据、主机密钥和测试证书均为临时生成。测试证书只用于隔离测试进程，不导入系统。

```powershell
.\qa\build-fixture.ps1
py -m venv .local\protocol-test
.\.local\protocol-test\Scripts\python.exe -m pip install -r qa\requirements.txt
.\build.ps1 :app:testQaUnitTest :app:assembleQa :app:assembleQaAndroidTest :app:lintDebug
```

未准备可选回环服务时，相应集成用例会标记为跳过。若先前运行过不带服务的测试，可加 `--rerun-tasks`。JUnit 报告在 `app/build/reports/tests/testQaUnitTest/index.html`。测试覆盖偏移乱序、短读、尾块、超过 4 GiB 的位置、暂停恢复、校验失败、远端变更、重试、路径边界、窗口状态以及更新元数据。

## 指定 Android 测试设备

先通过 Android 的正常开发者授权连接专用测试设备。不要运行未指定目标的批量安装命令。下方脚本要求恰好一台匹配指定型号的已连接设备，再次核对系统属性后通过序列号定向执行。设备测试建议 Android 11 及以上。若已有其他 ADB 服务，请使用与其版本一致的客户端。

```powershell
$env:DUOSHELF_TEST_MODEL = '替换为专用测试设备的准确型号'
$env:DUOSHELF_ADB = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
.\qa\device-checks.ps1 -Install -Dialect 2
.\qa\device-checks.ps1 -Dialect 3
.\qa\device-checks.ps1 -Mode destination
.\qa\device-checks.ps1 -Mode large
.\qa\device-checks.ps1 -Mode ui
.\qa\device-checks.ps1 -Mode tv
.\qa\network-checks.ps1
.\qa\device-checks.ps1 -Mode recover
```

- 默认测试通过临时定向的 ADB reverse 连接仅监听回环的服务端，验证 SMB 共享枚举、中文目录、4 GiB 偏移、Android Keystore、只读文档提供程序、MediaStore 发布、同名保护、暂停续传和取消。
- `destination` 与 `large` 运行真实传输服务，将合成内容写入 QA 自己的测试目录并核对独立摘要。大样本为 402,653,221 字节。ADB 隧道吞吐不能用于评价 NAS 速度。
- `ui` 和 `tv` 在测试应用拥有的虚拟显示和目录中绘制真实 View，验证文件操作、焦点移动、双栏和传输界面。它们不截取其他应用或设备桌面。测试不等同于各品牌实体电视适配认证。
- 网络测试覆盖 SFTP、FTP、显式 FTPS 和 HTTP / HTTPS WebDAV 的列表、定位读取和内容摘要。TLS 测试包含拒绝不受信任证书的分支。
- `recover` 仅清理本测试应用匹配的合成数据，供异常中断后使用。正式应用不含验证服务和测试数据。

## 复测单文件速度

使用同一台服务器、同一个稳定且足够大的文件、相同网络和位置，暂停其他大流量任务。在下载设置中点「开始测速」，查看每组并发数、实际请求大小与 MB/s。记录推荐值后点「按推荐设置下载」。单独记录复制阶段平均速度、校验用时和最终文件 SHA-256。必要时在服务器独立计算 SHA-256 并在下载前填入。分别记录只读测速和完整落盘结果，注意 Wi-Fi 波动、服务器缓存及手机温度。

## 生成正式包

维护者需安全保管签名密钥，不要将证书私钥、口令或签名配置提交到版本库。独立分支请先更换应用 ID 和 `Release.REPO`，使用自己的签名和发行地址，并对应调整脚本与测试中的包名校验。

1. 选择稳定版本 `x.y.z`，次版本和补丁为 0 至 99，`versionCode = x × 10000 + y × 100 + z`。保持包名与签名身份一致。
2. 运行 `.\build.ps1 :app:assembleRelease`。PowerShell 签名脚本读取环境变量 `DUOSHELF_KEYSTORE`、`DUOSHELF_ALIAS` 和 `DUOSHELF_STORE_PASS`。默认别名为 `duoshelf`，示例脚本假定密钥密码与密钥库密码相同。建议从凭据管理器注入，避免把口令写入命令历史。Windows 本机也支持被忽略的 `.local/signing` 目录下以当前用户 DPAPI 保护的口令。
3. 运行 `.\sign-release.ps1 -NotesFile 本地发行说明.md`。脚本校验包名、版本、非调试标志和 APK 对齐，签名并执行 apksigner 验证。发行说明最多 1500 个字符。
4. 安装 QA 包后运行 `.\qa\device-checks.ps1 -Mode artifact -ExpectedSigner 预期证书的64位十六进制摘要`，核对清单、包身份与签名。用模拟的已安装版本验证严格升级、拒绝降级和拒绝不同签名。Windows ADB 的标准输入可能改变 CRLF 字节，当前测试脚本以 Base64 流式传入测试包私有目录，在设备上还原并再次核对 SHA-256。
5. 在经过复核的提交上创建 GitHub 稳定版 `vx.y.z`，上传 `dist/DuoShelf-x.y.z.apk`、对应的 `.apk.sha256` 与 `dist/duoshelf.json`。禁止上传本地签名环境、过渡包、设备信息或测试日志。更新客户端优先读 GitHub Releases API，失败时读同一仓库最新正式版附带的清单。
6. 发行后运行 `.\qa\device-checks.ps1 -Mode release -ExpectedSigner 预期证书的64位十六进制摘要`，由 Android 端读取公开发行页并回下载验证。该验证不会发起系统安装。

## 初版验证范围

- 在 Android TV 36 x86_64 的隔离模拟器中，桌面应用列表能显示中文横幅。用方向键和确认键启动正式版后，主界面进入前台。系统已注册 24 小时间隔的更新任务。用遥控器菜单打开「新系统窗口」后，Android 同时保留两个应用任务，分别处于前台和后台。
- 保留早期开发版安装时，先用仅供原设备使用的本机签名轮换包，再安装从 GitHub 下载的公开版。模拟器的应用 ID、首次安装时间和数据目录 inode 保持一致。新用户只需公开版。
- 正式 APK 的本地清单与 GitHub 回下载验证均通过。模拟旧版签名匹配时验证放行，同版本、低版本、包名和证书不符时验证拒绝。系统安装确认仍由用户完成。
- 电视界面回归测试覆盖方向键焦点、双栏文件操作、SMB 主机共享枚举、从子目录返回共享、重新进入子目录，以及单文件下载设置。SMB 3.0、SFTP、FTP、FTPS 和两种 WebDAV 在 Android TV 36 中均通过回环读取测试。
