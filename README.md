# MagnetTV-Lite（磁力云播 TV · 2GB 内存 / 1GB 存储低配专版）

专为**小存储、低内存（2GB RAM / 1GB 剩余存储）**的 Android 电视与机顶盒定制的磁力在线流播 APK 源码工程：

1. **纯 RAM 64MB 环形缓存池（本地 0 落盘）**：强制 `UseDisk=false`，只锁定视频首尾索引（MP4 `moov` / MKV `Cues`）及当前播放窗口附近几分钟的数据分片，播过立刻从内存释放，退出播放一键清零，看几百部电影也不会占用电视 1 字节永久存储。
2. **电脑/手机浏览器 `:8899` 内网投屏与遥控**：电视打开 App 后自动显示 `http://电视IP:8899` 地址与二维码，在电脑浏览器打开即可粘贴磁力链接一键触发电视全屏开播（开播后电脑可直接关机），同时支持网页端选集、快进快退、实时查看 64MB 内存池水位。
3. **老电视音轨软解与双缓冲瘦身**：基于 `Media3 ExoPlayer`（硬件视频解码）+ `Jellyfin FFmpeg`（仅 2.8MB，软解 MKV 常见 AC3/EAC3/DTS 音轨防无声），并将播放器自身缓冲压缩至 `12MB` 消除本机双重内存占用。

## 一键在 GitHub 生成 APK 步骤

1. 在你的 GitHub 账号下新建一个仓库（公开或私有均可）。
2. 将本压缩包解压后的**所有文件和文件夹**（注意保留隐藏目录 `.github/workflows/build-apk.yml`）上传 / Push 到该仓库的 `main` 分支：
   ```bash
   git init
   git add -A
   git commit -m "init MagnetTV-Lite low-ram TV app"
   git branch -M main
   git remote add origin https://github.com/<你的用户名>/<你的仓库名>.git
   git push -u origin main
   ```
3. 打开 GitHub 仓库顶部的 **Actions** 标签页，等待 `Build MagnetTV-Lite APK` 工作流跑完（约 3~5 分钟）。
4. 编译完成后，可直接在仓库右侧的 **Releases**（或点进该次 Actions 运行记录底部的 **Artifacts -> `MagnetTV-Lite-APKs`**）下载两个已签名安装包：
   - **`MagnetTV-Lite-32bit-armeabi-v7a-低配老电视首选.apk`**：**优先安装这个包**（兼容几乎所有 2GB 内存 32 位及 64 位老电视系统）。
   - **`MagnetTV-Lite-64bit-arm64-v8a.apk`**：仅在纯 64 位新系统拒装 32 位包时使用。

## 电视遥控器快捷键说明（播放画面中）

- **左右方向键**：快退 15 秒 / 快进 15 秒
- **确定键 / 播放暂停键**：暂停或继续播放
- **上方向键 / 菜单键**：呼出顶部状态栏（查看实时网速与 64MB 内存池占用、多文件剧集选集、切换国粤音轨、切换内封字幕）
- **返回键**：退出播放并立即销毁种子、释放全部 64MB 内存池

## 4K 超大原盘兜底技巧

2GB 内存电视在 64MB 内存池下播 **1GB~6GB 的 720p/1080p 磁力**非常稳；若偶尔需要看 **30GB+ 的高码率 4K 蓝光原盘**，可在电脑端运行一个单文件桌面版 TorrServer 用电脑大内存扛 BT 缓冲，将生成的 `http://电脑IP:8090/stream/...` 视频流地址贴进电视 `:8899` 网页，电视会自动切换为纯播放器直拉局域网视频流。
