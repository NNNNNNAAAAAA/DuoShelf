# 跨应用收件测试

测试包 cn.duoshelf.incomingfixture 与双栖文件使用不同证书和 UID，仅向 cn.duoshelf.qa 或 cn.duoshelf 发送固定的合成样本。发送入口要求系统 DUMP 权限，供已核验的测试设备上的 shell 启动。提供方不导出，只支持临时单文件只读授权。应用没有联网、媒体或存储权限，测试数据只存入自己的私有目录。发送时不读取任何真实文件。

## 离线构建

在项目根目录执行下列脚本。需要 JDK 17、Android SDK 36 与 Build Tools 36.0.0。脚本从项目本机配置或 JAVA_HOME 和 ANDROID_HOME 读取工具，生成物位于 .local/incoming-qa。它调用 javac、D8、aapt2、zipalign 和 apksigner。测试用独立证书保存在本目录的 build 内，重新构建可覆盖安装。无需 Gradle。

~~~powershell
.\qa\incoming\build.ps1
~~~

## 在核验过的专用模拟器上操作

以下是调用示例。没有脚本会主动连接、查询或修改任何设备。示例中的 Invoke-CheckedAdb 由现有 QA 目标核验脚本提供。请选择已核实的专用模拟器，并确保已安装待测 APK。发送时用 --es target 指明包名。默认是 QA。测试签名发行版时换成 cn.duoshelf。

~~~powershell
$fixture = '.local/incoming-qa'
Invoke-CheckedAdb install --no-streaming -r -t "$fixture/IncomingFixture.apk"
Invoke-CheckedAdb shell am start -W -f 0x10008000 -n cn.duoshelf.incomingfixture/.SendActivity --es target cn.duoshelf.qa --es test resolver
Invoke-CheckedAdb shell run-as cn.duoshelf.incomingfixture cat files/result.json | Set-Content -Encoding utf8 "$fixture/resolver.json"
python -X utf8 .\qa\incoming\verify.py "$fixture/resolver.json" --test resolver --match VIEW=text/plain --match VIEW=image/png --match SEND=text/plain --match 'SEND_MULTIPLE=*/*'
~~~

resolver 用系统 PackageManager 查询 26 个 MIME 类型与 VIEW、SEND、SEND_MULTIPLE 三类动作的组合，另测网页不应误匹配。查询限定目标包、接收 Activity 名和 DEFAULT 类别。它不会弹选择器。需检查具体条目时用 --match 或 --no-match 跟 ACTION=MIME。

~~~powershell
Invoke-CheckedAdb shell am start -W -f 0x10008000 -n cn.duoshelf.incomingfixture/.SendActivity --es target cn.duoshelf.qa --es test view-text --es route implicit
~~~

route 默认 explicit，直接指定 cn.duoshelf.IncomingActivity。implicit 只限定目标包，交由 Android 按过滤条件匹配。无匹配时报告 unresolved。Android 拒绝分发时报告 blocked。sent 只表示分发调用返回，验收仍需接收界面、读取日志或落盘字节。每条命令均会重新创建发送方测试任务，生成独立 URI 和新 id。多轮测试请按顺序启动，检查当前 result.json 中的 test 和 id。

## 样本和操作

| 测试名 | 方式 | 核对点 |
| --- | --- | --- |
| view-text，view-png | VIEW URI | 随手记 · 玉兰.txt 的正文含 DuoShelf-TEXT-914。四色图样.png 为 480 × 320 四色测试卡，中央有白环 |
| view-once-pdf，view-once-png，view-once-text | VIEW，单次读取 | 单次翻页.pdf、单次图样.png、单次来信.txt 与普通版本共用相同内容。每次启动只允许第一回打开 |
| view-changing | VIEW，先后两个版本 | 变化文本.txt 两版均为 307,200 字节。第一次开头是 DuoShelf-CHANGE-A-314，再次打开变为 DuoShelf-CHANGE-B-926 |
| view-pdf | VIEW，application/pdf | 双色翻页.pdf 首页为绿色横幅、两条线和 DuoShelf-PDF-428，次页为橙色横幅、三条线和 DuoShelf-PDF-629 |
| view-epub | VIEW，application/epub+zip | 玉兰小集.epub 第一章“清晨的花瓣”，正文含 DuoShelf-EPUB-642 |
| view-docx | VIEW，DOCX 标准 MIME | 玉兰观察记录.docx 正文含 DuoShelf-DOCX-853 |
| view-once-md | VIEW，text/markdown | 湖畔骑行.md 应显示清单、表格和代码块。切到源码核对原文，切回排版后检查只读取一次 |
| view-once-html | VIEW，text/html | 春天的手记.html 应呈现带内嵌图形的湖畔笔记，网页中脚本不执行。切到高亮源码后再返回，检查只读一次及 DuoShelf-HTML-914 标记 |
| view-xhtml | VIEW，application/xhtml+xml | 没有 DISPLAY_NAME 的同一份网页应按 MIME 推断 .xhtml，支持网页和源码切换 |
| view-code | VIEW，application/octet-stream | 玉兰示例.kt 正文含 DuoShelf-CODE-161，检查 Kotlin 高亮和注释 |
| multiple-empty | SEND_MULTIPLE，三份真实的 content URI | 采样序列.bin 131,073 字节，确实为空.bin 0 字节，随附说明.txt 38 字节。分别核对长度、内容和保存名称 |
| view-bin | VIEW URI | 请求和提供方均报 application/octet-stream，文件名为通用类型 · 玉兰.txt，内容同 view-text |
| send-text，send-png | SEND，EXTRA_STREAM | 标准单文件，系统可能自动补 ClipData |
| send-extra，multiple-extra | 仅 EXTRA_STREAM 含 URI | 另给空文本 ClipData 抑制系统自动迁移，单独授权每个 URI，在发送方重新显示时撤销 |
| send-clip，multiple-clip | 仅 ClipData 持 URI | 发送方未放 EXTRA_STREAM |
| send-both，multiple | 两种载体给同一组 URI | 单份文本或文本加 PNG，避免同一个 URI 被处理两次 |
| duplicate-names | 两份不同内容同名 | 都叫重名记录.txt，两个 SHA-256 不同。新文件都应保留，旧文件不变 |
| duplicate-uri | 两次同一 URI | 检查重复项策略，files 只记唯一内容 |
| view-no-name | VIEW，image/png | 提供方返回空的 DISPLAY_NAME，URI 末尾无扩展名。按 MIME 补出 .png 后应出现四色图样和中央白环 |
| cancel-query | SEND，仅元数据 | 见到 query-start 后在 15 秒内返回，检查 query-cancelled 事件及没有任何 open 记录 |
| cancel | 普通 SEND | 在确认页取消或返回，核对无新增文件 |
| slow | SEND，8 MiB 慢速管道 | 进度出现后取消。pipe-start 后应有 pipe-closed，核对无残留文件 |
| denied，denied-view | SEND 或 VIEW，不授权 | 不应打开私有内容，拒绝或提示读取失败 |
| plain-text，plain-clip | 文本或仅文本 ClipData | 分享文字含 DuoShelf-PLAIN-517，没有文件 URI |
| bad-name，bad-backslash，bad-mixed | 名称含上级目录片段 | 拒绝非法名称，不得写入父目录。混合组含一份有效文本 |
| bad-scheme，empty | 非 content URI 或空 SEND | 拒绝，不转交浏览器或其他应用 |
| unknown-size | SIZE 为 null | 内容同普通文本，实际长度可用 |
| short，long，zero-long | SIZE 与实际长度冲突 | 分别是实际 3 声明 4096，实际 18 声明 3，实际 23 声明 0；不得造成静默截断或残留 |

## 证据及离线断言

请在接收端读取结束或已取消之后再采集审计。若接收端 UI 与取证脚本产生 UTF-8 XML，可以用 --ui 和 --contains 校验标记。

~~~powershell
Invoke-CheckedAdb shell run-as cn.duoshelf.incomingfixture cat files/result.json | Set-Content -Encoding utf8 "$fixture/result.json"
Invoke-CheckedAdb shell run-as cn.duoshelf.incomingfixture cat files/audit.jsonl | Set-Content -Encoding utf8 "$fixture/audit.jsonl"
python -X utf8 .\qa\incoming\verify.py "$fixture/result.json" --test view-text --route implicit --audit "$fixture/audit.jsonl" --access opened
~~~

日志按 id 区分。result 的 files 数组包含 name、mime、bytes、declaredBytes、sha256。audit 的 callerUid 可确认实际读取来自目标 UID。--access opened 要求所有预期的唯一 URI 都被接收端 UID 打开。--access no-open 适用于无读权限。--access pipe-closed 要求成功发出过第一块数据且管道在写完前已关闭。拒绝未授权时还需检查实际界面，不要把没有发起成功当成拒绝成功。

保存断言使用专用目标目录在操作前后的两份 sha256sum 清单，格式为每行 64 位十六进制、空格和文件路径。文件名可以含空格。需要覆盖隐藏临时文件，检查上级目录时也应纳入目标外部的测试范围。空目录用空清单，前后路径记法保持一致。verify.py 只读取本地材料。

~~~powershell
python -X utf8 .\qa\incoming\verify.py "$fixture/result.json" --test duplicate-names --audit "$fixture/audit.jsonl" --access opened --saved --before before.txt --after after.txt
python -X utf8 .\qa\incoming\verify.py "$fixture/result.json" --test denied --audit "$fixture/audit.jsonl" --access no-open --unchanged --before before.txt --after after.txt
python -X utf8 .\qa\incoming\verify.py "$fixture/result.json" --test slow --audit "$fixture/audit.jsonl" --access pipe-closed --unchanged --before before.txt --after after.txt
~~~

--saved 检查已有文件哈希不变，新增文件的哈希和数量与源完全相符。单文件或没有重名的多文件可再加 --keep-names。--unchanged 检查所有路径和哈希均不变。--status blocked 与 --status unresolved 用于明确测试分发层的拒绝，不表示接收界面运行过。退出码 0 表示所选断言通过。

## 复查文档和混合批次

每条测试使用上文启动模板，将 --es test 换成待查用例名。先在界面确认对应文档已显示或转存成功，然后重新采集 result.json 和 audit.jsonl。下列示例假定每条用例分别保存同名的 .json、.jsonl 和 UI 层级 .xml。PDF 需要实际翻页并看截图，绘制进页面的标记通常不在无障碍节点文本中。只有打开记录不能证明两页渲染正确。

~~~powershell
python -X utf8 .\qa\incoming\verify.py view-pdf.json --test view-pdf --audit view-pdf.jsonl --access opened
python -X utf8 .\qa\incoming\verify.py view-epub.json --test view-epub --audit view-epub.jsonl --access opened --ui view-epub.xml --contains DuoShelf-EPUB-642
python -X utf8 .\qa\incoming\verify.py view-docx.json --test view-docx --audit view-docx.jsonl --access opened --ui view-docx.xml --contains DuoShelf-DOCX-853
python -X utf8 .\qa\incoming\verify.py view-code.json --test view-code --audit view-code.jsonl --access opened --ui view-code.xml --contains DuoShelf-CODE-161
python -X utf8 .\qa\incoming\verify.py multiple-empty.json --test multiple-empty --audit multiple-empty.jsonl --access opened --before before.txt --after after.txt --saved --keep-names
~~~

混合批次的空文件不包含任何字节，和之前故意谎报 0 字节的 zero-long 不同。verify.py 会独立生成二进制、空文件和文字的预期内容，对比发送方元数据和 SHA-256。--saved 还会校验落盘内容。使用 --keep-names 时请选择没有同名目标的独立测试目录。

## 取消元数据查询和缺失名称

用 --es test cancel-query 发起普通单文件接收。确认审计日志中当前 id 已出现 query-start，然后立即按返回键或点取消。该用例没有实际的内容文件，提供方最多等待 15 秒。收到了接收端传入的 CancellationSignal 才记 query-cancelled；等满 15 秒记 query-timeout。检查脚本会核对同一 UID、事件顺序、经过时间和没有 open 记录。完成操作后按上文重新采集结果与日志。

用 --es test view-no-name --es route implicit 打开无文件名 PNG。应根据 MIME 类型进入图片预览，实际图像与 view-png 相同。名称为空，保存时不要指定 --keep-names。

~~~powershell
python -X utf8 .\qa\incoming\verify.py cancel-query.json --test cancel-query --audit cancel-query.jsonl --access query-cancelled
python -X utf8 .\qa\incoming\verify.py view-no-name.json --test view-no-name --route implicit --audit view-no-name.jsonl --access opened
~~~

## 预览后保存的一致性

每次先用新的测试 id 打开预览，查看内容标记，再点接收端保存。保存完成后采集日志和目标目录 sha256sum 清单，不要在中途重新发起测试。检查脚本会关联同一 id 的所有访问，区分内容是真正打开了一次还是重试后失败。

单次样本的每次请求都会先出现 open 事件。第一次成功后记 open-first。后续尝试记 open-denied 并抛出 FileNotFoundException。许可按测试 id 原子登记，提供方进程重启后继续生效。预览后保存成功、内容完全一致且仅打开一次时，这三个用例都应通过 --access opened-once --saved。PDF 要核对两页不同标记和横线，PNG 要看到四色卡片及中央圆环，短文本应含 DuoShelf-TEXT-914。

变化文本超过 256 KiB，变化发生在起始位置，末尾两版均为 DuoShelf-TAIL-307200。result.json 中 sha256 对应预览的 A 版，reopenedSha256 对应再次读取的 B 版。每一次重开都会有 open-changed 事件。--saved 始终核对 A 版完整哈希，可以发现误保存 B 版或仅保存前 256 KiB。若接收端会检测变化并要求重新确认，可用 --access changed --unchanged 验证在确认前目标仍完整不变，并另外核对确认弹窗。未明确确认时不应写入 B 版。

~~~powershell
python -X utf8 .\qa\incoming\verify.py view-once-pdf.json --test view-once-pdf --audit view-once-pdf.jsonl --access opened-once --saved --before before.txt --after after.txt
python -X utf8 .\qa\incoming\verify.py view-once-text.json --test view-once-text --ui view-once-text.xml --contains DuoShelf-TEXT-914 --audit view-once-text.jsonl --access opened-once --saved --before before.txt --after after.txt
python -X utf8 .\qa\incoming\verify.py view-once-png.json --test view-once-png --audit view-once-png.jsonl --access opened-once --saved --before before.txt --after after.txt
python -X utf8 .\qa\incoming\verify.py view-changing.json --test view-changing --ui view-changing.xml --contains DuoShelf-CHANGE-A-314 --audit view-changing.jsonl --access opened-once --saved --before before.txt --after after.txt
~~~

## 后台切换应用语言再分享

Android 13 及以上可用系统的单应用语言设置复测首次收件。保持系统语言不变，先打开接收页再按返回，让双栖文件留在后台。此时把应用语言从德语改成西班牙语，再由测试发送器启动新的 multiple 样本。不要强制停止接收进程，也不要先进入主页。

第一次重进页面就应显示 Recibir archivos、Elegir otra carpeta 和 Guardar archivos。初次读到的文案、目标位置、取消及保存都应属于新语言。若只在第二次打开时变为西班牙语，检查 Screen 创建时的语言绑定。用同一方法依次覆盖德语、西班牙语、俄语、乌克兰语、英语和中文。每次直接返回，收件目录应无新增文件，提供方对附件的 open 计数应为零。恢复进入测试前的应用语言。

自动化用例位于 LanguageChecks.kt。它在切换语言后模拟应用层仍持有上一种语言的情况，检查窗口注册时会重新同步收件标题。进入应用内切换语言还应保留现有两个标签和筛选词。
