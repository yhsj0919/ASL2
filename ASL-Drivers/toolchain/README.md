# ARM64 共享库构建基线

Ubuntu 26.04、Debian 13 和 Fedora 43 使用同一份 G2 和精简视频组件。三个空间分别使用自己的动态加载器、glibc 和数学库。以 Debian 13 的 glibc 2.41 作为这组目标的符号上限。此项只约束共享驱动和组件，不改变客体软件包版本。

## 离线输入

从签名校验过的 Debian 13 ARM64 APT 仓库取得下表中的包，在仓库根目录的 `ASL-Drivers/.stage/arm64-abi/pool` 存放各一份。[提取脚本](prepare-arm64-abi.py) 固定完整包名与 SHA-256，校验后才在内存里读取指定条目。仅提交配方，不提交二进制或离线包。

| APT 索引中的路径 | 用途 |
| --- | --- |
| `pool/main/g/glibc/libc6_2.41-12+deb13u5_arm64.deb` | 只在编译时链接 `libm.so.6`，不会打包或设置运行时路径 |
| `pool/main/libe/libedit/libedit2_3.1-20250104-1_arm64.deb` | G2 组件中 LLVM 的 `libedit.so.2` 和版权说明 |
| `pool/main/n/ncurses/libtinfo6_6.5+20250216-2_arm64.deb` | G2 组件中 LLVM 的 `libtinfo.so.6` 和版权说明 |

在 ARM64 构建环境执行以下命令。也可以先在主机用 Python 3.11 或更高版本生成目录，再将目录带入离线构建环境，按实际路径设置环境变量。

```sh
root="$repo/ASL-Drivers/.stage/arm64-abi"
export ASL_ARM64_ABI_DIR="$root/target"
python3 "$repo/ASL-Drivers/toolchain/prepare-arm64-abi.py" "$root/pool" "$ASL_ARM64_ABI_DIR"
```

- 目标目录不存在时从暂存目录完整发布，重复执行会逐项校验。发现旧内容不一致即停止，避免覆盖正在使用的依赖。
- [链接与校验](arm64-abi.sh)在临时构建目录添加链接搜索路径。Gallium 和精简 FFmpeg 构建后检查 ELF 版本需求。链接阶段若仍引入高于 2.41 的 glibc 符号，构建失败。仅按名称复制或改名无法解决这个问题。
- 按 [G2 组包流程](../g2/受监督渲染.md#离线重建) 和 [视频重建流程](../video/README.md#重建与独立验证) 构建。硬件合成、真实解码器、沙箱和帧归还仍需在目标发行版上实测。
