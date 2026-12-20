# 讲座雷达 · LectureRadar

在 Android 上查看本周、下周和未来三十天的讲座，按兴趣筛选，确认后加入日历。自托管 Python 服务负责保存历史版本、定时刷新和同步。兴趣反馈由手机本地处理。

## 先用模拟数据试运行

需要 Python 3.11 或更高版本。在仓库根目录新建虚拟环境并激活，再执行以下命令。首次初始化请直接运行命令，无需预建 private 目录。演示只读取本机生成的虚构日程，不需要校园账号。

~~~sh
cd server
python -m pip install -r requirements.txt
python -m unittest discover -s tests -v
python -m radar.setup_demo
python -m radar.runtime --root private/data --credentials private/credentials.json --port 8765
~~~

初始化会生成下周两场活动、一个待核验示例和两份不同的随机凭证，分别用于手机和管理页面。凭证只在本地终端显示一次，请妥善保管。服务默认只监听本机回环地址。可在本机访问 `http://127.0.0.1:8765/`，输入管理凭证查看讲座。请勿在手机上使用管理凭证。演示数据按初始化日期生成。

## 连接 Android

1. 在仓库根目录使用 JDK 17 或 21、Android SDK 34，运行 `./gradlew :app:testDebugUnitTest :app:assembleDebug`。Windows 用 `.\gradlew.bat`。安装 `app/build/outputs/apk/debug/app-debug.apk`，最低 Android 8。
2. 在自己的受控网络中用具有可信证书的 HTTPS 反向代理转发到回环端口。只允许自己的设备访问。使用 Tailscale 时，可用其私网 HTTPS 服务，客户端对受支持的私网域名提供连接辅助。
3. 在手机上打开连接设置，输入 HTTPS 根地址和设备凭证。「仅同步已有数据」读取已有结果，「刷新」重新导入活动文件。日历和通知权限按需授权。

## 换成自己的活动

在 `server/private/events.json` 中按示例填写标题、机构、时间、地点和唯一 HTTPS 公告链接。时间使用北京时间。只将已经人工确认的条目标为 `verified`，其他条目设为 `pending`。服务不会抓取链接，也不会执行公告页面的脚本。多次刷新时按机构与链接去重。同一文件内重复出现相同的机构与链接会让整次导入失败。关键字段冲突进入待核验，原记录保留。删除输入行不会自动撤回历史活动，改期和取消需要另行核对日历。每周定时刷新默认关闭，可在设置中开启。可在本机编写适配器把获准使用的数据转换为这个格式。

正式使用时请停止演示进程，由下方命令创建空目录，避免示例混入历史。请勿提前创建 `private/production`。以下命令在 `server/` 内执行，活动文件改为 `private/production/events.json`。

~~~sh
python -m radar.setup_demo --empty --directory private/production
python -m radar.runtime --root private/production/data --credentials private/production/credentials.json --port 8765
~~~

## 数据边界

- 运行目录包含设备凭证摘要、日程、同步状态、资料与备份。服务的定期备份只覆盖数据目录内的部分内容。活动清单和凭证文件需另行妥善备份。请将整个 `server/private/` 保持私密。不要把该目录作为仓库或静态网站发布。
- 服务按单用户设计。持有设备凭证的客户端可以读取活动和共享资料、触发刷新、更改定时刷新设置、提交线索。仅放入有意共享的文件。演示资料目录是 `private/data/Files/`，正式资料目录是 `private/production/data/Files/`。不要把服务直接暴露在公网。
- 公开版保留客户端、API、历史与同步逻辑，采集入口改用本地 JSON。未附带具体学校的采集配置、真实公告、学习资料、日历或任何可用凭证。

## 许可

原创部分可选择 [MIT](LICENSE-MIT) 或 [Apache-2.0](LICENSE-APACHE)。上游代码、资源和数据按各自的[第三方说明](THIRD_PARTY.md)使用。
