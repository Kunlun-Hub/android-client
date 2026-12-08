# 私有化构建与可配置端点

同一套 Android 源码会为不同客户/部署打包，因此应用 ID、管理服务器地址、更新清单地址和调试包上传地址都在构建时注入，Java 代码中不写死任何客户域名。默认值指向 Cloink 官方部署，未传参时行为与公开构建一致。

## 1. 可配置项

除 `CLOINK_RELEASE_PUBLIC_KEY` 与 `CLOINK_VERSION`（只注入 Go 核心，见第 3 节）外，所有项都同时支持 Gradle `-P` 参数与同名环境变量；`-P` 优先。

| 名称 | 默认值 | 作用 | BuildConfig 字段 |
| --- | --- | --- | --- |
| `CLOINK_APPLICATION_ID` | `io.cloink.client` | 应用包名（applicationId）。`NETBIRD_APPLICATION_ID` 作为兼容别名，优先级低于 `CLOINK_APPLICATION_ID` | `BuildConfig.CLOINK_APPLICATION_ID` |
| `CLOINK_SERVER_URL` | `https://cloink.4w.ink` | 默认管理服务器地址；同时是第 4 节上传服务的默认来源 | `BuildConfig.CLOINK_SERVER_URL` |
| `CLOINK_RELEASE_API_URL` | `https://one.4w.ink/api/version-releases/public` | 应用内更新使用的已签名发布清单地址 | `BuildConfig.CLOINK_RELEASE_API_URL` |
| `CLOINK_DEBUG_UPLOAD_URL` | 空 | 调试包上传服务地址；为空时由 Go 核心从当前管理服务器推导 `${CLOINK_SERVER_URL}/api/debug-bundles/upload-url` | `BuildConfig.CLOINK_DEBUG_UPLOAD_URL` |
| `CLOINK_RELEASE_PUBLIC_KEY` | 空 | 校验已签名发布清单的 Ed25519 公钥，base64 编码的 SubjectPublicKeyInfo DER；只由 `build-android-lib.sh` 通过 `-X` 注入 Go 核心 | 无（仅 Go 核心） |
| `CLOINK_VERSION` | 空 | Go 核心上报的客户端版本；非空时只由 `build-android-lib.sh` 通过 `-X` 注入，发布构建传入与 Gradle `versionName` 相同的值 | 无（仅 Go 核心） |

`namespace` 固定为 `io.netbird.client`，不随 applicationId 改变；Go 绑定包名固定为 `io.netbird.gomobile`。

### 示例

只改包名和服务器：

```bash
./gradlew :app:assembleDebug \
  -PNETBIRD_APPLICATION_ID=com.example.altapp \
  -PCLOINK_SERVER_URL=https://test.example
```

发布构建：

```bash
./gradlew :app:assembleRelease \
  -PNETBIRD_APPLICATION_ID=com.other.app \
  -PCLOINK_SERVER_URL=https://vpn.other.example
```

同时覆盖更新清单和调试上传地址：

```bash
./gradlew :app:assembleRelease \
  -PCLOINK_APPLICATION_ID=com.other.app \
  -PCLOINK_SERVER_URL=https://vpn.other.example \
  -PCLOINK_RELEASE_API_URL=https://vpn.other.example/api/version-releases/public \
  -PCLOINK_DEBUG_UPLOAD_URL=https://vpn.other.example/api/debug-bundles/upload-url
```

环境变量写法（CI 中更方便）：

```bash
export CLOINK_APPLICATION_ID=com.other.app
export CLOINK_SERVER_URL=https://vpn.other.example
export CLOINK_RELEASE_API_URL=https://vpn.other.example/api/version-releases/public
./gradlew :app:assembleRelease
```

## 2. 验证注入结果

构建后直接查看生成的 BuildConfig 与合并后的 Manifest：

```bash
find app/build/generated -name BuildConfig.java -path '*debug*' -exec grep -H "CLOINK_" {} \;
grep -n "package=" app/build/intermediates/merged_manifests/debug/*/AndroidManifest.xml
```

可配置构建的验证命令：

```bash
./gradlew :app:assembleDebug \
  -PNETBIRD_APPLICATION_ID=com.example.altapp \
  -PCLOINK_SERVER_URL=https://test.example
```

预期：`BuildConfig.CLOINK_APPLICATION_ID = "com.example.altapp"`、`BuildConfig.CLOINK_SERVER_URL = "https://test.example"`，合并 Manifest 中 `package="com.example.altapp"`。

## 3. Go 核心（AAR）也需要同样的参数

Java 层只负责界面与更新检查；管理服务器默认值和更新清单地址的最终来源在 Go 核心。`build-android-lib.sh` 会读取上面同名的环境变量并通过 `-ldflags -X` 注入：

```bash
CLOINK_APPLICATION_ID=com.other.app \
CLOINK_SERVER_URL=https://vpn.other.example \
CLOINK_RELEASE_API_URL=https://vpn.other.example/api/version-releases/public \
./build-android-lib.sh
```

对应关系：

- `CLOINK_APPLICATION_ID` → WireGuard 套接字目录 `/data/data/<applicationId>/cache/wireguard`，以及 OAuth 回调 scheme `<applicationId>://oauth2/callback`。
- `CLOINK_SERVER_URL` → `profilemanager.DefaultManagementURL` / `DefaultAdminURL`。
- `CLOINK_RELEASE_API_URL` → `version.DefaultReleaseAPIURL`。
- `CLOINK_RELEASE_PUBLIC_KEY` → `version.UpdatePublicKeyBase64`；只有非空时才追加该 `-X`，为空（CI 默认）时完全不注入，Go 核心使用内置公钥。
- `CLOINK_VERSION` → `version.version`（`version.NetbirdVersion()`）；即管理服务器、仪表盘和调试包中显示的客户端版本。优先级为：脚本显式参数 > `CLOINK_VERSION` > 现有 dev-/tag 推导，仅去掉开头的 `v`。发布构建必须让它与应用 `versionName` 一致：本仓库不发布上游的版本 tag，若沿用 tag 推导，Go 核心会报告一个过期的旧版本（例如应用为 0.85.x 时核心仍显示 0.77.1+b8f55437），管理端排障和调试包都会失真。build-debug 与本地构建不设置该变量，行为保持不变（`ci-<sha>` / `dev-<sha>`）。

### 更新清单校验公钥 `CLOINK_RELEASE_PUBLIC_KEY`

- 作用：应用内更新读取 `CLOINK_RELEASE_API_URL` 返回的发布清单，Go 核心用该公钥校验清单签名；签名不符的清单不会被采纳。用于自建部署时，客户端必须持有与该部署一致的公钥，否则无法验证自己的发布清单。
- 与服务端的关系：它是服务端签名发布清单所用 Ed25519 私钥的公钥。私钥只存在于服务端（cloink-server），公钥随客户端分发；它是公开数据，**不是密钥材料**，可以明文写进工作流输入。
- 格式：Ed25519 公钥的 SubjectPublicKeyInfo DER（44 字节）做标准 base64（带 `=` 填充，共 60 个字符，以 `MCowBQYDK2VwAyEA` 开头）。生成方式：`openssl pkey -in <private.pem> -pubout -outform DER | base64 -w0`。
- 注入位置：只进 Go 核心（`build-android-lib.sh` 的 `-ldflags -X`），Java 层没有对应的 BuildConfig 字段；因此**换公钥必须重建 AAR**，与第 3 节其他参数一致。

OAuth 回调的 scheme 在固定版本的 Go 核心里是一个常量。`build-android-lib.sh` 会在 `gomobile bind` 前按本次 `applicationId` 改写 `client/android/login.go` 的 `androidSSORedirectURL`，绑定完成后恢复子模块文件（不改变子模块 pin）；应用 Manifest 使用 `${applicationId}` 注册同一个 scheme。因此**自定义 applicationId 时也必须用相同参数重建 AAR**，否则浏览器回调地址与应用注册的 scheme 不一致。

因此为其他部署出包时，**先**用相同参数重建 AAR，**再**用相同参数执行 Gradle：

```bash
CLOINK_APPLICATION_ID=com.other.app \
CLOINK_SERVER_URL=https://vpn.other.example \
CLOINK_RELEASE_API_URL=https://vpn.other.example/api/version-releases/public \
./build-android-lib.sh

./gradlew :app:assembleRelease \
  -PCLOINK_APPLICATION_ID=com.other.app \
  -PCLOINK_SERVER_URL=https://vpn.other.example \
  -PCLOINK_RELEASE_API_URL=https://vpn.other.example/api/version-releases/public
```

如果 AAR 仍是默认构建，应用启动并且引擎运行后，会把 `CLOINK_RELEASE_API_URL` 作为环境变量传给 Go 核心，使已安装客户端在本次进程内也能指向自定义更新清单。

## 4. 调试包上传

- `CLOINK_DEBUG_UPLOAD_URL` 为空（默认）：由 Go 核心按当前 profile 的管理服务器推导上传服务，协议与自托管 Cloink 服务一致。
- 非空：应用先生成本地 zip（`DebugBundleFile`），再按与核心相同的协议直接上传到该地址：`GET <url>?id=<sha256(managementURL)>` 取得预签名 `url`/`key`，随后 `PUT` 上传 zip。仅接受 `https`，单个文件上限 50 MiB。
- “保存到文件”始终保留，不依赖上传服务。

## 5. 签名与 Firebase

- Release 签名读取环境变量 `CLOINK_UPLOAD_STORE_FILE`、`CLOINK_UPLOAD_STORE_PASSWORD`、`CLOINK_UPLOAD_KEY_ALIAS`、`CLOINK_UPLOAD_KEY_PASSWORD`；工作流把仓库 secret `GPLAY_KEYSTORE` 解码成 `gplay.keystore` 后，把它的路径写入 `CLOINK_UPLOAD_STORE_FILE`。
- 仅当 `app/google-services.json` 存在时才启用 Firebase Crashlytics/Analytics；自定义 applicationId 的构建不要写入该文件。

## 6. 发布工作流（`build-release.yml`）手动触发参数

`release` 事件（tag 发布）不读取这些输入，行为与之前一致；手动触发（`workflow_dispatch`）时每个输入都可以留空，留空即沿用默认。

| 输入 | 默认 | 作用 |
| --- | --- | --- |
| `application_id` | 空 | 应用包名；为空时为 `io.cloink.client` |
| `version_name` | 空 | 非空时直接作为本次构建的 versionName 与产物名；为空时沿用原逻辑（`release` 事件取 tag，手动触发取 `<最近 release tag>-snapshot-<短 sha>`） |
| `server_url` | 空 | 非空时导出为 `CLOINK_SERVER_URL` |
| `release_api_url` | 空 | 非空时导出为 `CLOINK_RELEASE_API_URL` |
| `release_public_key` | 空 | 非空时导出为 `CLOINK_RELEASE_PUBLIC_KEY`；base64 的 Ed25519 SubjectPublicKeyInfo DER，公开数据，不是 secret |

导出的环境变量是 job 级环境变量，composite action、`build-android-lib.sh` 与 Gradle 都会读到；versionCode 仍取 `github.run_number + 41`，与输入无关。签名与 Firebase 仍走仓库/环境 secret，工作流文件里不新增任何 secret。

`Build Android` 步骤还会把解析后的 `version_name` 作为 `CLOINK_VERSION` 传给 composite action，`build-android-lib.sh` 用它注入 Go 核心的 `version.version`。因此发布构建的 Go 核心版本与应用版本始终一致，管理服务器、仪表盘与调试包上报的就是实际构建的 0.85.x，而不是本仓库里上游 tag 推导出的旧版本。

示例（测试环境出包）：

```bash
gh workflow run build-release.yml \
  -f version_name=0.6.5-test1 \
  -f server_url=https://test.example \
  -f release_api_url=https://test.example/api/version-releases/public \
  -f release_public_key=MCowBQYDK2VwAyEA...
```

产物（APK 与 AAB）作为本次运行的 artifact 上传，保留 14 天。
