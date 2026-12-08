# 私有化构建与可配置端点

同一套 Android 源码会为不同客户/部署打包，因此应用 ID、管理服务器地址、更新清单地址和调试包上传地址都在构建时注入，Java 代码中不写死任何客户域名。默认值指向 Cloink 官方部署，未传参时行为与公开构建一致。

## 1. 可配置项

所有项都同时支持 Gradle `-P` 参数与同名环境变量；`-P` 优先。

| 名称 | 默认值 | 作用 | BuildConfig 字段 |
| --- | --- | --- | --- |
| `CLOINK_APPLICATION_ID` | `io.cloink.client` | 应用包名（applicationId）。`NETBIRD_APPLICATION_ID` 作为兼容别名，优先级低于 `CLOINK_APPLICATION_ID` | `BuildConfig.CLOINK_APPLICATION_ID` |
| `CLOINK_SERVER_URL` | `https://cloink.4w.ink` | 默认管理服务器地址；同时是第 4 节上传服务的默认来源 | `BuildConfig.CLOINK_SERVER_URL` |
| `CLOINK_RELEASE_API_URL` | `https://one.4w.ink/api/version-releases/public` | 应用内更新使用的已签名发布清单地址 | `BuildConfig.CLOINK_RELEASE_API_URL` |
| `CLOINK_DEBUG_UPLOAD_URL` | 空 | 调试包上传服务地址；为空时由 Go 核心从当前管理服务器推导 `${CLOINK_SERVER_URL}/api/debug-bundles/upload-url` | `BuildConfig.CLOINK_DEBUG_UPLOAD_URL` |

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

- Release 签名沿用上游环境变量：`NETBIRD_UPLOAD_STORE_FILE`、`NETBIRD_UPLOAD_STORE_PASSWORD`、`NETBIRD_UPLOAD_KEY_ALIAS`、`NETBIRD_UPLOAD_KEY_PASSWORD`。
- 仅当 `app/google-services.json` 存在时才启用 Firebase Crashlytics/Analytics；自定义 applicationId 的构建不要写入该文件。
