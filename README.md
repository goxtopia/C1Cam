# C1Cam

[中文](#介绍) | [English](#english)

## 介绍

C1Cam 是一款独立的开源 Android 相机应用，围绕手动拍摄、画幅构图和色彩处理设计。可以用它日常拍摄、体验不同焦段与宽画幅，也可以搭配沧野 C1（Cangye C1）等外接光学设备使用。

### 拍摄与构图

- **手动与自动对焦**：支持手动对焦距离控制、自动对焦、点击对焦及 AF 锁定。
- **曝光控制**：提供 EV 调节、AE 锁定和多种测光方式，XPAN 模式带直方图与曝光信息。
- **画幅与焦段**：支持经典焦段数码裁切、自定义宽高比、画幅参考线，以及多种 XPAN 宽画幅取景布局。
- **四点定位与透视复原**：在相机预览中进入编辑模式，拖动四个角点设置区域；按指定比例复原照片，也适用于沧野 C1 等设备。
- **方向控制**：拍摄页与设置页固定竖屏，不跟随系统自动旋转；保留应用内的重力感应控件与成片方向处理。

### 色彩与画质

- 内置多款 LUT，支持导入 `.cube` 文件，配合色调映射调整成片风格。
- 提供彩色噪点抑制、按 ISO 自动调整的去噪选项，以及高 ISO 像素合并。
- 支持关闭设备内置降噪与锐化（具体效果取决于相机硬件）。
- 静态照片使用 OpenGL 处理裁切、透视、旋转和 LUT；GPU 不可用时回退到 CPU。
- 实时复原与双格式 XPAN 取景直接使用 GPU 显示，复用图像缓冲，避免逐帧 Bitmap 转换及图像回读；取景与照片处理使用独立渲染器。

### 照片保存

在设置中选择 **JPG、PNG 或 JPG + DNG**，JPG 压缩质量可调。

**JPG + DNG** 从同一次曝光获取两个文件：JPG 按当前裁切、LUT 和画质设置处理；DNG 保留传感器原始数据及拍摄元数据，不应用这些成片处理。两个文件使用相同时间戳命名，保存至 `Pictures/C1Cam`。

DNG 使用独立后台线程写入，与 JPG 的 GPU 处理和编码保存并行；拍摄采用有界队列，避免连续拍摄堆积过多内存。实际速度取决于 RAW 尺寸、设备存储和处理设置。

DNG 需要相机硬件支持 RAW 与 JPG 同时输出。设备不支持 RAW，或当前预览组合无法使用 RAW 时，会提示并保存 JPG。

### 其他功能与已知限制

- 支持预览与复原画面切换、闲置超时设置、锁屏相机入口。
- Sport（运动）模式和手动对焦在部分设备上可能冲突，导致预览黑屏；遇到此情况请关闭其中一项。
### 局部 WDR 与光度测光（v1.4 升级）

WDR 采用基底层与细节层分解的局部色调映射，并升级为**曝光补偿 + 光滑摄影高光肩部 + 自适应测光闭环**：

1. **全范围线性光测光与 ETTR 高光重点测光**：测光分析改为全范围 `[0, 255]` 线性对数平均（修复旧版视频范围 `16..235` 截断与 gamma 空间 EV 误差），新增 **Highlight-weighted (ETTR)** 测光模式，在 XPAN 与普通模式均可用；EV 滑条精度升级至 **0.25 EV**，直方图与 HUD 实时显示场景动态范围（DR 档数）与高光溢出提示（CLIP）。
2. **场景自适应高光保护（闭环防震荡）**：开启 WDR 且启用“Adaptive highlight protection”后，系统按去偏后的 `p98` 高光亮度与动态范围在 **−0.35 EV 至 −1.35 EV** 间平滑调节高光保护偏移（暗光/低反差保留信噪比，强逆光自动加深保护），也可切回固定 **−0.7 EV**。
3. **局部色调映射 v2.1（克制暗部 + 尊重用户 EV 氛围 + 高光压实）**：暗部提亮受控且随负向用户 EV / 高 ISO 自动收敛（例如拨 −0.75 EV 时成片忠实保持 −0.75 EV 影调，不把暗部洗灰）；抬高纯黑底噪门限抑制死黑噪点；高光区间只做克制压实而不反向提亮，保留亮部天空与雪地层次；同时继续保护亮背景中的黑字/深色材质。GPU 端采用 `GL_NEAREST` + `texelFetch` 读取 16-bit 打包引导图以消除边界条纹，并移除 WDR 预览下的冗余 RGB→YUV→RGB 往返。
4. **面向未来模型扩展的算法插槽**：详见 [docs/AI_PLUGIN_HOOKS.md](docs/AI_PLUGIN_HOOKS.md)，`CameraAlgorithmRegistry` 预留了 `MeteringWeightProvider`、`ExposurePolicy` 与 `ToneParameterEstimator` 接口，默认纯算法实现，后续可零侵入接入端侧轻量化模型。

这是单帧色调映射，不是多帧 HDR；无法恢复已截断高光或没有被采集的暗部信息，提亮也可能显露噪声。DNG 不应用 WDR、降噪或 LUT，但记录的是高光保护曝光下采集的原始数据。

算法参考：[Durand 与 Dorsey 的双边滤波 HDR 色调映射](https://people.csail.mit.edu/fredo/PUBLI/Siggraph2002/)。

### Lyra v3 Hybrid-DiT 4-in-1 神经网络像素合并（v1.7 无损 FP16 NPU + 亮度细节保留升级）

内置轻量级线性 RAW 降噪模型 **Lyra v3 Hybrid-DiT**（3.07M 参数，4 尺度局部卷积 + Global MDTA 通道注意力 + 6×6 Window/Shifted-Window 空间 DiT + `AdaLN-Zero` 噪声调制，`528×528` 静态 12 块分块），引入真实物理 **5 通道输入 `[R, G_r, G_b, B, sigma_norm]`** 并原生直连 **Qualcomm QAIRT 2.53 无损原生 `FP16` Hexagon HTP NPU**：

- **无损 FP16 NPU 直驱（`~1.31s` 跑完 12MP 全图 / `87.57 dB` 数学无损）**：通过自研 16 KB 页对齐 C++ JNI 引擎（`liblyra_qnn.so`）直接加载 `v75`（骁龙 8 Gen 3，Z Fold 6 / Xperia 1 VI）、`v73`（骁龙 8 Gen 2，Xperia 1 V）、`v79`（骁龙 8 Elite）离线 `O=3` 原生 `FP16` 上下文 `.bin`（骁龙 8 Gen 3 实测单块 `109.2 ms`、与 FP32 线性 PSNR 高达 `87.57 dB`、`0` 暗部偏色、`0` NaN 溢出），拍摄瞬间自动拉起 HTP Burst 频点、拍完立即回落省电；非高通机型自动回退至 ONNX Runtime XNNPACK / CPU。
- **真实物理噪声自校准 + 无偏 4 角双线性接缝平差（v1.7.2）**：实时读取每帧 Camera2 `SENSOR_NOISE_PROFILE`，并与实测 Bayer 像素级噪声 `|G_r - G_b| / √2` 做中位数自校准与逐像素上限保护（自动修正三星 Fold 6 等 50MP→12MP 四合一机型虚报 ~2.6× 方差与 `O=0` 暗部读出噪声底）；分块均匀分配最大重叠带（零额外分块），拼接前以无偏降噪掩码（`pred < 0.70`）联合求解全图 4 角双线性接缝最小二乘平差，同时根治超高 ISO 暗部飘蓝与极端逆光大面积灰墙接缝；复用分块输入缓冲并开启 HTP `RPC_POLLING_TIME` / `HMX_TIMEOUT` 保活进一步提速。在 SIDD-CC 928 块基准取得 `+13.06 dB` sRGB / `51.52 dB` 线性。
- **高 ISO 像素合并自动绑定（v1.7.3 体验统一）**：`Lyra RAW 4-in-1` 直接整合为 `High ISO pixel binning` 的模式选项之一（与算法 `2×2 → 1`、`4×4 → 1` 并列），并共享 **Binning ISO 阈值**（支持 `Always (All ISO)` / `ISO > 400 / 800 / 1600 / 3200 / 6400`）。拍摄瞬间读取该帧真实 `SENSOR_SENSITIVITY` ISO：低 ISO 自动跳过 NPU 直走极速纯算法全分辨率管线，高 ISO 超过阈值时无缝唤起 Lyra RAW 4-in-1 NPU；旧版用户已开启的独立 Lyra 开关会自动无感迁移。
- **双滑块质感控制（整体强度 + 独立 Y 通道细节保留）**：
  - `Lyra binning strength`：支持 **100%（Clean）/ 80%（Natural）/ 60%（Subtle）/ 0%（纯四合一物理地板，关闭 AI）**。
  - `Luma detail retention`：仅将白平衡中性亮度通道（Rec.709 `Y`）的高频微纹理/单色颗粒从物理地板按 **0%（Clean，默认）/ 15%（Subtle）/ 30%（Natural）/ 50%（Film grain）** 叠回降噪结果，**色度完全保持 100% 纯净零彩噪回渗**，并在极黑暗部平滑衰减。
- **Adobe DNG 1.4 色彩一致管线**：完整读取每帧动态黑电平/白电平、白平衡中性点、双光源色温插值 `ForwardMatrix` / `ColorMatrix`（含 Bradford D50→D65 色适应与 CCM 前高光防洋红裁切）及 `POST_RAW_SENSITIVITY_BOOST`，随后无缝衔接 WDR v2.1、焦段/XPAN 构图、透视复原与 3D LUT；支持与 **JPG + DNG** 同时保存原片 DNG，异常时自动回退至硬件 JPEG 管线。

## 构建与签名

需要 JDK 17、Android SDK 36 和 Android Build Tools 36.0.0。Gradle Wrapper 会下载项目使用的 Gradle 版本。

```bash
./gradlew testDebugUnitTest lintRelease assembleRelease
```

签名后的 APK 输出到：

```text
app/build/outputs/apk/release/app-release.apk
```

固定 release 签名已配置到 Gradle，以后的 release 构建会继续使用同一个 key：

- Key：[signing/c1cam-release.jks](signing/c1cam-release.jks)
- 密码、别名与路径：[signing/release.properties](signing/release.properties)
- 签名说明：[signing/README.md](signing/README.md)

按项目约定，key 与密码文件均公开保留在仓库中。请保留该签名身份，以便后续安装包能够覆盖更新。

## English

C1Cam is an independent, open-source Android camera focused on manual shooting, framing and color processing. Use it as an everyday camera, explore digital focal-length crops and panoramic formats, or pair it with optical accessories such as the Cangye C1.

### Features

- Manual and automatic focus, tap to focus, AF/AE locks and exposure compensation.
- Digital focal-length crops, custom aspect ratios, framing guides and XPAN panoramic layouts with metering and exposure information.
- Editable four-corner framing with perspective correction, including support for Cangye C1 setups.
- Built-in and importable `.cube` LUTs, tone mapping, chroma denoise and high-ISO pixel binning.
- OpenGL still-image processing with a CPU fallback.
- A fixed portrait interface with the existing gravity-based control and photo orientation behavior.
- JPG, PNG and **JPG + DNG** output, with adjustable JPG quality.

JPG + DNG captures both outputs from the same exposure. The JPG receives the selected crop, color and image processing; the DNG preserves the original sensor data. DNG writes run on a separate background worker alongside JPG processing and saving. Both files share a timestamp-based name in `Pictures/C1Cam`. RAW capture requires compatible camera hardware and stream configuration; otherwise the app reports the limitation and saves JPG only.

Sport mode may conflict with manual focus on some devices.

WDR now uses edge-aware log-luminance base/detail decomposition instead of the old global camera curve. It compresses illumination in the base, retains unit-gain detail, and uses ambient brightness and relative-black guards to limit lifting dark materials in bright surroundings. The pipeline is local WDR → chroma denoise → ToneMapPreset / 3D LUT. A shared GPU implementation processes preview and stills, using a small illumination guide with full-resolution reconstruction and no preview readback; CPU fallback is available. XPAN crop and orientation use the existing geometry.

Enabling WDR adds about −0.7 EV to the user's exposure and metering corrections (rounded/clamped to camera support). XPAN software metering uses a matching target to avoid cancelling this bias. This is single-frame mapping: clipped highlights and missing shadow information cannot be recovered, and lifted shadows can reveal noise. DNG remains unprocessed, while retaining the highlight-protected capture exposure.

Build with JDK 17 and Android SDK 36 using `./gradlew assembleRelease`. The signed APK is written to `app/build/outputs/apk/release/app-release.apk`. The permanent release key and its credentials are intentionally included in [signing/](signing/) and used automatically by Gradle.
