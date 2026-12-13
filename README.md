# KQAssistant / KQ 助手

基于 Android WebView 的内部工具集，当前包含：

- **作业水印助手**：作业记录表 + 水印相机拍照归档 + xlsx/zip 导出；
- **水印相机**：经典时间地点 / 工程记录模板，定位拍照；
- **镟轮数据**：拍照识数 → 人工确认 → 自动填表 → 导出 xlsx；
- **食堂餐卡**：内部 H5 页面入口；
- **人力资源打卡 / 员工培训自动答题**：默认隐藏，按配置激活。

应用通过 JavaScript 注入 + Kotlin 原生 Bridge，在同一个 WebView 中承载远程业务系统，并内置本地页面（作业管理 / 模型设置 / 图片识别 / 表格导出）。

> **声明**：本工具仅用于合法授权的内部测试、自身考勤打卡或学习研究。请勿用于任何违反公司制度、法律法规或侵犯他人权益的场景。使用本工具产生的任何后果由使用者自行承担。

---

## 目录

- [功能入口](#功能入口)
- [作业水印助手](#作业水印助手)
- [水印相机](#水印相机)
- [镟轮数据模块](#镟轮数据模块)
- [食堂餐卡](#食堂餐卡)
- [技术栈](#技术栈)
- [项目结构](#项目结构)
- [构建](#构建)
- [使用说明](#使用说明)
- [数据存储](#数据存储)
- [权限](#权限)
- [版本与发布](#版本与发布)
- [坐标系说明](#坐标系说明)
- [已知限制](#已知限制)
- [贡献与许可](#贡献与许可)

---

## 功能入口

启动页（`assets/launcher.html`）提供入口，右上角 ⚙ 为**模型/服务商设置**：

| 入口 | 地址/页面 | 说明 |
|------|-----------|------|
| 作业水印助手 | `com.workcam.maintenance.ui.MainActivity`（原生） | 作业记录表、水印拍照、导出 |
| 水印相机 | `com.kqassistant.watermark.CaptureActivity`（原生） | 经典/工程模板，定位拍照 |
| 镟轮数据 | `assets/xuanlun.html`（本地） | 拍照识数 → 确认 → 导出 xlsx |
| 食堂餐卡 | `https://stxf.hncsmtr.com:3443/h5/#/pages/index/index` | 固定竖屏，不注入 JS |
| 人力资源 | `hr-mobile.hncsmtr.com:7443` | 默认隐藏；激活后注入 `inject.js` |
| 员工培训 | `hrt-mobile.hncsmtr.com:8085` | 默认隐藏；激活后注入 `autoexam.js` |

说明：

- 人力资源 / 员工培训默认不显示。需要时在设置中「添加服务商」，名称、地址、API Key 均填 `csdt`，App 会从 Gitee 的 `kq_config` 读取开关；启动时先保持隐藏，校验通过后才显示。断网、配置不可达、`enabled=false` 或校验失败都会关闭隐藏功能，需要重新添加 csdt 激活。
- 人力资源与员工培训共用同一 WebView 与 Cookie（SSO）；镟轮数据为纯本地页面，不需要登录。
- 食堂餐卡复用同一 WebView/UA，但不注入任何脚本，并锁定竖屏。

---

## 作业水印助手

### 功能

- **新建作业**：填作业人、作业区域、设备编号、作业地点、日期、备注、作业内容；
- **作业地点**：调起水印相机同款地点列表，手动选择或直接输入；
- **记录表**：按作业内容生成专项验/互验槽位，点槽位调起水印相机（工程记录模板）拍照；
- **归档**：照片复制到 `works/<作业ID>/<日期>/`，记录表内显示缩略图；
- **导出**：生成专项验记录表 xlsx，或把照片打包 zip，通过系统分享/保存；
- **删除**：删除作业时连带删除归档照片和作业 JSON；
- **清理无用数据**：清理无主作业目录与旧导出中转文件。

### 模板与入口

- 从 launcher 直接进「水印相机」→ **经典时间地点模板**；
- 从作业详情记录表点拍照 → **工程记录模板**；
- 模板由调起方 Intent 决定，进入后不会被“上次使用的模板”覆盖；取景页内仍可手动切换。

---

## 水印相机

- **经典时间地点**：大时间、日期、星期、地点；
- **工程记录**：工程名称、作业内容、作业人、设备编号等字段；
- **定位**：地点列表选择 + 自定义输入，支持地址级别（省/市/区/镇）；
- **保存**：成片写入公共相册 `Pictures/WatermarkCamera`；作业水印助手另存归档副本；
- **分享**：图片通过 MediaStore 临时目录分享，兼容只认媒体库 URI 的聊天软件。

---

## 镟轮数据模块

### 功能

- **作业管理**：新建作业只填「线路 + 车号」，自动生成 6 节（如 4 号线 047048 → `04A047/04B047/04C047/04C048/04B048/04A048`）；
- **每节独立参数**：日期、镟修人、复核人（各节可不同，原生持久化）；
- **每轴上传**：`04A047-1 … -4` 各一行，点「上传照片」→「拍照 / 从相册选择」；
- **透视校正**：自动预检纸张四角，可拖动微调；确认后透视变换 + 灰度增强，保留原图与增强图；
- **多模态识别**：提取轮对ID/车辆ID/方向/加工前与加工后左右轮数据；主模型失败自动回退备选模型；
- **原生识别队列**：任务、状态、结果持久化，切换页面/刷新/重启不会丢任务；
- **人工确认**：识别结果先进入 `pendingData`，状态显示“识别成功（待确认）”；点「确认」进编辑页核对，点「保存」后才写入表格和导出；
- **预览/导出**：15 列表格、公式实时计算，导出保留公式与格式的 6 页 xlsx。

### 文件与数据结构

- 作业元数据：`xuanlun/jobs/<id>.json`，一个作业一个文件；
- 照片：`xuanlun/<id>/<节>/<轴>.jpg`（增强图）与 `<轴>_orig.jpg`（原图）；
- 模型配置：内部 `kqassistant_config` 的 `xuanlun_models`；
- 空白模板：`assets/xuanlun/template.xlsx`（公式/合并/样式保留）。

---

## 食堂餐卡

- 入口：`https://stxf.hncsmtr.com:3443/h5/#/pages/index/index`；
- 与 HR/考试共用 WebView、UA、Cookie；
- **不注入 JS**，不做页面修改；
- 固定竖屏，离开后恢复系统旋转。

---

## 技术栈

- **Kotlin**：WebView 宿主、Bridge、相机/相册、透视校正、识别队列、存储；
- **JavaScript**：注入脚本 + 本地页面（作业、设置、编辑、预览、导出）；
- **CameraX**：水印相机取景/拍照；
- **ExcelJS**：镟轮 xlsx 读写（`assets/exceljs.min.js`）；
- **XlsxWriter**：作业水印 xlsx 导出；
- **Android Gradle Plugin 8.x**，`compileSdk = 34`，`minSdk = 24`；
- 依赖：`androidx.core:core-ktx`、`androidx.appcompat:appcompat`、`material`、`androidx.webkit:webkit`、`androidx.camera:camera-*`。

---

## 项目结构

```
KQAssistant/
├── app/
│   ├── build.gradle.kts                  # 版本号、APK 输出命名
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/
│       │   ├── launcher.html             # 启动页
│       │   ├── inject.js                 # 人力资源注入脚本
│       │   ├── autoexam.js               # 员工培训注入脚本
│       │   ├── xuanlun.css / xuanlun-common.js
│       │   ├── xuanlun.html              # 镟轮作业列表
│       │   ├── xuanlun-job.html          # 作业详情（预览/上传/队列）
│       │   ├── xuanlun-edit.html         # 编辑页（图片/数据）
│       │   ├── xuanlun-models.html       # 当前/备选模型
│       │   ├── xuanlun-settings.html     # 服务商/模型库/测试
│       │   ├── exceljs.min.js
│       │   └── xuanlun/template.xlsx
│       ├── java/com/kqassistant/
│       │   ├── MainActivity.kt           # WebView、注入分流、拍照/识别入口
│       │   ├── JSBridge.kt               # 页面/存储/LLM/图片/xlsx/分享
│       │   ├── XuanlunQueue.kt           # 原生识别队列
│       │   ├── XuanlunJobStore.kt        # 镟轮作业 JSON 存储
│       │   ├── StoragePaths.kt           # xuanlun/、works/ 统一路径
│       │   ├── XuanlunCropActivity.kt    # 透视校正
│       │   ├── CropView.kt
│       │   ├── LocationHelper.kt
│       │   └── ImagePluginHandler.kt
│       └── java/com/workcam/maintenance/ # 作业水印助手（源码并入 app 模块）
├── watermark/                            # 水印相机模块 com.kqassistant.watermark
├── modules/autoexam/                     # 培训自动答题（后端/题库/油猴脚本）
├── tools/
│   ├── build_apk.ps1                     # 构建并复制 APK 到 dist/
│   └── sync_autoexam.ps1
├── dist/                                 # 本地构建产物（.gitignore）
└── README.md
```

---

## 构建

环境：JDK 17、Android SDK（API 34 编译）、Build-Tools。

```powershell
# 方式一：脚本（自动设置 JAVA_HOME/GRADLE_USER_HOME，并复制 APK 到 dist\）
powershell -ExecutionPolicy Bypass -File tools\build_apk.ps1

# 方式二：手动
$env:JAVA_HOME='D:\KQAssistant\env\jdk'
$env:GRADLE_USER_HOME='D:\KQAssistant\env\gradle-home'
.\gradlew.bat :app:assembleDebug :app:assembleRelease --no-daemon
```

输出：

```
app/build/outputs/apk/debug/KQAssistant-<版本>-debug.apk
app/build/outputs/apk/release/KQAssistant-<版本>-release.apk
```

- 文件名带版本号，构建后复制到 `dist/`；
- Release 当前复用 **debug keystore**，可直接安装测试；正式分发需配置自己的签名证书；
- 当前正式版：`1.5.3`，`versionCode = 46`。

---

## 使用说明

### 作业水印助手

1. launcher →「作业水印助手」→「新建作业」；
2. 填作业人、区域、设备编号、地点（可点「定位」从地址列表选）、日期、备注、作业内容；
3. 保存后进入作业详情 → 记录表点槽位 → 水印相机（工程记录模板）拍照；
4. 照片自动归档，记录表显示缩略图；
5. 完成后「导出 Excel」或「导出照片 ZIP」，通过系统分享保存。

### 水印相机

1. launcher 直接进入 → 经典时间地点模板；
2. 可在取景页切换模板、调整字段、选择地点；
3. 拍照后成片进入公共相册 `Pictures/WatermarkCamera`；
4. 作业记录表进入时自动使用工程记录模板。

### 镟轮数据

1. launcher →「镟轮数据」→「＋ 新建作业」→ 填线路（如 4）与车号（如 047048）；
2. 进入作业 → 顶部 6 节页签 → 选一节，填日期/镟修人/复核人；
3. 某轴点「上传照片」→「拍照」或「从相册选择」；
4. 四角校正页拖动圆点贴合纸张 →「确认校正」；
5. 识别完成状态为“识别成功（待确认）”，**此时表格仍为空**；
6. 点「确认识别结果」→ 编辑页核对/修改 →「保存」；
7. 表格与导出才写入该轴数据；
8. 全部完成后「导出 Excel」。

### 模型设置

启动页右上角 ⚙：

1. 「＋ 添加服务商」→ 先选类型：
   - **小米 MiMo**：自动填 `https://api.xiaomimimo.com/v1`，使用 `max_completion_tokens` 与 `thinking`；
   - **DeepSeek**：自动填 `https://api.deepseek.com`，使用 `max_tokens`；
   - **自定义**：严格按 OpenAI 兼容规范，只发送 `model` / `messages` / `max_tokens`；
2. 填 API Key → 保存后自动拉取模型列表；
3. 模型列表中点「＋ 添加」加入**可用模型**；
4. 每个可用模型可设置上下文长度、思考等级（默认不发送思考参数；显式选择 low/medium/high 才开启）；
5. 镟轮数据 → 作业列表 →「模型」：选择**当前模型**与**备选模型**（主模型失败时回退）。

请求参数原则：不发送 `temperature`、`top_p` 等采样参数，统一使用模型默认值；思考强度默认不写进请求。

---

## 数据存储

### 外部应用私有目录

统一根目录（无需存储权限；外部不可用时回退内部 `filesDir`）：

```
Android/data/com.kqassistant/files/
├── xuanlun/
│   ├── jobs/<id>.json                   镟轮作业元数据
│   ├── <id>/<section>/<axle>.jpg        校正/增强图
│   ├── <id>/<section>/<axle>_orig.jpg   原图
│   └── export/<name>.xlsx               镟轮导出中转
└── works/
    ├── jobs/<id>.json                   作业水印作业元数据
    ├── <id>/<yyyyMMdd>/<photo>.jpg      归档照片
    └── export/<xlsx|zip>                作业导出中转
```

### 内部私有目录

只放配置/状态/缓存：

| 路径 | 内容 |
|------|------|
| `shared_prefs/kqassistant_config.xml` | 模型配置、API Key、HR 打卡配置 |
| `shared_prefs/wm_prefs.xml` | 水印相机设置 |
| `shared_prefs/xuanlun_queue.xml` | 识别队列任务/状态 |
| `cache/` | 相机临时图、缩略图等 |

说明：

- 作业元数据是“一个作业一个 JSON”，不再把整份数据塞进 SharedPreferences；
- 当前版本**不做旧存储迁移**，升级到 1.5.3 需卸载重装/清数据；
- Android 11+ 文件管理器/电脑 MTP 可能无法直接浏览 `Android/data`，但 App 自身读写、分享不受影响；
- 卸载 App 会删除以上所有应用私有数据；公共相册 `Pictures/WatermarkCamera` 的原图不会随卸载删除。

---

## 权限

首次启动一次性申请：

| 权限 | 用途 |
|------|------|
| 相机 | 水印相机、镟轮拍照 |
| 精确/粗略定位 | 水印地点、打卡定位 |
| 读外部存储（≤ Android 12） | 旧系统图片读取 |
| 写外部存储（≤ Android 9） | 旧系统导出/归档 |
| 读取图片/媒体（≥ Android 13） | 图片选择/读取 |

- 启动时集中申请，不在功能使用中逐项弹窗；
- 相机权限被拒绝后，再点拍照会提示去系统设置，不反复弹系统权限框。

---

## 版本与发布

- **当前正式版**：`1.5.3`（`versionCode = 46`）；
- 包名：`applicationId` / `namespace` / 代码包统一为 `com.kqassistant`；
- 发布 tag：`v1.5.3`；
- **调试期规则**：调试新功能时不要递增 `versionCode`，用 `1.5.3-beta-1`、`beta-2`… 区分；确认无 bug 后再提升正式版本号；
- Release APK 当前复用 debug keystore，正式分发前需换正式证书重新签名。

### 1.5.3 主要变更

- 存储统一到外部 `xuanlun/` 与 `works/`，配置改名 `kqassistant_config`；
- 水印模板按入口固定，修复第二次进入沿用上次模板的问题；
- 镟轮识别改为原生持久化队列，结果确认后才写入表格；
- 启动时一次性申请权限；
- 新建/编辑作业地点改用水印相机地点列表；
- 图片分享改走 MediaStore，修复部分聊天软件闪退；
- 作业照片按作业 ID 归档，删除/清理逻辑按 ID 处理。

---

## 坐标系说明

| 坐标系 | 说明 | 使用方 |
|--------|------|--------|
| **WGS-84** | GPS 硬件与国际标准 | 应用内部存储的“真值” |
| **GCJ-02** | 国测局加密坐标（火星坐标） | 高德地图、服务端校验 |
| **BD-09** | 百度二次加密坐标 | KK 原生定位 API |

内部约定：`__hr_real_coords_wgs`（真实）、`__hr_fake_coords_wgs`（模拟）、`__hr_fake_coords_bd09/gcj`（分发）。
详细排查见 [`COORDINATE_SYSTEM_NOTES.md`](./COORDINATE_SYSTEM_NOTES.md)。

---

## 已知限制

- 识别依赖多模态模型能力，票据模糊/反光时可能识别错误，**必须人工核对后再导出**；
- 不同网关对 `reasoning_effort`、`max_tokens` 支持不一，应用会重试/回退，但服务商持续空响应时仍可能失败；
- 水印相机的定位列表依赖系统 Geocoder，部分国产机 POI 数量有限，可用自定义地点兜底；
- 镟轮模板为旧版 `.xls` 转换的 `.xlsx`，模板改版需同步替换；
- ExcelJS 在 WebView 内导出大文件耗时数秒，属正常现象；
- Android 11+ 用户无法方便地手动浏览 `Android/data`，需通过 App 分享/导出；
- 当前 Release 使用 debug 签名，仅适合内部测试安装。

---

## 贡献与许可

- 仅限内部使用；二次分发请保留声明并遵守所在单位制度。
- 题库与业务数据不随仓库分发。
